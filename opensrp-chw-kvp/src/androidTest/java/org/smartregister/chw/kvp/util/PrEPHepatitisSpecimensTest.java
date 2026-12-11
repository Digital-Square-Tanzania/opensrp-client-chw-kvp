package org.smartregister.chw.kvp.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.smartregister.chw.kvp.repository.VisitRepository.PrEPVisitWrite.SAVE_DRAFT;
import static org.smartregister.chw.kvp.repository.VisitRepository.PrEPVisitWrite.SUBMIT;
import static org.smartregister.chw.kvp.util.Constants.TABLES.KVP_HEPATITIS_TEST_RESULTS;
import static org.smartregister.chw.kvp.util.Constants.TABLES.PREP_HEPATITIS_AND_CRCL_TEST_RESULTS;
import static org.smartregister.chw.kvp.util.PrEPHepatitisSpecimens.HBV;
import static org.smartregister.chw.kvp.util.PrEPHepatitisSpecimens.HCV;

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
import org.smartregister.chw.kvp.repository.VisitDetailsRepository;
import org.smartregister.chw.kvp.repository.VisitRepository;
import org.smartregister.clientandeventmodel.Event;
import org.smartregister.clientandeventmodel.Obs;
import org.smartregister.util.JsonFormUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.TimeZone;

@RunWith(AndroidJUnit4.class)
public class PrEPHepatitisSpecimensTest {
    private static final String TABLE = PREP_HEPATITIS_AND_CRCL_TEST_RESULTS;
    private static final String CLIENT = "synthetic-client-1";
    private static final String OTHER_CLIENT = "synthetic-client-2";
    private static final String VISIT = "synthetic-visit-1";
    private static final TimeZone DEVICE_ZONE = TimeZone.getTimeZone("Africa/Dar_es_Salaam");

    private SQLiteDatabase db;
    private VisitRepository repository;
    private final List<Event> queued = new ArrayList<>();

    @Before
    public void setUp() {
        System.loadLibrary("sqlcipher");
        db = SQLiteDatabase.openDatabase(":memory:", "", null, SQLiteDatabase.CREATE_IF_NECESSARY, null);
        VisitRepository.createTable(db);
        db.execSQL(VisitRepository.ADD_VISIT_GROUP_COLUMN);
        VisitDetailsRepository.createTable(db);
        db.execSQL("CREATE TABLE event (formSubmissionId TEXT UNIQUE NOT NULL, baseEntityId TEXT,"
                + " eventType TEXT, syncStatus TEXT, updatedAt TEXT, json TEXT)");
        db.execSQL("CREATE TABLE " + TABLE + " (id TEXT, base_entity_id TEXT PRIMARY KEY, entity_id TEXT,"
                + " test_type TEXT, test_date TEXT, test_results TEXT, form_submission_id TEXT,"
                + " last_interacted_with TEXT, is_closed INTEGER)");
        db.execSQL("CREATE TABLE " + KVP_HEPATITIS_TEST_RESULTS
                + " (base_entity_id TEXT PRIMARY KEY, entity_id TEXT, test_type TEXT, test_date TEXT,"
                + " test_results TEXT, form_submission_id TEXT, is_closed INTEGER DEFAULT 0)");
        repository = new VisitRepository() {
            @Override public SQLiteDatabase getWritableDatabase() { return db; }
            @Override public SQLiteDatabase getReadableDatabase() { return db; }
        };
    }

    @After
    public void close() {
        db.close();
    }

    @Test
    public void failedSecondSpecimenRollsBackBothSpecimensAndTheDraft() throws Exception {
        db.execSQL("CREATE TRIGGER reject_hcv BEFORE INSERT ON " + TABLE + " WHEN NEW.test_type = 'hep_c'"
                + " BEGIN SELECT RAISE(ABORT, 'fixture write failure'); END");
        Visit draft = waiting(CLIENT, VISIT, "failed", new Date());
        try {
            saveScreening(draft, null);
            fail("Expected the second specimen to fail");
        } catch (android.database.SQLException expected) {
            assertNull(repository.getPrEPVisit(CLIENT, VISIT, "failed"));
            assertEquals(0, count(TABLE));
            assertEquals(0, count("event"));
        }
    }

