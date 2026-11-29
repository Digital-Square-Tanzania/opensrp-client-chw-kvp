package org.smartregister.chw.kvp.util;

import android.content.ContentValues;
import android.database.Cursor;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.google.gson.Gson;

import net.zetetic.database.sqlcipher.SQLiteDatabase;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.smartregister.chw.kvp.domain.Visit;
import org.smartregister.chw.kvp.domain.VisitDetail;
import org.smartregister.chw.kvp.repository.VisitDetailsRepository;
import org.smartregister.chw.kvp.repository.VisitRepository;
import org.smartregister.clientandeventmodel.Event;
import org.smartregister.clientandeventmodel.Obs;
import org.smartregister.repository.BaseRepository;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;
import static org.junit.Assert.assertTrue;
import static org.smartregister.chw.kvp.repository.VisitRepository.PrEPVisitStatus.RETAINED_PROCESSED;
import static org.smartregister.chw.kvp.repository.VisitRepository.PrEPVisitStatus.SUBMITTED;
import static org.smartregister.chw.kvp.repository.VisitRepository.PrEPVisitWrite.SAVE_DRAFT;
import static org.smartregister.chw.kvp.repository.VisitRepository.PrEPVisitWrite.SUBMIT;
import static org.smartregister.chw.kvp.util.Constants.EVENT_TYPE.PrEP_CLIENT_NOT_ELIGIBLE;
import static org.smartregister.chw.kvp.util.Constants.EVENT_TYPE.PrEP_FOLLOWUP_VISIT;

@RunWith(AndroidJUnit4.class)
public class PrEPProcessingRecoveryTest {
    private static final String CLIENT = "synthetic-prep-client";
    private static final String VISIT = "synthetic-prep-visit";
    private static final String SUBMISSION = "synthetic-prep-submission";
    private static final String RESULTS = "Hepatitis and CrCL Test Results Registration";
    private static final TimeZone ZONE = TimeZone.getTimeZone("Africa/Dar_es_Salaam");
    private static final Gson GSON = new Gson();

    private SQLiteDatabase database;
    private VisitRepository repository;
    private final List<String> writes = new ArrayList<>();

    @Before
    public void setUp() {
        System.loadLibrary("sqlcipher");
        database = SQLiteDatabase.openDatabase(":memory:", "", null, SQLiteDatabase.CREATE_IF_NECESSARY, null);
        VisitRepository.createTable(database);
        database.execSQL(VisitRepository.ADD_VISIT_GROUP_COLUMN);
        VisitDetailsRepository.createTable(database);
        database.execSQL("CREATE TABLE event (formSubmissionId TEXT UNIQUE NOT NULL, baseEntityId TEXT,"
                + " eventType TEXT, syncStatus TEXT, updatedAt TEXT, json TEXT)");
        repository = new VisitRepository() {
            @Override
            public SQLiteDatabase getWritableDatabase() {
                return database;
            }

            @Override
            public SQLiteDatabase getReadableDatabase() {
                return database;
            }
        };
    }

    @After
    public void tearDown() {
        if (database != null) {
            database.close();
        }
    }

    @Test
    public void manualRetryKeepsDayLockAndProjectsOnlyRemainingSelectedEvents() throws Exception {
        Visit visit = visit(SUBMISSION, new Date(), true);
        saveFinal(visit);

        ProjectionFailure failure = expectFailure(ProjectionFailure.class, () ->
                PrEPVisitsUtil.manualProcessVisit(repository, visit, this::writeEvent, ids -> {
                    assertFalse(database.inTransaction());
                    assertEquals(5, ids.size());
                    assertEquals(SUBMISSION, ids.get(0));
                    assertEquals(1, countEvents(PrEP_FOLLOWUP_VISIT));
                    assertEquals(3, countEvents(RESULTS));
                    assertEquals(1, countEvents(PrEP_CLIENT_NOT_ELIGIBLE));
                    // Simulate projection completing the primary before a downstream error.
                    markProjected(ids.get(0));
                    throw new ProjectionFailure();
                }));
        assertEquals("synthetic projection failure", failure.getMessage());

        Visit processed = repository.getPrEPVisit(CLIENT, VISIT, SUBMISSION);
        assertTrue(processed.getProcessed());
        assertEquals("", processed.getPreProcessedJson());
        assertEquals(SUBMITTED, repository.getPrEPVisitDay(CLIENT, visit.getDate(), ZONE).getStatus());
        insertQueueRow("other-prep-id", PrEP_FOLLOWUP_VISIT, "{}");

        // Reloaded visit has no staged payload. Its retained JSON still identifies the same queue records.
        PrEPVisitsUtil.manualProcessVisit(repository, processed, event -> {
            throw new AssertionError("A retry attempted to enqueue again");
        }, ids -> {
            assertEquals(4, ids.size());
            assertFalse(ids.contains(SUBMISSION));
            assertFalse(ids.contains("other-prep-id"));
            markAllProjected(ids);
        });
        assertEquals(5, writes.size());
        assertEquals(SUBMITTED, repository.getPrEPVisitDay(CLIENT, visit.getDate(), ZONE).getStatus());
        assertEquals(SUBMISSION, repository.getPrEPVisit(CLIENT, VISIT, SUBMISSION).getFormSubmissionId());
        assertEquals(Collections.singletonList("other-prep-id"), remainingPending());
    }

