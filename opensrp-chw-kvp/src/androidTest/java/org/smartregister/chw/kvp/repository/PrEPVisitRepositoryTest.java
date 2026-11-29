package org.smartregister.chw.kvp.repository;

import android.database.SQLException;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import net.zetetic.database.sqlcipher.SQLiteDatabase;

import org.joda.time.DateTime;
import org.joda.time.DateTimeZone;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.smartregister.chw.kvp.domain.Visit;
import org.smartregister.chw.kvp.domain.VisitDetail;

import java.util.Collections;
import java.util.Date;
import java.util.TimeZone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.smartregister.chw.kvp.repository.VisitRepository.PrEPVisitStatus.DRAFT;
import static org.smartregister.chw.kvp.repository.VisitRepository.PrEPVisitStatus.NO_VISIT;
import static org.smartregister.chw.kvp.repository.VisitRepository.PrEPVisitStatus.RETAINED_PROCESSED;
import static org.smartregister.chw.kvp.repository.VisitRepository.PrEPVisitStatus.RETAINED_UNPROCESSED;
import static org.smartregister.chw.kvp.repository.VisitRepository.PrEPVisitStatus.SUBMITTED;
import static org.smartregister.chw.kvp.repository.VisitRepository.PrEPVisitWrite.SAVE_DRAFT;
import static org.smartregister.chw.kvp.repository.VisitRepository.PrEPVisitWrite.SUBMIT;
import static org.smartregister.chw.kvp.util.Constants.EVENT_TYPE.KVP_BIO_MEDICAL_SERVICE_VISIT;
import static org.smartregister.chw.kvp.util.Constants.EVENT_TYPE.PrEP_FOLLOWUP_VISIT;

@RunWith(AndroidJUnit4.class)
public class PrEPVisitRepositoryTest {
    private static final String CLIENT = "synthetic-client";
    private static final String VISIT_ID = "synthetic-visit";
    private static final TimeZone ZONE = TimeZone.getTimeZone("Africa/Dar_es_Salaam");
    private static final Date BEFORE_MIDNIGHT = at(26, 23, 59);
    private static final Date MIDNIGHT = at(27, 0, 0);

    private SQLiteDatabase database;
    private VisitRepository repository;
    private VisitDetailsRepository detailsRepository;

