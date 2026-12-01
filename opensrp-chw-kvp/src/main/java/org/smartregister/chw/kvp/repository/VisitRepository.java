package org.smartregister.chw.kvp.repository;

import android.content.ContentValues;
import android.database.Cursor;

import net.zetetic.database.sqlcipher.SQLiteDatabase;

import org.apache.commons.lang3.StringUtils;
import org.greenrobot.eventbus.EventBus;
import org.joda.time.DateTimeZone;
import org.joda.time.LocalDate;
import org.smartregister.chw.kvp.domain.Visit;
import org.smartregister.chw.kvp.domain.VisitDetail;
import org.smartregister.chw.kvp.util.Constants;
import org.smartregister.chw.kvp.util.DBConstants;
import org.smartregister.chw.kvp.util.PrEPHepatitisSpecimens;
import org.smartregister.repository.BaseRepository;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.TimeZone;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

import timber.log.Timber;

public class VisitRepository extends BaseRepository {

    public static final String VISIT_TABLE = "visits";
    private static final String VISIT_ID = "visit_id";
    private static final String VISIT_TYPE = "visit_type";
    private static final String VISIT_GROUP = "visit_group";
    private static final String PARENT_VISIT_ID = "parent_visit_id";
    public static final String PARENT_VISIT_ID_INDEX = "CREATE INDEX " + VISIT_TABLE + "_" + PARENT_VISIT_ID + "_index ON " + VISIT_TABLE
            + "(" + PARENT_VISIT_ID + " COLLATE NOCASE );";
    private static final String BASE_ENTITY_ID = "base_entity_id";
    private static final String VISIT_DATE = "visit_date";
    private static final String VISIT_JSON = "visit_json";
    private static final String PRE_PROCESSED = "pre_processed";
    private static final String FORM_SUBMISSION_ID = "form_submission_id";
    private static final String PROCESSED = "processed";
    private static final String UPDATED_AT = "updated_at";
    private static final String CREATED_AT = "created_at";
    private static final String PREP_VISIT_STATE = "prep_visit_state";
    private static final String PREP_SAVED_AT = "saved_at";
    private static final String PREP_SUBMITTED = "submitted";
    private static final int PREP_RETAINED_PROCESSED = 2;
    private static final String CREATE_PREP_VISIT_STATE_TABLE = "CREATE TABLE IF NOT EXISTS "
            + PREP_VISIT_STATE + " (" + VISIT_ID + " TEXT PRIMARY KEY NOT NULL, "
            + PREP_SAVED_AT + " INTEGER NOT NULL, " + PREP_SUBMITTED + " INTEGER NOT NULL)";
    private static final String CREATE_VISIT_TABLE =
            "CREATE TABLE " + VISIT_TABLE + "("
                    + VISIT_ID + " VARCHAR NULL, "
                    + VISIT_TYPE + " VARCHAR NULL, "
                    + PARENT_VISIT_ID + " VARCHAR NULL, "
                    + BASE_ENTITY_ID + " VARCHAR NULL, "
                    + VISIT_DATE + " VARCHAR NULL, "
                    + VISIT_JSON + " VARCHAR NULL, "
                    + PRE_PROCESSED + " VARCHAR NULL, "
                    + FORM_SUBMISSION_ID + " VARCHAR NULL, "
                    + PROCESSED + " Integer NULL, "
                    + UPDATED_AT + " DATETIME NULL, "
                    + CREATED_AT + " DATETIME NULL)";
    private static final String BASE_ENTITY_ID_INDEX = "CREATE INDEX " + VISIT_TABLE + "_" + BASE_ENTITY_ID + "_index ON " + VISIT_TABLE
            + "("
            + BASE_ENTITY_ID + " COLLATE NOCASE , "
            + VISIT_TYPE + " COLLATE NOCASE , "
            + VISIT_DATE + " COLLATE NOCASE"
            + ");";
    private String[] VISIT_COLUMNS = {VISIT_ID, VISIT_TYPE, VISIT_GROUP, PARENT_VISIT_ID, BASE_ENTITY_ID, VISIT_DATE, VISIT_JSON, PRE_PROCESSED, FORM_SUBMISSION_ID, PROCESSED, UPDATED_AT, CREATED_AT};

    public static String ADD_VISIT_GROUP_COLUMN = "ALTER TABLE " + VISIT_TABLE + " ADD COLUMN " + VISIT_GROUP + " VARCHAR;";

    public static void createTable(SQLiteDatabase database) {
        database.execSQL(CREATE_VISIT_TABLE);
        database.execSQL(BASE_ENTITY_ID_INDEX);
        database.execSQL(PARENT_VISIT_ID_INDEX);
    }

    private ContentValues createValues(Visit visit) {
        ContentValues values = new ContentValues();
        values.put(VISIT_ID, visit.getVisitId());
        values.put(VISIT_TYPE, visit.getVisitType());
        values.put(VISIT_GROUP, visit.getVisitGroup());
        values.put(PARENT_VISIT_ID, visit.getParentVisitID());
        values.put(BASE_ENTITY_ID, visit.getBaseEntityId());
        values.put(VISIT_DATE, visit.getDate() != null ? visit.getDate().getTime() : null);
        values.put(VISIT_JSON, visit.getJson());
        values.put(PRE_PROCESSED, visit.getPreProcessedJson());
        values.put(FORM_SUBMISSION_ID, visit.getFormSubmissionId());
        values.put(PROCESSED, visit.getProcessed());
        values.put(UPDATED_AT, visit.getUpdatedAt().getTime());
        values.put(CREATED_AT, visit.getCreatedAt().getTime());
        return values;
    }