    @Test
    public void scheduledRetryUsesQueueStatusWithNoUnprocessedVisit() throws Exception {
        Date priorDay = new Date(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(4));
        Visit visit = visit(SUBMISSION, priorDay, true);
        saveFinal(visit);

        expectFailure(ProjectionFailure.class, () ->
                PrEPVisitsUtil.processVisits(repository, this::writeEvent, ids -> {
                    assertEquals(5, ids.size());
                    throw new ProjectionFailure();
                }));
        assertTrue(repository.getAllUnSynced().isEmpty());
        assertTrue(repository.getPrEPVisit(CLIENT, VISIT, SUBMISSION).getProcessed());

        insertQueueRow("other-encounter", Constants.EVENT_TYPE.KVP_BIO_MEDICAL_SERVICE_VISIT, "{}");
        List<String> firstIds = new ArrayList<>(writes);
        PrEPVisitsUtil.processVisits(repository, event -> {
            throw new AssertionError("A retry attempted to enqueue again");
        }, ids -> {
            // The fixture stamps every row well behind any normal sync timestamp.
            assertEquals(firstIds, ids);
            markAllProjected(ids);
        });
        PrEPVisitsUtil.processVisits(repository, this::writeEvent, ids -> {
            throw new AssertionError("The PrEP queue was already drained");
        });
        assertEquals(firstIds, writes);
        assertEquals(Collections.singletonList("other-encounter"), remainingPending());
    }

    @Test
    public void downstreamWriteFailureRollsBackAndReusesExactIds() throws Exception {
        Visit visit = visit(SUBMISSION, new Date(), true);
        saveFinal(visit);
        List<String> attempted = new ArrayList<>();

        expectFailure(IllegalStateException.class, () ->
                PrEPVisitsUtil.manualProcessVisit(repository, visit, event -> {
                    attempted.add(event.getFormSubmissionId());
                    if (!PrEP_CLIENT_NOT_ELIGIBLE.equals(event.getEventType())) {
                        writeEvent(event);
                    }
                }, ids -> {
                    throw new AssertionError("Projected a partial queue");
                }));
        assertTrue(remainingPending().isEmpty());
        assertEquals(0, countEvents(PrEP_FOLLOWUP_VISIT));
        Visit saved = repository.getPrEPVisit(CLIENT, VISIT, SUBMISSION);
        assertFalse(saved.getProcessed());
        assertEquals(visit.getPreProcessedJson(), saved.getPreProcessedJson());
        assertEquals(SUBMITTED, repository.getPrEPVisitDay(CLIENT, visit.getDate(), ZONE).getStatus());

        PrEPVisitsUtil.manualProcessVisit(repository, saved, this::writeEvent, ids -> {
            assertEquals(attempted, ids);
            markAllProjected(ids);
        });
        assertEquals(1, countEvents(PrEP_FOLLOWUP_VISIT));
        assertEquals(3, countEvents(RESULTS));
        assertEquals(1, countEvents(PrEP_CLIENT_NOT_ELIGIBLE));
    }

