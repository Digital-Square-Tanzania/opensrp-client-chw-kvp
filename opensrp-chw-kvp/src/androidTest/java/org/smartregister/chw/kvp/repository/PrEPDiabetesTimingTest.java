package org.smartregister.chw.kvp.repository;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.smartregister.chw.kvp.repository.VisitRepository.PrEPVisitWrite.SAVE_DRAFT;
import static org.smartregister.chw.kvp.repository.VisitRepository.PrEPVisitWrite.SUBMIT;
import static org.smartregister.chw.kvp.util.Constants.EVENT_TYPE.PrEP_FOLLOWUP_VISIT;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import net.zetetic.database.sqlcipher.SQLiteDatabase;

import org.joda.time.DateTime;
import org.joda.time.DateTimeZone;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.smartregister.chw.kvp.domain.Visit;
import org.smartregister.chw.kvp.domain.VisitDetail;
import org.smartregister.chw.kvp.util.PrEPDiabetesScreening;

import java.util.Collections;
import java.util.Date;
import java.util.TimeZone;

@RunWith(AndroidJUnit4.class)
public class PrEPDiabetesTimingTest {
    private static final String CLIENT = "synthetic-timing-client";
    private static final String VISIT = "synthetic-timing-visit";
    private static final String DRAFT = "synthetic-timing-draft";
    private static final String STATUS = "diabetes_screening";
    private static final TimeZone ZONE = TimeZone.getTimeZone("Africa/Dar_es_Salaam");
    private static final Date SERVICE = DateTime.parse("2026-11-30T07:07:07.763Z").toDate();
    private static final long LOCK = SERVICE.getTime() - 3;
    private static final long CREATED = LOCK + 7;
    private static final long LATER = DateTime.parse("2026-12-01T06:11:08Z").getMillis();

    private SQLiteDatabase database;
    private VisitRepository repository;

    @Before
    public void setUp() {
        System.loadLibrary("sqlcipher");
        database = SQLiteDatabase.openDatabase(":memory:", "", null, SQLiteDatabase.CREATE_IF_NECESSARY, null);
        VisitRepository.createTable(database);
        database.execSQL(VisitRepository.ADD_VISIT_GROUP_COLUMN);
        VisitDetailsRepository.createTable(database);
        repository = new VisitRepository() {
            @Override
            public SQLiteDatabase getReadableDatabase() {
                return database;
            }

            @Override
            public SQLiteDatabase getWritableDatabase() {
                return database;
            }
        };
    }

    @After
    public void tearDown() {
        database.close();
    }

    @Test
    public void firstWriteKeepsActionLockInsideNewVisitLifetime() throws Exception {
        Visit fresh = snapshot(DRAFT, CREATED);
        repository.savePrEPVisit(fresh, false, null, SAVE_DRAFT, new Date(LOCK), ZONE, () -> true);

        Visit stored = repository.getPrEPDraft(CLIENT, VISIT, DRAFT, new Date(CREATED), ZONE);
        assertNotNull(stored);
        assertEquals(LOCK, stored.getCreatedAt().getTime());
        assertEquals(CREATED, stored.getUpdatedAt().getTime());
        assertEquals(SERVICE, stored.getDate());
        assertEquals(LOCK, savedAt());
        assertEquals("not_screened", PrEPDiabetesScreening.readDraft(repository, stored).status);
    }

    @Test
    public void linkedOldOrderingSurvivesCarriedSubmitAndPriorCutoff() throws Exception {
        Visit draft = seedOldDraft();
        assertEquals("not_screened", PrEPDiabetesScreening.readDraft(repository, draft).status);
        assertEquals(LOCK, savedAt());

        Visit replacement = snapshot("synthetic-timing-submitted", LATER);
        repository.savePrEPVisit(replacement, true, DRAFT, SUBMIT, new Date(LATER), ZONE, () -> true);
        assertNull(PrEPDiabetesScreening.readDraft(repository, draft));
        assertNull(repository.getPrEPDraft(CLIENT, VISIT, DRAFT, new Date(LATER), ZONE));
        assertEquals(CREATED, replacement.getCreatedAt().getTime());
        assertEquals(SERVICE, replacement.getDate());
        assertEquals(LOCK, savedAt());
        assertEquals("not_screened", PrEPDiabetesScreening.readSubmitted(repository, replacement).status);
        assertNull(PrEPDiabetesScreening.readPrior(repository, replacement, LATER));
        assertNotNull(PrEPDiabetesScreening.readPrior(repository, replacement, LATER + 1));
    }