    public void addVisit(Visit visit) {
        addVisit(visit, getWritableDatabase());
    }

    public void addVisit(Visit visit, SQLiteDatabase database) {
        if (visit == null) {
            return;
        }
        // Handle updated home visit details
        database.insert(VISIT_TABLE, null, createValues(visit));
        EventBus.getDefault().post(visit);
    }

    public enum PrEPVisitWrite {
        SAVE_DRAFT, SUBMIT
    }

    public enum PrEPVisitStatus {
        NO_VISIT, DRAFT, SUBMITTED, RETAINED_UNPROCESSED, RETAINED_PROCESSED
    }

    public static final class PrEPVisitDay {
        private final PrEPVisitStatus status;
        private final String visitId;
        private final String formSubmissionId;

        private final long savedAt;
        private final boolean processed;

        private PrEPVisitDay(PrEPVisitStatus status, String visitId, String formSubmissionId, long savedAt,
                             boolean processed) {
            this.savedAt = savedAt;
            this.processed = processed;
            this.status = status;
            this.visitId = visitId;
            this.formSubmissionId = formSubmissionId;
        }

        public PrEPVisitStatus getStatus() {
            return status;
        }

        public String getVisitId() {
            return visitId;
        }

        public String getFormSubmissionId() {
            return formSubmissionId;
        }

        public boolean isProcessed() {
            return processed;
        }
    }

    /**
     * Reads one client's exact PrEP follow-up encounter on the device calendar day.
     * Explicit submissions and retained processed rows lock the day. Otherwise
     * prefer an established draft before offering a retained unprocessed row.
     */
    public PrEPVisitDay getPrEPVisitDay(String baseEntityId, Date now, TimeZone deviceTimeZone) {
        SQLiteDatabase database = getReadableDatabase();
        if (!hasPrEPVisitStateTable(database)) {
            PrEPVisitDay retained = readPrEPVisitDay(database, baseEntityId, now, deviceTimeZone, false);
            // The first explicit save could have created the table during the retained query.
            if (!hasPrEPVisitStateTable(database)) {
                return retained;
            }
        }
        return readPrEPVisitDay(database, baseEntityId, now, deviceTimeZone, true);
    }

    private boolean hasPrEPVisitStateTable(SQLiteDatabase database) {
        try (Cursor cursor = database.rawQuery("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?",
                new String[]{PREP_VISIT_STATE})) {
            return cursor.moveToFirst();
        }
    }

    private PrEPVisitDay readPrEPVisitDay(SQLiteDatabase database, String baseEntityId, Date now,
                                          TimeZone deviceTimeZone, boolean hasStateTable) {
        DateTimeZone zone = DateTimeZone.forTimeZone(deviceTimeZone);
        LocalDate day = new LocalDate(now.getTime(), zone);
        String from = Long.toString(day.toDateTimeAtStartOfDay(zone).getMillis());
        String to = Long.toString(day.plusDays(1).toDateTimeAtStartOfDay(zone).getMillis());
        String submitted = hasStateTable ? "s." + PREP_SUBMITTED : "NULL";
        String query = prEPVisitDayQuery(hasStateTable)
                + " AND clinic_time >= CAST(? AS INTEGER) AND clinic_time < CAST(? AS INTEGER)"
                + " ORDER BY CASE WHEN " + submitted + " = 1 THEN 0 WHEN " + submitted
                + " = " + PREP_RETAINED_PROCESSED + " OR (" + submitted + " IS NULL AND v."
                + PROCESSED + " = 1) THEN 1 WHEN " + submitted + " = 0 THEN 2 ELSE 3 END,"
                + " clinic_time DESC, v.rowid DESC LIMIT 1";
        try (Cursor cursor = database.rawQuery(query,
                new String[]{baseEntityId, Constants.EVENT_TYPE.PrEP_FOLLOWUP_VISIT, from, to})) {
            return cursor.moveToFirst() ? prEPVisitDay(cursor)
                    : new PrEPVisitDay(PrEPVisitStatus.NO_VISIT, null, null, 0, false);
        }
    }

    /**
     * Earlier local visits that can still own a profile action. Include processed rows
     * so the caller can check exact local projection receipts. Only explicitly saved drafts carry across days.
     */
    public List<PrEPVisitDay> getEarlierPrEPVisitDays(String clientId, Date now, TimeZone deviceTimeZone) {
        SQLiteDatabase database = getReadableDatabase();
        boolean hasStateTable = hasPrEPVisitStateTable(database);
        DateTimeZone zone = DateTimeZone.forTimeZone(deviceTimeZone);
        long today = new LocalDate(now.getTime(), zone).toDateTimeAtStartOfDay(zone).getMillis();
        String carried = hasStateTable ? "s." + PREP_SUBMITTED + " IN (0, 1, " + PREP_RETAINED_PROCESSED + ") OR " : "";
        String query = prEPVisitDayQuery(hasStateTable)
                + " AND clinic_time > 0 AND clinic_time < CAST(? AS INTEGER)"
                + " AND (" + carried + "v." + PROCESSED + " = 1)"
                + " ORDER BY clinic_time, v.rowid";
        List<PrEPVisitDay> visits = new ArrayList<>();
        try (Cursor cursor = database.rawQuery(query,
                new String[]{clientId, Constants.EVENT_TYPE.PrEP_FOLLOWUP_VISIT, Long.toString(today)})) {
            while (cursor.moveToNext()) {
                visits.add(prEPVisitDay(cursor));
            }
        }
        return visits;
    }