    @Before
    public void setUp() {
        System.loadLibrary("sqlcipher");
        database = SQLiteDatabase.openDatabase(":memory:", "", null, SQLiteDatabase.CREATE_IF_NECESSARY, null);
        VisitRepository.createTable(database);
        database.execSQL(VisitRepository.ADD_VISIT_GROUP_COLUMN);
        VisitDetailsRepository.createTable(database);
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
        detailsRepository = new VisitDetailsRepository() {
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
    public void absentSaveAndEmptyDetailsLeaveNoVisit() {
        assertEquals(NO_VISIT, read(BEFORE_MIDNIGHT).getStatus());
        Visit empty = visit(VISIT_ID, "empty", CLIENT, BEFORE_MIDNIGHT);
        empty.setVisitDetails(Collections.emptyMap());

        try {
            save(empty, null, SUBMIT);
            fail("An empty save was accepted");
        } catch (IllegalArgumentException expected) {
            assertEquals(NO_VISIT, read(BEFORE_MIDNIGHT).getStatus());
            assertNull(repository.getVisitByVisitId(VISIT_ID));
        }
    }

    @Test
    public void identicalCardPayloadIsDraftUntilExplicitlySubmitted() {
        Visit draft = visit(VISIT_ID, "draft", CLIENT, BEFORE_MIDNIGHT);
        save(draft, null, SAVE_DRAFT);
        VisitRepository.PrEPVisitDay reopened = read(BEFORE_MIDNIGHT);
        assertEquals(DRAFT, reopened.getStatus());
        assertEquals(VISIT_ID, reopened.getVisitId());
        assertEquals("draft", reopened.getFormSubmissionId());
        assertEquals("visit_type", detailsRepository.getVisits(reopened.getVisitId()).get(0).getVisitKey());
        assertFalse(repository.canProcessPrEPVisit(draft));

        Visit finalVisit = visit(VISIT_ID, "final", CLIENT, BEFORE_MIDNIGHT);
        assertEquals(draft.getJson(), finalVisit.getJson());
        save(finalVisit, reopened.getFormSubmissionId(), SUBMIT);

        assertEquals(SUBMITTED, read(BEFORE_MIDNIGHT).getStatus());
        assertFalse(repository.getVisitByVisitId(VISIT_ID).getProcessed());
        assertTrue(repository.canProcessPrEPVisit(finalVisit));
        assertFalse(repository.canProcessPrEPVisit(draft));
        assertEquals(1, detailsRepository.getVisits(VISIT_ID).size());
        repository.completeProcessing(VISIT_ID);
        assertTrue(repository.getVisitByVisitId(VISIT_ID).getProcessed());
        assertEquals(SUBMITTED, read(BEFORE_MIDNIGHT).getStatus());
    }

    @Test
    public void visitInsertFailureRollsBackFirstWriteAndAllowsRetry() {
        Visit submission = visit(VISIT_ID, "final", CLIENT, BEFORE_MIDNIGHT);
        failInsert("visits");
        try {
            save(submission, null, SUBMIT);
            fail("A failed visit write reported success");
        } catch (SQLException expected) {
            assertEquals(NO_VISIT, read(BEFORE_MIDNIGHT).getStatus());
            assertTrue(detailsRepository.getVisits(VISIT_ID).isEmpty());
        }

        database.execSQL("DROP TRIGGER synthetic_failure");
        save(submission, null, SUBMIT);
        assertEquals(SUBMITTED, read(BEFORE_MIDNIGHT).getStatus());
    }

    @Test
    public void detailFailureRollsBackDraftReplacementAndAllowsRetry() {
        Visit draft = visit(VISIT_ID, "draft", CLIENT, BEFORE_MIDNIGHT);
        save(draft, null, SAVE_DRAFT);
        Visit submission = visit(VISIT_ID, "final", CLIENT, BEFORE_MIDNIGHT);

        failInsert("visit_details");
        try {
            save(submission, "draft", SUBMIT);
            fail("A failed detail write reported success");
        } catch (SQLException expected) {
            assertEquals(DRAFT, read(BEFORE_MIDNIGHT).getStatus());
            assertEquals("draft", repository.getVisitByVisitId(VISIT_ID).getFormSubmissionId());
            assertEquals("detail-draft", detailsRepository.getVisits(VISIT_ID).get(0).getVisitDetailsId());
        }

        database.execSQL("DROP TRIGGER synthetic_failure");
        save(submission, "draft", SUBMIT);
        assertEquals(SUBMITTED, read(BEFORE_MIDNIGHT).getStatus());
        assertEquals("detail-final", detailsRepository.getVisits(VISIT_ID).get(0).getVisitDetailsId());
    }

    @Test
    public void stateWriteFailureDoesNotLeaveVisitOrDetails() {
        save(visit("other", "other", "another-client", BEFORE_MIDNIGHT), null, SAVE_DRAFT);
        failInsert("prep_visit_state");
        try {
            save(visit(VISIT_ID, "final", CLIENT, BEFORE_MIDNIGHT), null, SUBMIT);
            fail("A failed state write reported success");
        } catch (SQLException expected) {
            assertEquals(NO_VISIT, read(BEFORE_MIDNIGHT).getStatus());
            assertNull(repository.getVisitByVisitId(VISIT_ID));
            assertTrue(detailsRepository.getVisits(VISIT_ID).isEmpty());
        }
    }

    @Test
    public void rolloverStartsFreshWhilePreviousFinalIsUnprocessed() {
        save(visit(VISIT_ID, "final", CLIENT, BEFORE_MIDNIGHT), null, SUBMIT);
        try {
            save(visit("second", "duplicate", CLIENT, BEFORE_MIDNIGHT), null, SUBMIT);
            fail("A duplicate same-day start was accepted");
        } catch (IllegalStateException expected) {
            assertNull(repository.getVisitByVisitId("second"));
        }

        assertEquals(NO_VISIT, read(MIDNIGHT).getStatus());
        Visit next = visit("second", "next", CLIENT, MIDNIGHT);
        save(next, null, SAVE_DRAFT);
        assertEquals(DRAFT, read(MIDNIGHT).getStatus());
        assertEquals(SUBMITTED, read(BEFORE_MIDNIGHT).getStatus());
        assertFalse(repository.getVisitByVisitId(VISIT_ID).getProcessed());
    }

    @Test
    public void retainedRowsReportProcessingOnlyAndOtherClientsAndEncountersAreIsolated() {
        Visit anotherEncounter = visit("biomedical", "other", CLIENT, BEFORE_MIDNIGHT);
        anotherEncounter.setVisitType(KVP_BIO_MEDICAL_SERVICE_VISIT);
        repository.addVisit(anotherEncounter);
        save(visit("other-client-visit", "other-client-submit", "another-client",
                BEFORE_MIDNIGHT), null, SUBMIT);
        assertEquals(NO_VISIT, read(BEFORE_MIDNIGHT).getStatus());

        Visit retained = visit(VISIT_ID, "retained", CLIENT, BEFORE_MIDNIGHT);
        repository.addVisit(retained);
        assertEquals(RETAINED_UNPROCESSED, read(BEFORE_MIDNIGHT).getStatus());
        assertTrue(repository.canProcessPrEPVisit(retained));
        repository.completeProcessing(VISIT_ID);
        assertEquals(RETAINED_PROCESSED, read(BEFORE_MIDNIGHT).getStatus());
        assertEquals(NO_VISIT, read(MIDNIGHT).getStatus());
    }

    @Test
    public void submissionDayUsesActionTimeEvenWhenVisitDateDiffers() {
        Visit visit = visit(VISIT_ID, "final", CLIENT, BEFORE_MIDNIGHT);
        repository.savePrEPVisit(visit, false, null, SUBMIT, MIDNIGHT, ZONE, () -> true);
        assertEquals(NO_VISIT, read(BEFORE_MIDNIGHT).getStatus());
        assertEquals(SUBMITTED, read(MIDNIGHT).getStatus());
        assertEquals(BEFORE_MIDNIGHT, repository.getVisitByVisitId(VISIT_ID).getDate());
    }

    @Test
    public void historyReplacementPreservesOriginalSubmittedDayAndRollsBackOnFailure() {
        Visit finalVisit = visit(VISIT_ID, "final", CLIENT, BEFORE_MIDNIGHT);
        save(finalVisit, null, SUBMIT);
        repository.completeProcessing(VISIT_ID);
        Visit saved = repository.getVisitByVisitId(VISIT_ID);
        Visit edit = visit(VISIT_ID, "history-edit", CLIENT, MIDNIGHT);

        failInsert("visit_details");
        try {
            repository.replacePrEPHistoryVisit(saved, edit, () -> fail("Delete queued after failed History write"));
            fail("A failed History write reported success");
        } catch (SQLException expected) {
            assertEquals(SUBMITTED, read(BEFORE_MIDNIGHT).getStatus());
            assertEquals("final", repository.getVisitByVisitId(VISIT_ID).getFormSubmissionId());
        }

        database.execSQL("DROP TRIGGER synthetic_failure");
        boolean[] queuedDeletion = {false};
        repository.replacePrEPHistoryVisit(saved, edit, () -> queuedDeletion[0] = true);
        assertTrue(queuedDeletion[0]);
        assertEquals(SUBMITTED, read(BEFORE_MIDNIGHT).getStatus());
        assertEquals(NO_VISIT, read(MIDNIGHT).getStatus());
        assertEquals("history-edit", repository.getVisitByVisitId(VISIT_ID).getFormSubmissionId());
        assertEquals("detail-history-edit", detailsRepository.getVisits(VISIT_ID).get(0).getVisitDetailsId());
    }

    @Test
    public void legacyNullSubmissionAdoptsExactRowAndFinalizesWithoutASecondVisit() {
        Visit retained = visit(VISIT_ID, null, CLIENT, BEFORE_MIDNIGHT);
        repository.addVisit(retained);
        assertEquals(VISIT_ID, repository.getPrEPDraft(CLIENT, VISIT_ID, null, BEFORE_MIDNIGHT, ZONE).getVisitId());
        assertNull(repository.getPrEPDraft(CLIENT, VISIT_ID, "wrong", BEFORE_MIDNIGHT, ZONE));
        assertNull(repository.getPrEPDraft("other-client", VISIT_ID, null, BEFORE_MIDNIGHT, ZONE));
        assertNull(repository.getPrEPDraft(CLIENT, VISIT_ID, null, MIDNIGHT, ZONE));

        Visit adopted = visit(VISIT_ID, "adopted", CLIENT, BEFORE_MIDNIGHT);
        repository.savePrEPVisit(adopted, true, null, SAVE_DRAFT, BEFORE_MIDNIGHT, ZONE, () -> true);
        assertEquals(DRAFT, read(BEFORE_MIDNIGHT).getStatus());
        assertNull(repository.getPrEPDraft(CLIENT, VISIT_ID, null, BEFORE_MIDNIGHT, ZONE));
        assertFalse(repository.canProcessPrEPVisit(retained));

        save(visit(VISIT_ID, "final", CLIENT, BEFORE_MIDNIGHT), "adopted", SUBMIT);
        assertEquals(SUBMITTED, read(BEFORE_MIDNIGHT).getStatus());
        assertEquals(1, repository.getVisits(CLIENT, PrEP_FOLLOWUP_VISIT).size());
    }

    @Test
    public void retainedProcessedLockWinsOverDraftAndUnprocessedRows() {
        Visit draft = visit(VISIT_ID, "draft", CLIENT, BEFORE_MIDNIGHT);
        save(draft, null, SAVE_DRAFT);
        Visit processed = visit("processed", "processed", CLIENT, at(26, 7, 0));
        processed.setProcessed(true);
        repository.addVisit(processed);
        repository.addVisit(visit("other-row", "other-row", CLIENT, BEFORE_MIDNIGHT));
        assertEquals(RETAINED_PROCESSED, read(BEFORE_MIDNIGHT).getStatus());
        assertNull(repository.getPrEPDraft(CLIENT, VISIT_ID, "draft", BEFORE_MIDNIGHT, ZONE));
        assertEquals(NO_VISIT, read(MIDNIGHT).getStatus());
    }

    @Test
    public void ineligibleClientCannotReplaceAnOpenDraft() {
        Visit draft = visit(VISIT_ID, "draft", CLIENT, BEFORE_MIDNIGHT);
        save(draft, null, SAVE_DRAFT);
        try {
            repository.savePrEPVisit(visit(VISIT_ID, "final", CLIENT, BEFORE_MIDNIGHT), true, "draft",
                    SUBMIT, BEFORE_MIDNIGHT, ZONE, () -> false);
            fail("A closed client was allowed to submit");
        } catch (IllegalStateException expected) {
            assertEquals(DRAFT, read(BEFORE_MIDNIGHT).getStatus());
            assertEquals("draft", read(BEFORE_MIDNIGHT).getFormSubmissionId());
        }
    }

    @Test
    public void newerDraftCannotInterceptSelectedHistoryOrProcessing() throws Exception {
        Visit older = visit(VISIT_ID, "final", CLIENT, BEFORE_MIDNIGHT);
        save(older, null, SUBMIT);
        Visit newer = visit("newer-draft", "draft", CLIENT, MIDNIGHT);
        save(newer, null, SAVE_DRAFT);
        assertEquals(VISIT_ID, repository.getLatestPrEPVisitOutsideDrafts(CLIENT).getVisitId());
        assertFalse(repository.processPrEPVisit(newer, ignored -> fail("Draft was enqueued")));
        assertTrue(repository.processPrEPVisit(older, selected -> assertEquals("final", selected.getFormSubmissionId())));

        Visit selected = repository.getPrEPVisit(CLIENT, VISIT_ID, "final");
        Visit replacement = visit(VISIT_ID, "history-edit", CLIENT, BEFORE_MIDNIGHT);
        boolean[] queued = {false};
        repository.replacePrEPHistoryVisit(selected, replacement, () -> queued[0] = true);

        assertTrue(queued[0]);
        assertEquals("history-edit", repository.getVisitByVisitId(VISIT_ID).getFormSubmissionId());
        assertEquals("draft", read(MIDNIGHT).getFormSubmissionId());
        assertFalse(repository.processPrEPVisit(older, ignored -> fail("Stale snapshot was enqueued")));
        assertEquals(VISIT_ID, repository.getLatestPrEPVisitOutsideDrafts(CLIENT).getVisitId());
    }

    @Test
    public void historyOfRetainedProcessedRowKeepsItsOriginalDayLock() {
        Visit retained = visit(VISIT_ID, "retained", CLIENT, BEFORE_MIDNIGHT);
        retained.setProcessed(true);
        repository.addVisit(retained);
        Visit replacement = visit(VISIT_ID, "history-edit", CLIENT, MIDNIGHT);
        repository.replacePrEPHistoryVisit(repository.getVisitByVisitId(VISIT_ID), replacement, () -> { });
        assertEquals(RETAINED_PROCESSED, read(BEFORE_MIDNIGHT).getStatus());
        assertEquals(NO_VISIT, read(MIDNIGHT).getStatus());
    }

    @Test
    public void retainedDetailReadFailsBeforeReturningAnIncompleteSnapshot() {
        Visit draft = visit(VISIT_ID, "draft", CLIENT, BEFORE_MIDNIGHT);
        save(draft, null, SAVE_DRAFT);
        assertEquals(1, detailsRepository.getPrEPVisitDetails(VISIT_ID).size());
        database.execSQL("UPDATE visit_details SET created_at = 'invalid' WHERE visit_id = 'synthetic-visit'");

        try {
            detailsRepository.getPrEPVisitDetails(VISIT_ID);
            fail("A partial detail snapshot was returned");
        } catch (NumberFormatException expected) {
            assertEquals(DRAFT, read(BEFORE_MIDNIGHT).getStatus());
            assertEquals("draft", read(BEFORE_MIDNIGHT).getFormSubmissionId());
        }
    }

    private void save(Visit visit, String previousSubmissionId, VisitRepository.PrEPVisitWrite write) {
        repository.savePrEPVisit(visit, previousSubmissionId != null, previousSubmissionId,
                write, visit.getDate(), ZONE, () -> true);
    }

    private VisitRepository.PrEPVisitDay read(Date date) {
        return repository.getPrEPVisitDay(CLIENT, date, ZONE);
    }

    private void failInsert(String table) {
        database.execSQL("CREATE TRIGGER synthetic_failure BEFORE INSERT ON " + table
                + " BEGIN SELECT RAISE(ABORT, 'synthetic write failure'); END");
    }

    private static Date at(int day, int hour, int minute) {
        return new DateTime(2026, 11, day, hour, minute, DateTimeZone.forTimeZone(ZONE)).toDate();
    }

    private static Visit visit(String id, String submissionId, String client, Date date) {
        Visit visit = new Visit();
        visit.setVisitId(id);
        visit.setFormSubmissionId(submissionId);
        visit.setBaseEntityId(client);
        visit.setVisitType(PrEP_FOLLOWUP_VISIT);
        visit.setDate(date);
        visit.setCreatedAt(date);
        visit.setUpdatedAt(date);
        visit.setProcessed(false);
        visit.setJson("{\"obs\":[{\"fieldCode\":\"visit_type\",\"values\":[\"return\"]}]}");
        visit.setPreProcessedJson(visit.getJson());

        VisitDetail detail = new VisitDetail();
        detail.setVisitDetailsId("detail-" + submissionId);
        detail.setVisitId(id);
        detail.setVisitKey("visit_type");
        detail.setDetails("return");
        detail.setCreatedAt(date);
        detail.setUpdatedAt(date);
        detail.setProcessed(false);
        visit.setVisitDetails(Collections.singletonMap("visit_type", Collections.singletonList(detail)));
        return visit;
    }
}