    @Test
    public void retainedNullIdentityRemainsValidAcrossRetryWithoutOptionalEvents() throws Exception {
        Visit retained = visit(null, new Date(), false);
        repository.addVisit(retained);
        expectFailure(ProjectionFailure.class, () ->
                PrEPVisitsUtil.manualProcessVisit(repository, retained, this::writeEvent, ids -> {
                    assertEquals(1, ids.size());
                    throw new ProjectionFailure();
                }));

        Visit processed = repository.getPrEPVisit(CLIENT, VISIT, null);
        assertEquals(RETAINED_PROCESSED, repository.getPrEPVisitDay(CLIENT, retained.getDate(), ZONE).getStatus());
        PrEPVisitsUtil.manualProcessVisit(repository, processed, event -> {
            throw new AssertionError("A retry attempted to enqueue the legacy primary again");
        }, ids -> {
            assertEquals(writes, ids);
            markAllProjected(ids);
        });
        assertEquals(1, countEvents(PrEP_FOLLOWUP_VISIT));
        assertEquals(0, countEvents(RESULTS));
        assertEquals(0, countEvents(PrEP_CLIENT_NOT_ELIGIBLE));
        assertTrue(remainingPending().isEmpty());
    }

    @Test
    public void existingPrimaryIsReusedWhenQueueingItsDownstreamEvents() throws Exception {
        Visit visit = visit(SUBMISSION, new Date(), true);
        saveFinal(visit);
        insertQueueRow(SUBMISSION, PrEP_FOLLOWUP_VISIT, visit.getJson());

        PrEPVisitsUtil.manualProcessVisit(repository, visit, this::writeEvent, ids -> {
            assertEquals(5, ids.size());
            assertEquals(SUBMISSION, ids.get(0));
            markAllProjected(ids);
        });
        assertEquals(4, writes.size());
        assertFalse(writes.contains(SUBMISSION));
        assertEquals(1, countEvents(PrEP_FOLLOWUP_VISIT));
        assertEquals(3, countEvents(RESULTS));
        assertEquals(1, countEvents(PrEP_CLIENT_NOT_ELIGIBLE));
    }

    @Test
    public void staleManualRetryCannotSelectAHistoryReplacement() throws Exception {
        Visit visit = visit(SUBMISSION, new Date(), true);
        saveFinal(visit);
        expectFailure(ProjectionFailure.class, () ->
                PrEPVisitsUtil.manualProcessVisit(repository, visit, this::writeEvent, ids -> {
                    throw new ProjectionFailure();
                }));

        Visit previous = repository.getPrEPVisit(CLIENT, VISIT, SUBMISSION);
        Visit edited = visit("synthetic-history-replacement", visit.getDate(), false);
        repository.replacePrEPHistoryVisit(previous, edited, () -> { });

        expectFailure(IllegalStateException.class, () ->
                PrEPVisitsUtil.manualProcessVisit(repository, visit, event -> {
                    throw new AssertionError("An old retry enqueued events for a History replacement");
                }, ids -> {
                    throw new AssertionError("An old retry projected events for a History replacement");
                }));
        Visit current = repository.getPrEPVisit(CLIENT, VISIT, "synthetic-history-replacement");
        assertFalse(current.getProcessed());
        assertEquals(SUBMITTED, repository.getPrEPVisitDay(CLIENT, visit.getDate(), ZONE).getStatus());
    }

    @Test
    public void otherServicesRequiresOneCanonicalCondomAnswer() {
        for (String answer : new String[]{"yes", "no"}) {
            assertEquals(PrEPVisitsUtil.Complete, PrEPVisitsUtil.getPrEPVisitStatus(
                    eligible(obs("condoms_given", answer))));
        }

        assertEquals(PrEPVisitsUtil.Ongoing, PrEPVisitsUtil.getPrEPVisitStatus(eligible()));
        assertEquals(PrEPVisitsUtil.Ongoing, PrEPVisitsUtil.getPrEPVisitStatus(
                eligible(obs("health_edu_sti_provided", "yes"))));
        for (String invalid : new String[]{"", "YES", "not_answered"}) {
            assertEquals(PrEPVisitsUtil.Ongoing, PrEPVisitsUtil.getPrEPVisitStatus(
                    eligible(obs("condoms_given", invalid), obs("health_edu_sti_provided", "yes"))));
        }

        Obs empty = new Obs("concept", "text", "condoms_given", "", Collections.emptyList(),
                Collections.emptyList(), null, "condoms_given");
        assertEquals(PrEPVisitsUtil.Ongoing, PrEPVisitsUtil.getPrEPVisitStatus(eligible(empty)));
        assertEquals(PrEPVisitsUtil.Ongoing, PrEPVisitsUtil.getPrEPVisitStatus(
                eligible(obs("condoms_given", "yes"), obs("condoms_given", "no"))));
    }