    private String prEPVisitDayQuery(boolean hasStateTable) {
        String savedAt = hasStateTable ? "COALESCE(s." + PREP_SAVED_AT + ", v." + VISIT_DATE + ")"
                : "v." + VISIT_DATE;
        String submitted = hasStateTable ? "s." + PREP_SUBMITTED : "NULL";
        String join = hasStateTable ? " LEFT JOIN " + PREP_VISIT_STATE + " s ON s." + VISIT_ID
                + " = v." + VISIT_ID : "";
        return "SELECT v." + VISIT_ID + ", v." + FORM_SUBMISSION_ID + ", v." + PROCESSED
                + ", " + submitted + ", CAST(" + savedAt + " AS INTEGER) AS clinic_time FROM "
                + VISIT_TABLE + " v" + join
                + " WHERE v." + BASE_ENTITY_ID + " = ? AND v." + VISIT_TYPE + " = ?";
    }

    private PrEPVisitDay prEPVisitDay(Cursor cursor) {
        PrEPVisitStatus status = cursor.getInt(2) == 1
                ? PrEPVisitStatus.RETAINED_PROCESSED : PrEPVisitStatus.RETAINED_UNPROCESSED;
        if (!cursor.isNull(3)) {
            int submitted = cursor.getInt(3);
            status = submitted == 1 ? PrEPVisitStatus.SUBMITTED
                    : submitted == PREP_RETAINED_PROCESSED ? PrEPVisitStatus.RETAINED_PROCESSED
                    : PrEPVisitStatus.DRAFT;
        }
        return new PrEPVisitDay(status, cursor.getString(0), cursor.getString(1), cursor.getLong(4),
                cursor.getInt(2) == 1);
    }

    public Visit getPrEPDraft(String clientId, String visitId, String submissionId, Date now, TimeZone zone) {
        SQLiteDatabase database = getReadableDatabase();
        if (readSelectedPrEPDraft(database, clientId, visitId, submissionId, now, zone,
                hasPrEPVisitStateTable(database)) == null) {
            return null;
        }
        Visit visit = getPrEPVisit(clientId, visitId, submissionId);
        return visit == null || visit.getProcessed() ? null : visit;
    }

    private PrEPVisitDay readSelectedPrEPDraft(SQLiteDatabase database, String clientId, String visitId,
                                               String submissionId, Date now, TimeZone zone, boolean hasStateTable) {
        PrEPVisitDay today = readPrEPVisitDay(database, clientId, now, zone, hasStateTable);
        if (matchesPrEPDraft(today, visitId, submissionId)) {
            return today;
        }
        if (hasStateTable && StringUtils.isNoneBlank(visitId, submissionId)) {
            String query = prEPVisitDayQuery(true) + " AND v." + VISIT_ID + " = ? AND v." + FORM_SUBMISSION_ID
                    + " = ? AND v." + PROCESSED + " = 0 AND s." + PREP_SUBMITTED + " = 0";
            try (Cursor cursor = database.rawQuery(query,
                    new String[]{clientId, Constants.EVENT_TYPE.PrEP_FOLLOWUP_VISIT, visitId, submissionId})) {
                if (cursor.moveToFirst()) {
                    long savedAt = cursor.getLong(4);
                    DateTimeZone dateZone = DateTimeZone.forTimeZone(zone);
                    long todayStart = new LocalDate(now.getTime(), dateZone)
                            .toDateTimeAtStartOfDay(dateZone).getMillis();
                    if (savedAt > 0 && savedAt < todayStart) {
                        PrEPVisitDay day = readPrEPVisitDay(database, clientId, new Date(savedAt), zone, true);
                        if (matchesPrEPDraft(day, visitId, submissionId)) {
                            return day;
                        }
                    }
                }
            }
        }
        return null;
    }

    public Visit getPrEPVisit(String clientId, String visitId, String submissionId) {
        Visit visit = getVisitByVisitId(visitId);
        return visit != null && clientId.equals(visit.getBaseEntityId())
                && Constants.EVENT_TYPE.PrEP_FOLLOWUP_VISIT.equals(visit.getVisitType())
                && Objects.equals(submissionId, visit.getFormSubmissionId()) ? visit : null;
    }

    private boolean matchesPrEPDraft(PrEPVisitDay day, String visitId, String submissionId) {
        return (day.status == PrEPVisitStatus.DRAFT || day.status == PrEPVisitStatus.RETAINED_UNPROCESSED)
                && Objects.equals(visitId, day.visitId) && Objects.equals(submissionId, day.formSubmissionId);
    }