    @Test
    public void incompatibleLockTimingsStillRejectExactSnapshots() throws Exception {
        Visit draft = seedOldDraft();
        for (Object invalid : new Object[]{0, -1, "invalid", LOCK + 0.5d, LATER + 1,
                SERVICE.getTime() + 1, LOCK - 1000, LOCK - 86400000}) {
            database.execSQL("UPDATE prep_visit_state SET saved_at = ?", new Object[]{invalid});
            assertNull("invalid lock " + invalid, PrEPDiabetesScreening.readDraft(repository, draft));
        }
        database.execSQL("UPDATE prep_visit_state SET saved_at = ?", new Object[]{LOCK});
        database.execSQL("UPDATE visits SET updated_at = ?", new Object[]{CREATED - 1});
        assertNull(PrEPDiabetesScreening.readDraft(repository, draft));
        database.execSQL("UPDATE visits SET updated_at = ?, visit_date = ?", new Object[]{LATER, SERVICE.getTime() + 1});
        assertNull(PrEPDiabetesScreening.readDraft(repository, draft));
    }

    @Test
    public void earlyLockStillRequiresMatchingWireDatesAndLinkedObservation() throws Exception {
        Visit draft = seedOldDraft();
        String pending = draft.getPreProcessedJson();
        String mismatched = new JSONObject(pending).put("eventDate", "2026-11-30T07:07:07.764+00:00").toString();
        database.execSQL("UPDATE visits SET pre_processed = ?", new Object[]{mismatched});
        draft.setPreProcessedJson(mismatched);
        assertNull(PrEPDiabetesScreening.readDraft(repository, draft));

        database.execSQL("UPDATE visits SET pre_processed = ?", new Object[]{pending});
        draft.setPreProcessedJson(pending);
        database.execSQL("UPDATE visit_details SET details = 'screened'");
        assertNull(PrEPDiabetesScreening.readDraft(repository, draft));
        database.execSQL("UPDATE visit_details SET details = 'not_screened', created_at = ?",
                new Object[]{CREATED - 1});
        assertNull(PrEPDiabetesScreening.readDraft(repository, draft));
        database.execSQL("UPDATE visit_details SET created_at = ?, visit_id = 'foreign'",
                new Object[]{CREATED});
        assertNull(PrEPDiabetesScreening.readDraft(repository, draft));
    }

    @Test
    public void earlyLockDoesNotRescueAmbiguousOrForeignVisitIdentity() throws Exception {
        Visit draft = seedOldDraft();
        draft.setBaseEntityId("foreign");
        assertNull(PrEPDiabetesScreening.readDraft(repository, draft));
        draft.setBaseEntityId(CLIENT);
        draft.setFormSubmissionId("stale");
        assertNull(PrEPDiabetesScreening.readDraft(repository, draft));
        draft.setFormSubmissionId(DRAFT);

        Visit duplicate = snapshot(DRAFT, LATER);
        duplicate.setVisitId("synthetic-competing-visit");
        repository.addVisit(duplicate);
        assertNull(PrEPDiabetesScreening.readDraft(repository, draft));
    }

    private Visit seedOldDraft() throws Exception {
        Visit draft = snapshot(DRAFT, LATER);
        repository.savePrEPVisit(draft, false, null, SAVE_DRAFT, new Date(LOCK), ZONE, () -> true);
        database.execSQL("UPDATE visits SET created_at = ?", new Object[]{CREATED});
        return repository.getPrEPDraft(CLIENT, VISIT, DRAFT, new Date(LATER), ZONE);
    }

    private long savedAt() {
        try (android.database.Cursor rows = database.rawQuery("SELECT saved_at FROM prep_visit_state", null)) {
            assertTrue(rows.moveToFirst());
            return rows.getLong(0);
        }
    }

    private Visit snapshot(String submission, long updated) throws Exception {
        JSONObject observation = new JSONObject().put("fieldCode", STATUS).put("fieldType", "concept")
                .put("formSubmissionField", STATUS).put("values", new JSONArray().put("not_screened"));
        String event = new JSONObject().put("baseEntityId", CLIENT).put("formSubmissionId", submission)
                .put("eventType", PrEP_FOLLOWUP_VISIT).put("obs", new JSONArray().put(observation))
                .put("details", new JSONObject().put("prep_other_services_rule", "condoms"))
                .put("eventDate", new DateTime(SERVICE, DateTimeZone.UTC).toString("yyyy-MM-dd'T'HH:mm:ss.SSSZZ"))
                .toString();
        Visit visit = new Visit();
        visit.setVisitId(VISIT);
        visit.setBaseEntityId(CLIENT);
        visit.setVisitType(PrEP_FOLLOWUP_VISIT);
        visit.setFormSubmissionId(submission);
        visit.setDate(SERVICE);
        visit.setCreatedAt(new Date(CREATED));
        visit.setUpdatedAt(new Date(updated));
        visit.setJson(event);
        visit.setPreProcessedJson(event);
        visit.setProcessed(false);

        VisitDetail detail = new VisitDetail();
        detail.setVisitDetailsId("synthetic-detail-" + submission);
        detail.setVisitId(VISIT);
        detail.setVisitKey(STATUS);
        detail.setDetails("not_screened");
        detail.setJsonDetails(observation.toString());
        detail.setCreatedAt(new Date(CREATED));
        detail.setUpdatedAt(new Date(updated));
        detail.setProcessed(false);
        visit.setVisitDetails(Collections.singletonMap(STATUS, Collections.singletonList(detail)));
        return visit;
    }
}