    @Test
    public void identicalStiObservationsKeepTheirExistingRuleOnRetainedVisits() throws Exception {
        Obs education = obs("health_edu_sti_provided", "no");
        Obs screen = obs("sti_rti_screening", "positive");
        Obs treatment = obs("sti_rti_treatment", "treated");
        Visit retained = eligibleVisit(SUBMISSION, new Date(), false, education, screen, treatment);
        Visit updated = forCondomWorkflow(eligibleVisit("updated", retained.getDate(), false, education, screen, treatment));
        assertFalse(PrEPVisitsUtil.usesCondomCompletion(retained));
        assertEquals(PrEPVisitsUtil.Complete, PrEPVisitsUtil.getPrEPVisitStatus(retained));
        assertEquals(PrEPVisitsUtil.Ongoing, PrEPVisitsUtil.getPrEPVisitStatus(updated));
        assertEquals(PrEPVisitsUtil.Ongoing, PrEPVisitsUtil.getPrEPVisitStatus(
                eligibleVisit("unmarked-condom-only", retained.getDate(), false, obs("condoms_given", "no"))));
    }

    @Test
    public void retainedVisitProcessesAndKeepsStiObservationsInHistory() throws Exception {
        Date priorDay = new Date(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(4));
        Visit retained = eligibleVisit(SUBMISSION, priorDay, false, obs("health_edu_sti_provided", "no"),
                obs("sti_rti_screening", "positive"), obs("sti_rti_treatment", "treated"));
        repository.addVisit(retained);
        String original = retained.getJson();
        PrEPVisitsUtil.processVisits(repository, this::writeEvent, this::markAllProjected);
        assertEquals(Collections.singletonList(SUBMISSION), writes);
        Visit history = repository.getPrEPVisit(CLIENT, VISIT, SUBMISSION);
        assertTrue(history.getProcessed());
        assertFalse(PrEPVisitsUtil.usesCondomCompletion(history));
        assertEquals(PrEPVisitsUtil.Complete, PrEPVisitsUtil.getPrEPVisitStatus(history));
        assertEquals(original, history.getJson());
    }

    @Test
    public void screeningEducationAloneBlocksManualAndScheduledButPreservesFinalDayLock() throws Exception {
        Date priorDay = new Date(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(4));
        Visit submitted = forCondomWorkflow(eligibleVisit(SUBMISSION, priorDay, false,
                obs("health_edu_sti_provided", "yes"), obs("sti_rti_screening", "negative")));
        saveFinal(submitted);
        Visit selected = repository.getLatestPrEPVisitOutsideDrafts(CLIENT);
        assertEquals(VISIT, selected.getVisitId());
        assertEquals(PrEPVisitsUtil.Ongoing, PrEPVisitsUtil.getPrEPVisitStatus(selected));

        expectFailure(IllegalStateException.class, () -> PrEPVisitsUtil.manualProcessVisit(
                repository, selected, this::writeEvent, ids -> fail("Ineligible manual projection")));
        PrEPVisitsUtil.processVisits(repository, this::writeEvent, ids -> fail("Ineligible scheduled projection"));
        assertTrue(writes.isEmpty());
        assertFalse(repository.getPrEPVisit(CLIENT, VISIT, SUBMISSION).getProcessed());
        assertEquals(SUBMITTED, repository.getPrEPVisitDay(CLIENT, priorDay, ZONE).getStatus());
    }