    /**
     * Atomically stores a PrEP visit, its details and its explicit save action.
     * Use the action timestamp for the day, independently of the event date.
     * Replacing a draft keeps its visit ID and changes its submission ID.
     */
    public void savePrEPVisit(Visit visit, boolean replacing, String previousSubmissionId, PrEPVisitWrite write,
                             Date savedAt, TimeZone deviceTimeZone, BooleanSupplier eligible) {
        savePrEPVisit(visit, replacing, previousSubmissionId, write, savedAt, deviceTimeZone, eligible, false);
    }

    public void savePrEPVisit(Visit visit, boolean replacing, String previousSubmissionId, PrEPVisitWrite write,
                             Date savedAt, TimeZone deviceTimeZone, BooleanSupplier eligible, boolean screeningCardSave) {
        savePrEPVisit(visit, replacing, previousSubmissionId, write, savedAt, deviceTimeZone, eligible,
                screeningCardSave, null);
    }

    /** An ordinary Submit supplies a clock for the local evidence captured at the end of this transaction. */
    public void savePrEPVisit(Visit visit, boolean replacing, String previousSubmissionId, PrEPVisitWrite write,
                             Date savedAt, TimeZone deviceTimeZone, BooleanSupplier eligible, boolean screeningCardSave,
                             LongSupplier submitProofClock) {
        requireLocalPrEPVisit(visit);
        if (submitProofClock != null && write != PrEPVisitWrite.SUBMIT) {
            throw new IllegalArgumentException("PrEP Submit proof requires an ordinary Submit");
        }
        if (screeningCardSave && write != PrEPVisitWrite.SAVE_DRAFT) {
            throw new IllegalArgumentException("Screening Card Save requires a PrEP draft");
        }
        Objects.requireNonNull(write, "Explicit PrEP write action is required");
        if (visit.getFormSubmissionId().equals(previousSubmissionId)) {
            throw new IllegalArgumentException("A replacement requires a new submission ID");
        }
        SQLiteDatabase database = getWritableDatabase();
        if (database.inTransaction()) {
            throw new IllegalStateException("PrEP save requires its own transaction");
        }
        database.beginTransactionNonExclusive();
        try {
            if (!eligible.getAsBoolean()) {
                throw new IllegalStateException("The client is no longer eligible to record a PrEP visit");
            }
            database.execSQL(CREATE_PREP_VISIT_STATE_TABLE);
            if (submitProofClock != null) {
                PrEPSubmitProof.ensureSchema(database);
            }
            PrEPVisitDay day = readPrEPVisitDay(database, visit.getBaseEntityId(), savedAt,
                    deviceTimeZone, true);
            long stateTime = savedAt.getTime();
            if (!replacing) {
                try (Cursor cursor = database.query(VISIT_TABLE, new String[]{VISIT_ID}, VISIT_ID + " = ?",
                        new String[]{visit.getVisitId()}, null, null, null, "1")) {
                    if (day.status != PrEPVisitStatus.NO_VISIT || cursor.moveToFirst()) {
                        throw new IllegalStateException("A new PrEP visit cannot replace an existing visit");
                    }
                }
                // Form conversion builds the row after the ordinary save action starts.
                // Keep the first lock within the visit's lifetime without moving the service instant.
                if (stateTime > 0 && savedAt.before(visit.getCreatedAt())
                        && !visit.getUpdatedAt().before(visit.getCreatedAt())) {
                    visit.setCreatedAt(new Date(stateTime));
                }
            } else {
                Visit current = getVisitByVisitId(database, visit.getVisitId());
                PrEPVisitDay draft = matchesPrEPDraft(day, visit.getVisitId(), previousSubmissionId) ? day
                        : readSelectedPrEPDraft(database, visit.getBaseEntityId(), visit.getVisitId(),
                                previousSubmissionId, savedAt, deviceTimeZone, true);
                if (draft == null
                        || current == null || current.getProcessed()
                        || !visit.getBaseEntityId().equals(current.getBaseEntityId())
                        || !visit.getVisitType().equals(current.getVisitType())
                        || !Objects.equals(previousSubmissionId, current.getFormSubmissionId())) {
                    throw new IllegalStateException("The selected PrEP draft changed");
                }
                if (draft != day) {
                    // Keep a carried draft on its original clinic day when saving or submitting it.
                    stateTime = draft.savedAt;
                }
                deletePrEPVisitForReplacement(database, visit.getVisitId(), previousSubmissionId);
            }

            insertPrEPVisit(database, visit);
            ContentValues state = createPrEPState(visit, new Date(stateTime), write == PrEPVisitWrite.SUBMIT ? 1 : 0);
            if (submitProofClock != null) {
                state.put(PrEPSubmitProof.STATE_MARKER, visit.getFormSubmissionId());
            }
            if (database.replaceOrThrow(PREP_VISIT_STATE, null, state) == -1) {
                throw new IllegalStateException("Could not write PrEP visit state");
            }
            if (screeningCardSave) {
                PrEPHepatitisSpecimens.saveScreening(database, visit, savedAt, deviceTimeZone);
            }
            if (submitProofClock != null) {
                PrEPSubmitProof.capture(database, visit, savedAt.getTime(), stateTime, submitProofClock);
            }
            database.setTransactionSuccessful();
        } finally {
            database.endTransaction();
        }
        EventBus.getDefault().post(visit);
    }