    @Test
    public void cardResaveAndSubmitKeepTheSpecimenAndManualRetryProjectsItsResultOnce() throws Exception {
        Date date = new Date();
        Visit original = waiting(CLIENT, VISIT, "draft-a", date);
        saveScreening(original, null);
        assertTrue(repository.isPrEPVisitDraft(VISIT));
        assertEquals(2, count(TABLE));
        assertEquals(0, count("event"));
        PrEPHepatitisSpecimens.LocalResult hbv = specimen(original, HBV);
        PrEPHepatitisSpecimens.LocalResult hcv = specimen(original, HCV);
        Visit edit = waiting(CLIENT, VISIT, "draft-b", date);
        saveScreening(edit, "draft-a");
        assertEquals(hbv.submissionId, specimen(edit, HBV).submissionId);
        assertEquals(hcv.submissionId, specimen(edit, HCV).submissionId);

        record(edit, HBV, hbv.submissionId, "positive");
        assertEquals("positive", specimen(edit, HBV).result);
        assertEquals(hbv.date, specimen(edit, HBV).date);
        assertNotEquals(hbv.submissionId, specimen(edit, HBV).submissionId);
        assertNull(specimen(edit, HCV).result);
        expectRejected(() -> record(edit, HBV, hbv.submissionId, "negative"));
        assertEquals(0, count("event"));

        Visit submitted = waiting(CLIENT, VISIT, "final-a", date);
        Event payload = new Gson().fromJson(submitted.getPreProcessedJson(), Event.class);
        payload.addObs(obs("hcv_results", "positive"));
        submitted.setPreProcessedJson(new Gson().toJson(payload));
        submitted.setJson(JsonFormUtils.gson.toJson(payload));
        submit(submitted, "draft-b");
        assertFalse(repository.isPrEPVisitDraft(VISIT));
        assertEquals("positive", specimen(submitted, HBV).result);
        assertEquals(0, count("event"));

        try {
            PrEPVisitsUtil.manualProcessVisit(repository, submitted, this::enqueue, ids -> {
                throw new Exception("fixture projection failure");
            });
            fail("Expected projection failure");
        } catch (Exception e) {
            assertEquals("fixture projection failure", e.getMessage());
        }
        assertEquals(3, count("event"));
        Event hbvEvent = registration(submitted, HBV);
        assertEquals("positive", observation(hbvEvent, "test_results"));
        assertEquals(date, observation(hbvEvent, "test_date"));
        assertNull(observation(registration(submitted, HCV), "test_results"));
        expectRejected(() -> record(submitted, HBV, specimen(submitted, HBV).submissionId, "negative"));

        List<String> retry = new ArrayList<>();
        PrEPVisitsUtil.manualProcessVisit(repository, submitted, this::enqueue, ids -> {
            retry.addAll(ids);
            markProjected(ids);
        });
        assertTrue(retry.contains(hbvEvent.getFormSubmissionId()));
        assertEquals(3, retry.size());
        assertEquals(3, count("event"));
        assertEquals(2, count(TABLE));
        assertEquals(hbvEvent.getFormSubmissionId(), registration(submitted, HBV).getFormSubmissionId());
    }

    @Test
    public void scheduledProjectionUsesTheSelectedVisitAndVirusAndSkipsDrafts() throws Exception {
        Date date = new Date(System.currentTimeMillis() - 5 * 86_400_000L);
        Visit chosen = waiting(CLIENT, VISIT, "draft-a", date);
        Visit other = waiting(OTHER_CLIENT, "synthetic-visit-2", "draft-b", date);
        Visit anotherVisit = waiting(CLIENT, "synthetic-visit-3", "draft-c",
                new Date(date.getTime() - 2 * 86_400_000L));
        saveScreening(chosen, null);
        saveScreening(other, null);
        saveScreening(anotherVisit, null);
        expectRejected(() -> PrEPHepatitisSpecimens.recordLocalResult(db,
                PrEPHepatitisSpecimens.rowId(VISIT, HCV), OTHER_CLIENT, HCV,
                specimen(chosen, HCV).submissionId, "negative"));
        record(chosen, HCV, specimen(chosen, HCV).submissionId, "negative");

        Visit submitted = waiting(CLIENT, VISIT, "final-a", date);
        submit(submitted, "draft-a");
        PrEPVisitsUtil.processVisits(repository, this::enqueue, this::markProjected);
        PrEPVisitsUtil.processVisits(repository, this::enqueue, this::markProjected);
        assertEquals(3, count("event"));
        assertEquals(6, count(TABLE));
        assertEquals("negative", observation(registration(submitted, HCV), "test_results"));
        assertNull(observation(registration(submitted, HBV), "test_results"));
        assertNull(specimen(other, HCV).result);
        assertNull(specimen(anotherVisit, HCV).result);
        assertTrue(repository.isPrEPVisitDraft(other.getVisitId()));
        assertTrue(repository.isPrEPVisitDraft(anotherVisit.getVisitId()));
    }