    @Test
    public void scheduledYesUsesAtomicQueueAndRetriesWithoutReenqueuing() throws Exception {
        Date priorDay = new Date(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(4));
        Visit submitted = forCondomWorkflow(eligibleVisit(SUBMISSION, priorDay, true, obs("condoms_given", "yes")));
        saveFinal(submitted);
        expectFailure(ProjectionFailure.class, () -> PrEPVisitsUtil.processVisits(
                repository, this::writeEvent, ids -> {
                    assertEquals(5, ids.size());
                    assertFalse(database.inTransaction());
                    throw new ProjectionFailure();
                }));

        List<String> initialIds = new ArrayList<>(writes);
        assertTrue(repository.getPrEPVisit(CLIENT, VISIT, SUBMISSION).getProcessed());
        assertEquals(SUBMITTED, repository.getPrEPVisitDay(CLIENT, priorDay, ZONE).getStatus());
        PrEPVisitsUtil.processVisits(repository, event -> fail("A retry enqueued a duplicate"), ids -> {
            assertEquals(initialIds, ids);
            markAllProjected(ids);
        });
        assertEquals(initialIds, writes);
        assertTrue(remainingPending().isEmpty());
    }

    @Test
    public void manualNoProcessesTheSelectedFinalAfterDraftSave() throws Exception {
        Date now = new Date();
        Visit draft = forCondomWorkflow(eligibleVisit("draft", now, false, obs("condoms_given", "no")));
        repository.savePrEPVisit(draft, false, null, SAVE_DRAFT, now, ZONE, () -> true);
        assertEquals(PrEPVisitsUtil.Complete, PrEPVisitsUtil.getPrEPVisitStatus(draft));
        assertNull(repository.getLatestPrEPVisitOutsideDrafts(CLIENT));
        Visit continued = repository.getPrEPDraft(CLIENT, VISIT, "draft", now, ZONE);
        assertTrue(PrEPVisitsUtil.usesCondomCompletion(continued));
        expectFailure(IllegalStateException.class, () -> PrEPVisitsUtil.manualProcessVisit(
                repository, draft, event -> fail("A draft was enqueued"), ids -> fail("A draft was projected")));

        Visit submitted = eligibleVisit(SUBMISSION, now, false, obs("condoms_given", "no"));
        Event submission = GSON.fromJson(continued.getJson(), Event.class);
        submission.setFormSubmissionId(SUBMISSION);
        submitted.setJson(GSON.toJson(submission));
        submitted.setPreProcessedJson(submitted.getJson());
        repository.savePrEPVisit(submitted, true, "draft", SUBMIT, now, ZONE, () -> true);
        Date tomorrow = new Date(now.getTime() + TimeUnit.DAYS.toMillis(1));
        Visit newer = forCondomWorkflow(eligibleVisit("newer-draft", tomorrow, false, obs("condoms_given", "yes")));
        newer.setVisitId("newer-visit");
        newer.getVisitDetails().get("place").get(0).setVisitId(newer.getVisitId());
        repository.savePrEPVisit(newer, false, null, SAVE_DRAFT, tomorrow, ZONE, () -> true);

        Visit selected = repository.getLatestPrEPVisitOutsideDrafts(CLIENT);
        assertEquals(SUBMISSION, selected.getFormSubmissionId());
        PrEPVisitsUtil.manualProcessVisit(repository, selected, this::writeEvent, ids -> {
            assertEquals(Collections.singletonList(SUBMISSION), ids);
            markAllProjected(ids);
        });
        Visit history = repository.getPrEPVisit(CLIENT, VISIT, SUBMISSION);
        assertTrue(history.getProcessed());
        assertTrue(PrEPVisitsUtil.usesCondomCompletion(history));
        assertFalse(repository.getPrEPVisit(CLIENT, newer.getVisitId(), "newer-draft").getProcessed());
    }

    @Test
    public void ineligibleVisitCanStillProcessWithoutOtherServicesAndQueueClosure() throws Exception {
        Visit submitted = forCondomWorkflow(visit(SUBMISSION, new Date(), false));
        putObservations(submitted, obs("should_initiate", "no"), obs("reasons_stopping_prep", "hiv_positive"));
        saveFinal(submitted);
        assertEquals(PrEPVisitsUtil.Complete, PrEPVisitsUtil.getPrEPVisitStatus(submitted));
        PrEPVisitsUtil.manualProcessVisit(repository, submitted, this::writeEvent, ids -> {
            assertEquals(2, ids.size());
            markAllProjected(ids);
        });
        assertEquals(1, countEvents(PrEP_CLIENT_NOT_ELIGIBLE));
        assertEquals(0, countEvents(RESULTS));
    }