    /**
     * Replaces a PrEP History row with the same visit ID. Its original local
     * submission state and day survive even if the edit changes the event date.
     */
    public void replacePrEPHistoryVisit(Visit previous, Visit replacement, Runnable queueEventDeletion) {
        requireLocalPrEPVisit(replacement);
        SQLiteDatabase database = getWritableDatabase();
        database.beginTransactionNonExclusive();
        try {
            Visit current = getVisitByVisitId(database, previous.getVisitId());
            if (current == null || !replacement.getVisitId().equals(current.getVisitId())
                    || !replacement.getBaseEntityId().equals(current.getBaseEntityId())
                    || !replacement.getVisitType().equals(current.getVisitType())
                    || !StringUtils.equals(previous.getFormSubmissionId(), current.getFormSubmissionId())
                    || current.getProcessed() != previous.getProcessed()
                    || isPrEPVisitDraft(database, current.getVisitId())) {
                throw new IllegalStateException("The PrEP visit changed before it could be edited");
            }
            deletePrEPVisitForReplacement(database, current.getVisitId(), current.getFormSubmissionId());
            insertPrEPVisit(database, replacement);
            if (current.getProcessed()) {
                database.execSQL(CREATE_PREP_VISIT_STATE_TABLE);
                try (Cursor cursor = database.query(PREP_VISIT_STATE, new String[]{VISIT_ID},
                        VISIT_ID + " = ?", new String[]{current.getVisitId()}, null, null, null, "1")) {
                    if (!cursor.moveToFirst() && database.insertOrThrow(PREP_VISIT_STATE, null,
                            createPrEPState(current, current.getDate(), PREP_RETAINED_PROCESSED)) == -1) {
                        throw new IllegalStateException("Could not preserve the retained PrEP day lock");
                    }
                }
                queueEventDeletion.run();
            }
            database.setTransactionSuccessful();
        } finally {
            database.endTransaction();
        }
        EventBus.getDefault().post(replacement);
    }

    private ContentValues createPrEPState(Visit visit, Date savedAt, int status) {
        ContentValues values = new ContentValues();
        values.put(VISIT_ID, visit.getVisitId());
        values.put(PREP_SAVED_AT, savedAt.getTime());
        values.put(PREP_SUBMITTED, status);
        return values;
    }

    public boolean canProcessPrEPVisit(Visit snapshot) {
        return canProcessPrEPVisit(getReadableDatabase(), snapshot);
    }

    private boolean canProcessPrEPVisit(SQLiteDatabase database, Visit snapshot) {
        Visit current = getVisitByVisitId(database, snapshot.getVisitId());
        return current != null && !current.getProcessed()
                && Constants.EVENT_TYPE.PrEP_FOLLOWUP_VISIT.equals(current.getVisitType())
                && current.getVisitType().equals(snapshot.getVisitType())
                && Objects.equals(snapshot.getBaseEntityId(), current.getBaseEntityId())
                && Objects.equals(snapshot.getFormSubmissionId(), current.getFormSubmissionId())
                && !isPrEPVisitDraft(database, current.getVisitId());
    }

    public boolean isPrEPVisitDraft(String visitId) {
        return isPrEPVisitDraft(getReadableDatabase(), visitId);
    }

    private boolean isPrEPVisitDraft(SQLiteDatabase database, String visitId) {
        if (!hasPrEPVisitStateTable(database)) {
            return false;
        }
        try (Cursor cursor = database.query(PREP_VISIT_STATE, new String[]{VISIT_ID},
                VISIT_ID + " = ? AND " + PREP_SUBMITTED + " = 0",
                new String[]{visitId}, null, null, null, "1")) {
            return cursor.moveToFirst();
        }
    }

    public Visit getLatestPrEPVisitOutsideDrafts(String clientId) {
        String encounter = Constants.EVENT_TYPE.PrEP_FOLLOWUP_VISIT;
        SQLiteDatabase database = getReadableDatabase();
        if (!hasPrEPVisitStateTable(database)) {
            return getLatestVisit(clientId, encounter, database);
        }
        String query = "SELECT v.* FROM " + VISIT_TABLE + " v WHERE v." + BASE_ENTITY_ID
                + " = ? AND v." + VISIT_TYPE + " = ? AND NOT EXISTS (SELECT 1 FROM " + PREP_VISIT_STATE
                + " s WHERE s." + VISIT_ID + " = v." + VISIT_ID + " AND s." + PREP_SUBMITTED + " = 0)"
                + " ORDER BY CAST(v." + VISIT_DATE + " AS INTEGER) DESC, v.rowid DESC LIMIT 1";
        List<Visit> visits = readVisits(database.rawQuery(query, new String[]{clientId, encounter}));
        return visits.isEmpty() ? null : visits.get(0);
    }