    @Test
    public void returnedAnswerFillsTheExistingPendingSpecimen() throws Exception {
        Date date = new Date();
        Visit draft = waiting(CLIENT, VISIT, "draft-a", date);
        saveScreening(draft, null);
        PrEPHepatitisSpecimens.LocalResult pending = specimen(draft, HBV);
        Visit returned = visit(CLIENT, VISIT, "draft-b", date, "yes", "yes", "negative");
        saveScreening(returned, "draft-a");
        assertEquals("negative", specimen(returned, HBV).result);
        assertEquals(pending.date, specimen(returned, HBV).date);
        assertNull(specimen(returned, HCV).result);
        assertEquals(2, count(TABLE));
        assertEquals(0, count("event"));
    }

    @Test
    public void screeningEditCannotDiscardOrReplaceAnEnteredResult() throws Exception {
        Date date = new Date();
        Visit draft = waiting(CLIENT, VISIT, "draft-a", date);
        saveScreening(draft, null);
        record(draft, HBV, specimen(draft, HBV).submissionId, "positive");
        Visit changed = visit(CLIENT, VISIT, "draft-b", date, "no", "no", null);
        expectRejected(() -> saveScreening(changed, "draft-a"));
        Visit conflicting = visit(CLIENT, VISIT, "draft-c", date, "yes", "yes", "negative");
        expectRejected(() -> saveScreening(conflicting, "draft-a"));
        assertEquals("positive", specimen(draft, HBV).result);
        assertEquals("draft-a", repository.getPrEPDraft(CLIENT, VISIT, "draft-a", date, DEVICE_ZONE)
                .getFormSubmissionId());
        assertEquals(2, count(TABLE));
        assertEquals(0, count("event"));
    }

    @Test
    public void onlyVerifiedSameDayMarpSpecimensSuppressPrEPProjection() throws Exception {
        Date date = new Date();
        processMarpSpecimens(CLIENT, "marp-a", date);
        processMarpSpecimens(OTHER_CLIENT, "marp-other", date);
        PrEPMarpHepatitis.Source hbv = source(CLIENT, HBV, date);
        PrEPMarpHepatitis.Source hcv = source(CLIENT, HCV, date);
        assertNotNull(hbv);
        assertNotNull(hcv);
        assertEquals("marp-a-hep_b", hbv.rowId);
        assertEquals("marp-a-hep_c", hcv.rowId);
        assertNull(PrEPMarpHepatitis.resolve(db, OTHER_CLIENT, HBV, hbv.link()));
        assertNull(PrEPMarpHepatitis.resolve(db, CLIENT, HCV, hbv.link()));
        assertNull(source(CLIENT, HBV, new Date(date.getTime() - 86_400_000L)));
        assertTrue(PrEPMarpHepatitis.linkedSources(db, CLIENT).isEmpty());

        Visit draft = withMarpLinks(waiting(CLIENT, VISIT, "draft-linked", date), hbv, hcv);
        saveScreening(draft, null);
        assertEquals(2, PrEPMarpHepatitis.linkedSources(db, CLIENT).size());
        assertEquals(0, count(TABLE));
        assertEquals(4, count(KVP_HEPATITIS_TEST_RESULTS));

        Visit submitted = withMarpLinks(waiting(CLIENT, VISIT, "final-linked", date), hbv, hcv);
        submit(submitted, "draft-linked");
        int before = count("event");
        PrEPVisitsUtil.manualProcessVisit(repository, submitted, this::enqueue, this::markProjected);
        PrEPVisitsUtil.processVisits(repository, this::enqueue, this::markProjected);
        assertEquals(before + 1, count("event"));
        assertEquals(0, count(TABLE));
        assertEquals(4, count(KVP_HEPATITIS_TEST_RESULTS));
    }