    @Test
    public void dedicatedScreeningRequiresExactSubmitAndProcessesManually() throws Exception {
        Date now = new Date();
        Visit draft = dedicatedVisit("draft", now);
        repository.savePrEPVisit(draft, false, null, SAVE_DRAFT, now, ZONE, () -> true);
        assertNull(PrEPDiabetesScreening.readSubmitted(repository, draft));
        assertTrue(PrEPDiabetesScreening.readDraft(repository, draft).diabetesContext);

        Visit submitted = dedicatedVisit(SUBMISSION, now);
        repository.savePrEPVisit(submitted, true, "draft", SUBMIT, now, ZONE, () -> true);
        assertNull(PrEPDiabetesScreening.readDraft(repository, draft));
        assertEquals("12", PrEPDiabetesScreening.readSubmitted(repository, submitted).glucose);
        assertEquals(PrEPVisitsUtil.Complete, PrEPVisitsUtil.getPrEPVisitStatus(submitted, repository));
        PrEPVisitsUtil.manualProcessVisit(repository, submitted, this::writeEvent, this::markAllProjected);
        Visit processed = repository.getPrEPVisit(CLIENT, VISIT, SUBMISSION);
        assertTrue(processed.getProcessed());
        assertEquals("referred", PrEPDiabetesScreening.readSubmitted(repository, processed).treatment);
        assertEquals(Collections.singletonList(SUBMISSION), writes);
    }

    @Test
    public void dedicatedScreeningUsesTheSameScheduledCompletion() throws Exception {
        Date earlier = new Date(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(3));
        saveFinal(dedicatedVisit(SUBMISSION, earlier));
        PrEPVisitsUtil.processVisits(repository, this::writeEvent, this::markAllProjected);
        assertTrue(repository.getPrEPVisit(CLIENT, VISIT, SUBMISSION).getProcessed());
        assertEquals(Collections.singletonList(SUBMISSION), writes);
    }

    @Test
    public void dedicatedScreeningRejectsMismatchedDetailsAndPendingSnapshot() throws Exception {
        Visit visit = dedicatedVisit(SUBMISSION, new Date());
        saveFinal(visit);
        assertNull(PrEPDiabetesScreening.readPrior(repository, visit, visit.getCreatedAt().getTime()));
        Visit wrongClient = dedicatedVisit(SUBMISSION, visit.getDate());
        wrongClient.setBaseEntityId("another-synthetic-client");
        assertNull(PrEPDiabetesScreening.readSubmitted(repository, wrongClient));
        Visit wrongEncounter = dedicatedVisit(SUBMISSION, visit.getDate());
        wrongEncounter.setVisitType("Another encounter");
        assertNull(PrEPDiabetesScreening.readSubmitted(repository, wrongEncounter));

        Event pending = GSON.fromJson(visit.getPreProcessedJson(), Event.class);
        pending.getObs().removeIf(observation -> PrEPDiabetesScreening.TREATMENT.equals(observation.getFormSubmissionField()));
        visit.setPreProcessedJson(GSON.toJson(pending));
        assertEquals(PrEPVisitsUtil.Ongoing, PrEPVisitsUtil.getPrEPVisitStatus(visit, repository));
        Visit stored = repository.getPrEPVisit(CLIENT, VISIT, SUBMISSION);
        database.execSQL("UPDATE " + VisitDetailsRepository.VISIT_DETAILS_TABLE
                + " SET details = 'started' WHERE visit_id = ? AND visit_key = 'diabetes_treatment'", new Object[]{VISIT});
        assertEquals(PrEPVisitsUtil.Ongoing, PrEPVisitsUtil.getPrEPVisitStatus(stored, repository));
        expectFailure(IllegalStateException.class, () ->
                PrEPVisitsUtil.manualProcessVisit(repository, stored, event -> fail("Mismatched proof enqueued"),
                        ids -> fail("Mismatched proof processed")));
    }