    public boolean processPrEPVisit(Visit snapshot, PrEPProcessingAction action) throws Exception {
        SQLiteDatabase database = getWritableDatabase();
        database.beginTransactionNonExclusive();
        try {
            if (!canProcessPrEPVisit(database, snapshot)) {
                return false;
            }
            action.enqueue(snapshot);
            ContentValues values = new ContentValues();
            values.put(PROCESSED, 1);
            values.put(PRE_PROCESSED, "");
            if (database.update(VISIT_TABLE, values, VISIT_ID + " = ?", new String[]{snapshot.getVisitId()}) != 1) {
                throw new IllegalStateException("Could not record PrEP processing");
            }
            database.setTransactionSuccessful();
            return true;
        } finally {
            database.endTransaction();
        }
    }

    public interface PrEPProcessingAction {
        void enqueue(Visit visit) throws Exception;
    }

    private void requireLocalPrEPVisit(Visit visit) {
        if (!Constants.EVENT_TYPE.PrEP_FOLLOWUP_VISIT.equals(visit.getVisitType())
                || StringUtils.isAnyBlank(visit.getBaseEntityId(), visit.getVisitId(), visit.getFormSubmissionId())
                || visit.getDate() == null || !Boolean.FALSE.equals(visit.getProcessed()) || visit.getVisitDetails() == null
                || visit.getVisitDetails().isEmpty()) {
            throw new IllegalArgumentException("A local PrEP follow-up with saved details is required");
        }
    }

    private void deletePrEPVisitForReplacement(SQLiteDatabase database, String visitId, String submissionId) {
        String submissionMatch = submissionId == null ? FORM_SUBMISSION_ID + " IS NULL" : FORM_SUBMISSION_ID + " = ?";
        String[] args = submissionId == null ? new String[]{visitId} : new String[]{visitId, submissionId};
        if (database.delete(VISIT_TABLE, VISIT_ID + " = ? AND " + submissionMatch, args) != 1) {
            throw new IllegalStateException("Could not replace the PrEP visit");
        }
        database.delete(VisitDetailsRepository.VISIT_DETAILS_TABLE, VISIT_ID + " = ?", new String[]{visitId});
        try (Cursor cursor = database.query(VisitDetailsRepository.VISIT_DETAILS_TABLE, new String[]{VISIT_ID},
                VISIT_ID + " = ?", new String[]{visitId}, null, null, null, "1")) {
            if (cursor.moveToFirst()) {
                throw new IllegalStateException("Could not replace the PrEP visit details");
            }
        }
    }

    private void insertPrEPVisit(SQLiteDatabase database, Visit visit) {
        if (database.insertOrThrow(VISIT_TABLE, null, createValues(visit)) == -1) {
            throw new IllegalStateException("Could not write the PrEP visit");
        }
        boolean hasDetails = false;
        for (List<VisitDetail> details : visit.getVisitDetails().values()) {
            for (VisitDetail detail : details) {
                if (!visit.getVisitId().equals(detail.getVisitId())) {
                    throw new IllegalArgumentException("PrEP detail belongs to a different visit");
                }
                VisitDetailsRepository.insertVisitDetailOrThrow(database, detail);
                hasDetails = true;
            }
        }
        if (!hasDetails) {
            throw new IllegalArgumentException("A PrEP visit must have saved details");
        }
    }

    public String getParentVisitEventID(String baseEntityID, String parentEventType, Date eventDate) {
        if (StringUtils.isBlank(baseEntityID) || StringUtils.isBlank(parentEventType) || eventDate == null)
            return null;

        String visitID = null;
        Cursor cursor = null;
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault());
        String sql = "select " + VISIT_ID + " from visits where base_entity_id = ? COLLATE NOCASE and visit_type = ? COLLATE NOCASE and strftime('%Y-%m-%d',visit_date / 1000, 'unixepoch') = ? ";
        try {
            cursor = getReadableDatabase().rawQuery(sql, new String[]{baseEntityID, parentEventType, sdf.format(eventDate)});
            if (cursor != null && cursor.getCount() > 0 && cursor.moveToFirst()) {
                while (!cursor.isAfterLast()) {
                    visitID = cursor.getString(cursor.getColumnIndex(VISIT_ID));
                    cursor.moveToNext();
                }
            }
        } catch (Exception e) {
            Timber.e(e);
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }

        return visitID;
    }

    public void deleteVisit(String visitID) {
        try {
            getWritableDatabase().delete(VISIT_TABLE, VISIT_ID + "= ?", new String[]{visitID});
            getWritableDatabase().delete(VisitDetailsRepository.VISIT_DETAILS_TABLE, VISIT_ID + "= ?", new String[]{visitID});
        } catch (Exception e) {
            Timber.e(e);
        }
    }

    public void completeProcessing(String visitID) {
        try {
            ContentValues values = new ContentValues();
            values.put(PROCESSED, 1);
            values.put(PRE_PROCESSED, "");
            getWritableDatabase().update(VISIT_TABLE, values, VISIT_ID + " = ?", new String[]{visitID});
        } catch (Exception e) {
            Timber.e(e);
        }
    }

    public boolean completeProcessing(SQLiteDatabase database, Visit visit) {
        ContentValues values = new ContentValues();
        values.put(PROCESSED, 1);
        values.put(PRE_PROCESSED, "");
        return database.update(VISIT_TABLE, values,
                VISIT_ID + " = ? AND " + FORM_SUBMISSION_ID + " = ? AND " + PROCESSED + " = 0",
                new String[]{visit.getVisitId(), visit.getFormSubmissionId()}) == 1;
    }

    public List<Visit> readVisits(Cursor cursor) {
        List<Visit> visits = new ArrayList<>();

        try {

            if (cursor != null && cursor.getCount() > 0 && cursor.moveToFirst()) {
                while (!cursor.isAfterLast()) {

                    Visit visit = new Visit();
                    visit.setVisitId(cursor.getString(cursor.getColumnIndex(VISIT_ID)));
                    visit.setVisitType(cursor.getString(cursor.getColumnIndex(VISIT_TYPE)));
                    visit.setVisitGroup(cursor.getString(cursor.getColumnIndex(VISIT_GROUP)));
                    visit.setParentVisitID(cursor.getString(cursor.getColumnIndex(PARENT_VISIT_ID)));
                    visit.setPreProcessedJson(cursor.getString(cursor.getColumnIndex(PRE_PROCESSED)));
                    visit.setBaseEntityId(cursor.getString(cursor.getColumnIndex(BASE_ENTITY_ID)));
                    visit.setDate(new Date(Long.parseLong(cursor.getString(cursor.getColumnIndex(VISIT_DATE)))));
                    visit.setJson(cursor.getString(cursor.getColumnIndex(VISIT_JSON)));
                    visit.setFormSubmissionId(cursor.getString(cursor.getColumnIndex(FORM_SUBMISSION_ID)));
                    visit.setProcessed(cursor.getInt(cursor.getColumnIndex(PROCESSED)) == 1);
                    visit.setCreatedAt(new Date(Long.parseLong(cursor.getString(cursor.getColumnIndex(CREATED_AT)))));
                    visit.setUpdatedAt(new Date(Long.parseLong(cursor.getString(cursor.getColumnIndex(UPDATED_AT)))));

                    visits.add(visit);
                    cursor.moveToNext();
                }
            }
        } catch (Exception e) {
            Timber.e(e);
        } finally {
            if (cursor != null)
                cursor.close();
        }
        return visits;
    }

    public List<Visit> getAllUnSynced(Long last_edit_time) {
        List<Visit> visits = new ArrayList<>();
        Cursor cursor = null;
        try {
            cursor = getReadableDatabase().query(VISIT_TABLE, VISIT_COLUMNS, PROCESSED + " = ? AND UPDATED_AT <= ? ", new String[]{"0", last_edit_time.toString()}, null, null, CREATED_AT + " ASC ", null);
            visits = readVisits(cursor);
        } catch (Exception e) {
            Timber.e(e);
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
        return visits;
    }

    public List<Visit> getAllUnSynced() {
        List<Visit> visits = new ArrayList<>();
        Cursor cursor = null;
        try {
            cursor = getReadableDatabase().query(VISIT_TABLE, VISIT_COLUMNS, PROCESSED + " = ? ", new String[]{"0"}, null, null, CREATED_AT + " ASC ", null);
            visits = readVisits(cursor);
        } catch (Exception e) {
            Timber.e(e);
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
        return visits;
    }

    public List<Visit> getAllVisitsProcessed(String visitType, String baseEntityId) {
        List<Visit> visits = new ArrayList<>();
        Cursor cursor = null;
        try {
            cursor = getReadableDatabase().query(VISIT_TABLE, VISIT_COLUMNS, PROCESSED + " = ? AND visit_type = ?  AND base_entity_id = ?", new String[]{"1", visitType, baseEntityId}, null, null, CREATED_AT + " ASC ", null);
            visits = readVisits(cursor);
        } catch (Exception e) {
            Timber.e(e);
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
        return visits;
    }



    public List<Visit> getAllUnSynced(Long last_edit_time, String baseEntityID) {
        List<Visit> visits = new ArrayList<>();
        Cursor cursor = null;
        try {
            cursor = getReadableDatabase().query(
                    VISIT_TABLE, VISIT_COLUMNS, PROCESSED + " = ? AND UPDATED_AT <= ? AND " + BASE_ENTITY_ID + " = ? ",
                    new String[]{"0", last_edit_time.toString(), baseEntityID}, null, null,
                    CREATED_AT + " ASC ", null);
            visits = readVisits(cursor);
        } catch (Exception e) {
            Timber.e(e);
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
        return visits;
    }

    public List<Visit> getVisits(String baseEntityID, String visitType) {
        List<Visit> visits = new ArrayList<>();
        Cursor cursor = null;
        try {
            cursor = getReadableDatabase().query(VISIT_TABLE, VISIT_COLUMNS, BASE_ENTITY_ID + " = ? AND " + VISIT_TYPE + " = ? ", new String[]{baseEntityID, visitType}, null, null, CREATED_AT + " ASC ", null);
            visits = readVisits(cursor);
        } catch (Exception e) {
            Timber.e(e);
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
        return visits;
    }

    public List<Visit> getVisitsByGroup(String visitGroup) {
        List<Visit> visits = new ArrayList<>();
        Cursor cursor = null;
        try {
            cursor = getReadableDatabase().query(VISIT_TABLE, VISIT_COLUMNS, VISIT_GROUP + " = ? ", new String[]{visitGroup}, null, null, CREATED_AT + " ASC ", null);
            visits = readVisits(cursor);
        } catch (Exception e) {
            Timber.e(e);
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
        return visits;
    }

    public List<Visit> getUniqueDayLatestThreeVisits(String baseEntityID, String visitType) {
        List<Visit> visits = new ArrayList<>();
        Cursor cursor = null;
        try {
            String query = "select STRFTIME('%Y%m%d', datetime((" + VISIT_DATE + ")/1000,'unixepoch')) as d,* from " + VISIT_TABLE + " where " + VISIT_TYPE + " = '" + visitType + "' AND " +
                    "" + BASE_ENTITY_ID + " = '" + baseEntityID + "'  group by d order by " + VISIT_DATE + " desc limit 3";
            cursor = getReadableDatabase().rawQuery(query, null);
            visits = readVisits(cursor);
        } catch (Exception e) {
            Timber.e(e);
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
        return visits;
    }

    public List<Visit> getVisitsByVisitId(String visitID) {
        List<Visit> visits = new ArrayList<>();
        Cursor cursor = null;
        try {
            cursor = getReadableDatabase().query(VISIT_TABLE, VISIT_COLUMNS, VISIT_ID + " = ? ", new String[]{visitID}, null, null, VISIT_DATE + " DESC ", null);
            visits = readVisits(cursor);
        } catch (Exception e) {
            Timber.e(e);
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
        return visits;
    }

    public Visit getVisitByVisitId(String visitID) {
        try {
            return getVisitByVisitId(getReadableDatabase(), visitID);
        } catch (Exception e) {
            Timber.e(e);
            return null;
        }
    }

    public Visit getVisitByVisitId(SQLiteDatabase database, String visitID) {
        Cursor cursor = database.query(VISIT_TABLE, VISIT_COLUMNS, VISIT_ID + " = ?",
                new String[]{visitID}, null, null, null, "2");
        try {
            if (cursor.getCount() != 1) {
                return null;
            }
            List<Visit> visits = readVisits(cursor);
            return visits.size() == 1 ? visits.get(0) : null;
        } finally {
            if (!cursor.isClosed()) {
                cursor.close();
            }
        }
    }

    public List<Visit> getChildEvents(String visitID) {
        List<Visit> visits = new ArrayList<>();
        Cursor cursor = null;
        try {
            cursor = getReadableDatabase().query(VISIT_TABLE, VISIT_COLUMNS, PARENT_VISIT_ID + " = ? ", new String[]{visitID}, null, null, VISIT_DATE + " DESC ", null);
            visits = readVisits(cursor);
        } catch (Exception e) {
            Timber.e(e);
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
        return visits;
    }

    public Visit getVisitByFormSubmissionID(String formSubmissionID) {
        if (StringUtils.isBlank(formSubmissionID))
            return null;

        List<Visit> visits = new ArrayList<>();
        Cursor cursor = null;
        try {
            cursor = getReadableDatabase().query(VISIT_TABLE, VISIT_COLUMNS, FORM_SUBMISSION_ID + " = ? ", new String[]{formSubmissionID}, null, null, VISIT_DATE + " DESC ", "1");
            visits = readVisits(cursor);
        } catch (Exception e) {
            Timber.e(e);
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
        return (visits.size() > 0) ? visits.get(0) : null;
    }

    public Visit getLatestVisit(String baseEntityID, String visitType) {
        return getLatestVisit(baseEntityID, visitType, null);
    }

    public Visit getLatestVisit(String baseEntityID, String visitType, SQLiteDatabase sqLiteDatabase) {
        if (sqLiteDatabase == null) {
            sqLiteDatabase = getReadableDatabase();
        }
        List<Visit> visits = new ArrayList<>();
        Cursor cursor = null;
        try {
            cursor = sqLiteDatabase.query(VISIT_TABLE, VISIT_COLUMNS, BASE_ENTITY_ID + " = ? AND " + VISIT_TYPE + " = ? ", new String[]{baseEntityID, visitType}, null, null, VISIT_DATE + " DESC ", "1");
            visits = readVisits(cursor);
        } catch (Exception e) {
            Timber.e(e);
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
        return (visits.size() > 0) ? visits.get(0) : null;
    }

    public void setNotVisitingDate(String date, String baseID) {
        try {
            ContentValues values = new ContentValues();
            values.put(DBConstants.KEY.VISIT_NOT_DONE, date);
            getWritableDatabase().update(Constants.TABLES.KVP_PrEP_REGISTER, values, DBConstants.KEY.BASE_ENTITY_ID + " = ?", new String[]{baseID});
        } catch (Exception e) {
            Timber.e(e);
        }
    }

    public String getLastInteractedWithAndVisitNotDone(String baseEntityID, String dateColumn) {
        SQLiteDatabase database = getReadableDatabase();
        Cursor cursor = null;
        try {
            if (database == null) {
                return null;
            }

            cursor = database.query(Constants.TABLES.KVP_PrEP_REGISTER, new String[]{dateColumn}, BASE_ENTITY_ID + " = ? " + COLLATE_NOCASE, new String[]{baseEntityID}, null, null, null);

            if (cursor != null && cursor.getCount() > 0 && cursor.moveToFirst()) {
                String date = cursor.getString(cursor.getColumnIndex(dateColumn));
                return date;
            }
        } catch (Exception e) {
            Timber.e(e);
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
        return null;

    }
}