    @Test
    public void withdrawalLeavesLinkedVisitPendingWithoutStallingOtherScheduledVisits() throws Exception {
        Date date = new Date(System.currentTimeMillis() - 4 * 86_400_000L);
        processMarpSpecimens(CLIENT, "marp-a", date);
        PrEPMarpHepatitis.Source hbv = source(CLIENT, HBV, date);
        Visit draft = withMarpLinks(waiting(CLIENT, VISIT, "draft-linked", date), hbv);
        saveScreening(draft, null);
        Visit submitted = withMarpLinks(waiting(CLIENT, VISIT, "final-linked", date), hbv);
        submit(submitted, "draft-linked");
        Visit independent = waiting(OTHER_CLIENT, "independent", "independent-submit", date);
        repository.savePrEPVisit(independent, false, null, SUBMIT, date, DEVICE_ZONE, () -> true);

        Event deletion = new Event().withBaseEntityId(CLIENT).withFormSubmissionId("withdrawn")
                .withEventType(Constants.EVENT_TYPE.DELETE_EVENT);
        deletion.addDetails(Constants.JSON_FORM_EXTRA.DELETE_FORM_SUBMISSION_ID, hbv.registrationId);
        enqueue(deletion);
        assertNull(source(CLIENT, HBV, date));
        assertTrue(PrEPMarpHepatitis.hasSavedLink(db, CLIENT, hbv.rowId));
        int before = count("event");
        try {
            PrEPVisitsUtil.manualProcessVisit(repository, submitted, this::enqueue, this::markProjected);
            fail("An unavailable linked specimen must leave the PrEP visit pending");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("linked MARP specimen"));
        }
        assertEquals(before, count("event"));
        PrEPVisitsUtil.processVisits(repository, this::enqueue, this::markProjected);
        assertFalse(repository.getVisitByVisitId(VISIT).getProcessed());
        assertTrue(repository.getVisitByVisitId("independent").getProcessed());
        assertEquals(before + 3, count("event"));
        assertEquals(2, count(KVP_HEPATITIS_TEST_RESULTS));
    }

    private PrEPMarpHepatitis.Source source(String client, String type, Date day) {
        return PrEPMarpHepatitis.sameDay(db, client, type, day, DEVICE_ZONE);
    }

    private static Visit withMarpLinks(Visit visit, PrEPMarpHepatitis.Source... sources) {
        Event event = JsonFormUtils.gson.fromJson(visit.getJson(), Event.class);
        for (PrEPMarpHepatitis.Source source : sources) {
            assertNotNull(source);
            event.addDetails(PrEPMarpHepatitis.key(source.type), source.link());
        }
        visit.setJson(JsonFormUtils.gson.toJson(event));
        visit.setPreProcessedJson(new Gson().toJson(event));
        return visit;
    }

    private void processMarpSpecimens(String client, String id, Date date) throws Exception {
        Event event = new Event().withBaseEntityId(client).withFormSubmissionId(id + "-registration")
                .withEventDate(date).withEventType(Constants.EVENT_TYPE.KVP_BIO_MEDICAL_SERVICE_VISIT);
        event.addObs(obs("hep_b_testing", "yes"));
        event.addObs(obs("hep_c_testing", "yes"));
        Visit visit = NCUtil.eventToVisit(event, id);
        visit.setPreProcessedJson(new Gson().toJson(event));
        repository.addVisit(visit);
        assertTrue(MarpVisitProcessing.enqueue(repository, visit, "test", current -> true, this::enqueue));
        for (Event registration : MarpVisitProcessing.followUps(visit)) {
            ContentValues row = new ContentValues();
            row.put("base_entity_id", (String) observation(registration, "visit_id"));
            row.put("entity_id", client);
            row.put("test_type", (String) observation(registration, "test_type"));
            row.put("test_date", JsonFormUtils.gson.toJsonTree(observation(registration, "test_date")).getAsString());
            row.put("form_submission_id", registration.getFormSubmissionId());
            db.insertOrThrow(KVP_HEPATITIS_TEST_RESULTS, null, row);
        }
        markProjected(Collections.singletonList(event.getFormSubmissionId()));
    }

    private void saveScreening(Visit visit, String previous) {
        repository.savePrEPVisit(visit, previous != null, previous, SAVE_DRAFT, visit.getDate(),
                DEVICE_ZONE, () -> true, true);
    }

    private void submit(Visit visit, String previous) {
        repository.savePrEPVisit(visit, true, previous, SUBMIT, visit.getDate(), DEVICE_ZONE, () -> true);
    }

    private void record(Visit visit, String type, String selected, String result) {
        PrEPHepatitisSpecimens.recordLocalResult(db, PrEPHepatitisSpecimens.rowId(visit.getVisitId(), type),
                visit.getBaseEntityId(), type, selected, result);
    }

    private PrEPHepatitisSpecimens.LocalResult specimen(Visit visit, String type) {
        return PrEPHepatitisSpecimens.forProcessing(db, visit, type);
    }

    private static Visit waiting(String client, String id, String submission, Date date) throws Exception {
        return visit(client, id, submission, date, "yes", "no", null);
    }

    private static Visit visit(String client, String id, String submission, Date date, String hbvTested,
                               String hbvReturned, String hbvResult) throws Exception {
        Event event = new Event();
        event.setBaseEntityId(client);
        event.setEventType(Constants.EVENT_TYPE.PrEP_FOLLOWUP_VISIT);
        event.setEventDate(date);
        event.setFormSubmissionId(submission);
        event.addObs(obs("place", "facility"));
        event.addObs(obs("diabetes", "no"));
        event.addObs(obs("tested_hbv", hbvTested));
        event.addObs(obs("hbv_result_given", hbvReturned));
        if (hbvResult != null) {
            event.addObs(obs("hbv_results", hbvResult));
        }
        event.addObs(obs("tested_hcv", "yes"));
        event.addObs(obs("hcv_result_given", "no"));
        Visit visit = NCUtil.eventToVisit(event, id);
        visit.setPreProcessedJson(new Gson().toJson(event));
        visit.setCreatedAt(date);
        visit.setUpdatedAt(date);
        return visit;
    }

    private static Obs obs(String key, String value) {
        return new Obs("concept", "text", key, "", Collections.singletonList(value),
                Collections.emptyList(), null, key);
    }

    private void enqueue(Event event) {
        ContentValues row = new ContentValues();
        row.put("formSubmissionId", event.getFormSubmissionId());
        row.put("baseEntityId", event.getBaseEntityId());
        row.put("eventType", event.getEventType());
        row.put("syncStatus", "unprocessed");
        row.put("updatedAt", "1");
        row.put("json", JsonFormUtils.gson.toJson(event));
        db.insertOrThrow("event", null, row);
        queued.add(event);
    }

    private void markProjected(List<String> ids) {
        for (String id : ids) {
            ContentValues values = new ContentValues();
            values.put("syncStatus", "processed");
            db.update("event", values, "formSubmissionId = ?", new String[]{id});
        }
    }

    private Event registration(Visit visit, String type) {
        return queued.stream()
                .filter(event -> PrEPHepatitisSpecimens.rowId(visit.getVisitId(), type)
                        .equals(observation(event, "visit_id"))).findFirst().get();
    }

    private static Object observation(Event event, String name) {
        return event.getObs() == null ? null : event.getObs().stream()
                .filter(obs -> name.equals(obs.getFieldCode())).map(Obs::getValue).findFirst().orElse(null);
    }

    private int count(String table) {
        try (Cursor cursor = db.rawQuery("SELECT COUNT(*) FROM " + table, null)) {
            assertTrue(cursor.moveToFirst());
            return cursor.getInt(0);
        }
    }

    private static void expectRejected(Runnable operation) {
        try {
            operation.run();
            fail("Expected stale or conflicting specimen selection to fail");
        } catch (IllegalStateException expected) {
            // Expected.
        }
    }
}