    @Test
    public void retainedLegacyCanCoexistWithAnExplicitNotScreenedAssessment() throws Exception {
        Visit visit = dedicatedVisit(SUBMISSION, new Date());
        Event event = GSON.fromJson(visit.getJson(), Event.class);
        event.getObs().removeIf(observation -> PrEPDiabetesScreening.isDedicatedKey(observation.getFormSubmissionField()));
        event.addObs(obs("diabetes", "not_diabetic"));
        event.addObs(obs(PrEPDiabetesScreening.STATUS, "not_screened"));
        setExactSnapshot(visit, event, visit.getDate());
        saveFinal(visit);

        PrEPDiabetesScreening.Assessment assessment = PrEPDiabetesScreening.readSubmitted(repository, visit);
        assertEquals("not_screened", assessment.status);
        assertNull(assessment.diabetesContext);
        assertEquals(PrEPVisitsUtil.Complete, PrEPVisitsUtil.getPrEPVisitStatus(visit, repository));
        database.delete(VisitDetailsRepository.VISIT_DETAILS_TABLE,
                "visit_id = ? AND visit_key = 'diabetes'", new String[]{VISIT});
        assertNull(PrEPDiabetesScreening.readSubmitted(repository, visit));
    }

    @Test
    public void linkedHistorySuccessorCanProcessWithoutProvingOriginalScreening() throws Exception {
        Visit original = dedicatedVisit("original", new Date());
        saveFinal(original);
        Visit revised = dedicatedVisit(SUBMISSION, original.getDate());
        Event event = GSON.fromJson(revised.getJson(), Event.class);
        event.addDetails("kituoniPrepSupersededSubmissions", "[\"original\"]");
        setExactSnapshot(revised, event, revised.getDate());
        repository.replacePrEPHistoryVisit(original, revised, () -> { });
        assertNull(PrEPDiabetesScreening.readPrior(repository, revised, revised.getDate().getTime() + 1000));
        assertEquals(PrEPVisitsUtil.Complete, PrEPVisitsUtil.getPrEPVisitStatus(revised, repository));
        PrEPVisitsUtil.manualProcessVisit(repository, revised, this::writeEvent, this::markAllProjected);
        assertEquals(Collections.singletonList(SUBMISSION), writes);
    }

    private static Visit dedicatedVisit(String submission, Date date) throws Exception {
        Visit visit = forCondomWorkflow(eligibleVisit(submission, date, false, obs("condoms_given", "no")));
        Event event = GSON.fromJson(visit.getJson(), Event.class);
        event.getObs().removeIf(observation -> "diabetes".equals(observation.getFormSubmissionField()));
        event.addObs(obs(PrEPDiabetesScreening.STATUS, "screened"));
        event.addObs(new Obs("concept", "text", PrEPDiabetesScreening.GLUCOSE, "", Collections.singletonList("12"),
                Collections.emptyList(), null, PrEPDiabetesScreening.SCREENED_GLUCOSE));
        event.addObs(obs(PrEPDiabetesScreening.TREATMENT, "referred"));
        setExactSnapshot(visit, event, date);
        return visit;
    }

    private static void setExactSnapshot(Visit visit, Event event, Date date) throws Exception {
        visit.setJson(GSON.toJson(event));
        visit.setPreProcessedJson(visit.getJson());
        visit.setVisitDetails(NCUtil.eventsObsToDetails(event.getObs(), visit.getVisitId(), null));
        for (List<VisitDetail> rows : visit.getVisitDetails().values()) {
            for (VisitDetail detail : rows) {
                detail.setCreatedAt(date);
                detail.setUpdatedAt(date);
            }
        }
    }

    private static Visit eligible(Obs... answers) {
        return forCondomWorkflow(eligibleVisit(SUBMISSION, new Date(), false, answers));
    }

    private static Visit forCondomWorkflow(Visit visit) {
        Event event = GSON.fromJson(visit.getJson(), Event.class);
        PrEPVisitsUtil.markCondomCompletionRule(event);
        visit.setJson(GSON.toJson(event));
        visit.setPreProcessedJson(visit.getJson());
        return visit;
    }

    private static Visit eligibleVisit(String submissionId, Date date, boolean withDownstream, Obs... answers) {
        Visit visit = visit(submissionId, date, withDownstream);
        putObservations(visit, obs("visit_type", "returning_client"), obs("should_initiate", "yes"),
                obs("prep_status", "continue"));
        putObservations(visit, answers);
        return visit;
    }

    private static void putObservations(Visit visit, Obs... answers) {
        Event event = GSON.fromJson(visit.getJson(), Event.class);
        for (Obs answer : answers) {
            event.addObs(answer);
        }
        visit.setJson(GSON.toJson(event));
        visit.setPreProcessedJson(visit.getJson());
    }

    private void saveFinal(Visit visit) {
        repository.savePrEPVisit(visit, false, null, SUBMIT, visit.getDate(), ZONE, () -> true);
    }

    private void writeEvent(Event event) {
        assertTrue(database.inTransaction());
        writes.add(event.getFormSubmissionId());
        insertQueueRow(event.getFormSubmissionId(), event.getEventType(), GSON.toJson(event));
    }

    private void insertQueueRow(String id, String type, String json) {
        ContentValues values = new ContentValues();
        values.put("formSubmissionId", id);
        values.put("baseEntityId", CLIENT);
        values.put("eventType", type);
        values.put("syncStatus", BaseRepository.TYPE_Unprocessed);
        values.put("updatedAt", "20000101000000");
        values.put("json", json);
        database.insertOrThrow("event", null, values);
    }

    private int countEvents(String type) {
        try (Cursor cursor = database.rawQuery("SELECT formSubmissionId FROM event WHERE eventType = ?",
                new String[]{type})) {
            return cursor.getCount();
        }
    }

    private List<String> remainingPending() {
        List<String> pending = new ArrayList<>();
        try (Cursor cursor = database.rawQuery("SELECT formSubmissionId FROM event WHERE syncStatus = ? ORDER BY rowid",
                new String[]{BaseRepository.TYPE_Unprocessed})) {
            while (cursor.moveToNext()) {
                pending.add(cursor.getString(0));
            }
        }
        return pending;
    }

    private void markAllProjected(List<String> ids) {
        ids.forEach(this::markProjected);
    }

    private void markProjected(String id) {
        ContentValues status = new ContentValues();
        status.put("syncStatus", BaseRepository.TYPE_Unsynced);
        assertEquals(1, database.update("event", status, "formSubmissionId = ?", new String[]{id}));
    }

    private static Visit visit(String submissionId, Date date, boolean withDownstream) {
        Event event = new Event();
        event.setBaseEntityId(CLIENT);
        event.setEventType(PrEP_FOLLOWUP_VISIT);
        event.setEventDate(date);
        event.setFormSubmissionId(submissionId);
        event.addObs(obs("place", "synthetic-facility"));
        event.addObs(obs("diabetes", "no"));
        if (withDownstream) {
            event.addObs(obs("tested_hbv", "yes"));
            event.addObs(obs("hbv_results", "negative"));
            event.addObs(obs("tested_hcv", "yes"));
            event.addObs(obs("hcv_results", "negative"));
            event.addObs(obs("tested_crcl", "yes"));
            event.addObs(obs("crcl_results", "100"));
            event.addObs(obs("reasons_stopping_prep", "hiv_positive"));
        }

        Visit visit = new Visit();
        visit.setVisitId(VISIT);
        visit.setBaseEntityId(CLIENT);
        visit.setVisitType(PrEP_FOLLOWUP_VISIT);
        visit.setFormSubmissionId(submissionId);
        visit.setProcessed(false);
        visit.setDate(date);
        visit.setCreatedAt(date);
        visit.setUpdatedAt(date);
        visit.setJson(GSON.toJson(event));
        visit.setPreProcessedJson(visit.getJson());

        VisitDetail detail = new VisitDetail();
        detail.setVisitDetailsId("synthetic-detail");
        detail.setVisitId(VISIT);
        detail.setVisitKey("place");
        detail.setProcessed(false);
        detail.setCreatedAt(date);
        detail.setUpdatedAt(date);
        visit.setVisitDetails(Collections.singletonMap("place", Collections.singletonList(detail)));
        return visit;
    }

    private static Obs obs(String key, String value) {
        return new Obs("concept", "text", key, "", Collections.singletonList(value),
                Collections.emptyList(), null, key);
    }

    private static <T extends Exception> T expectFailure(Class<T> type, TestAction action) throws Exception {
        try {
            action.run();
        } catch (Exception e) {
            if (type.isInstance(e)) {
                return type.cast(e);
            }
            throw e;
        }
        fail("Expected " + type.getSimpleName());
        return null;
    }

    private interface TestAction {
        void run() throws Exception;
    }

    private static final class ProjectionFailure extends Exception {
        ProjectionFailure() {
            super("synthetic projection failure");
        }
    }
}
