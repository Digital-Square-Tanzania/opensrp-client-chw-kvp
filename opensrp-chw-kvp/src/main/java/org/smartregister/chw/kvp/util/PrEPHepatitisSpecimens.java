package org.smartregister.chw.kvp.util;

import static org.smartregister.chw.kvp.util.Constants.TABLES.PREP_HEPATITIS_AND_CRCL_TEST_RESULTS;

import android.content.ContentValues;
import android.database.Cursor;

import com.google.gson.JsonPrimitive;

import net.zetetic.database.sqlcipher.SQLiteDatabase;

import org.apache.commons.lang3.StringUtils;
import org.smartregister.chw.kvp.domain.Visit;
import org.smartregister.chw.kvp.repository.VisitRepository;
import org.smartregister.util.JsonFormUtils;

import java.util.Date;
import java.util.TimeZone;
import java.util.UUID;

public final class PrEPHepatitisSpecimens {
    static final String HBV = "hep_b";
    static final String HCV = "hep_c";
    // Projection rows use local revisions until the existing registration event takes over.
    private static final String LOCAL_SUBMISSION_PREFIX = "prep-local-specimen:";
    private static final String IDENTITY = "base_entity_id = ? AND entity_id = ? AND test_type = ?";

    private PrEPHepatitisSpecimens() {
    }

    public static boolean isLocalSubmission(String submissionId) {
        return StringUtils.startsWith(submissionId, LOCAL_SUBMISSION_PREFIX);
    }

    /** Runs inside the Screening Card Save transaction. */
    public static void saveScreening(SQLiteDatabase db, Visit visit, Date savedAt, TimeZone zone) {
        saveSpecimen(db, visit, HBV, "hbv", savedAt, zone);
        saveSpecimen(db, visit, HCV, "hcv", savedAt, zone);
    }

    private static void saveSpecimen(SQLiteDatabase db, Visit visit, String type, String fieldSuffix,
                                     Date savedAt, TimeZone zone) {
        String rowId = rowId(visit.getVisitId(), type);
        String clientId = visit.getBaseEntityId();
        boolean tested = "yes".equals(PrEPVisitsUtil.getHepTesting(visit, "tested_" + fieldSuffix));
        String returned = PrEPVisitsUtil.getHepTesting(visit, fieldSuffix + "_result_given");
        String link = PrEPMarpHepatitis.savedLink(visit.getJson(), type);
        if (StringUtils.isNotBlank(link)) {
            PrEPMarpHepatitis.Source source = PrEPMarpHepatitis.sameDay(db, clientId, type, savedAt, zone);
            if (source == null || !source.link().equals(link) || !tested) {
                throw new IllegalStateException("The linked MARP specimen changed before Screening Card Save");
            }
            boolean waiting = "no".equals(returned);
            boolean matchesResult = "yes".equals(returned) && isHepatitisAnswer(source.result)
                    && source.result.equals(PrEPVisitsUtil.getHepTesting(visit, fieldSuffix + "_results"));
            if (!waiting && !matchesResult) {
                throw new IllegalStateException("The saved Screening answer conflicts with the linked MARP specimen");
            }
            try (Cursor independent = db.rawQuery("SELECT 1 FROM " + PREP_HEPATITIS_AND_CRCL_TEST_RESULTS
                    + " WHERE " + IDENTITY, new String[]{rowId, clientId, type})) {
                if (independent.moveToFirst()) {
                    throw new IllegalStateException("An independent PrEP specimen already exists for this visit");
                }
            }
            return;
        }
        LocalResult current = findLocal(db, rowId, clientId, type);
        if (current == null) {
            if (tested && "no".equals(returned)) {
                ContentValues values = new ContentValues();
                values.put("id", rowId);
                values.put("base_entity_id", rowId);
                values.put("entity_id", clientId);
                values.put("test_type", type);
                values.put("test_date", JsonFormUtils.gson.toJsonTree(visit.getDate()).getAsString());
                values.put("form_submission_id", newLocalSubmission());
                values.put("last_interacted_with", visit.getDate().getTime());
                values.put("is_closed", 0);
                db.insertOrThrow(PREP_HEPATITIS_AND_CRCL_TEST_RESULTS, null, values);
            }
            return;
        }

        if (!tested) {
            if (StringUtils.isNotBlank(current.result)) {
                throw new IllegalStateException("The selected PrEP specimen already has a recorded result");
            }
            db.delete(PREP_HEPATITIS_AND_CRCL_TEST_RESULTS, IDENTITY + " AND form_submission_id = ?",
                    new String[]{rowId, clientId, type, current.submissionId});
            return;
        }

        if ("yes".equals(returned)) {
            String answer = PrEPVisitsUtil.getHepTesting(visit, fieldSuffix + "_results");
            if (StringUtils.isNotBlank(current.result) && !current.result.equals(answer)) {
                throw new IllegalStateException("The Screening result conflicts with a recorded PrEP result");
            }
            if (StringUtils.isBlank(current.result) && isHepatitisAnswer(answer)) {
                updateLocalResult(db, rowId, clientId, type, current.submissionId, answer);
            }
        }
    }

    /** Uses the same row lock as visit processing, so a queued snapshot cannot miss a late entry. */
    public static void recordLocalResult(SQLiteDatabase db, String rowId, String clientId, String type,
                                         String selectedSubmission, String answer) {
        if ((!HBV.equals(type) && !HCV.equals(type)) || !isHepatitisAnswer(answer)
                || !isLocalSubmission(selectedSubmission) || !rowId.endsWith("-" + type)) {
            throw new IllegalArgumentException("Invalid local PrEP result selection");
        }
        String visitId = rowId.substring(0, rowId.length() - type.length() - 1);
        db.beginTransactionNonExclusive();
        try {
            // A processed visit may still be waiting for its queued registration to be projected.
            try (Cursor visit = db.rawQuery("SELECT 1 FROM " + VisitRepository.VISIT_TABLE
                    + " WHERE visit_id = ? AND base_entity_id = ? AND visit_type = ? AND processed = 0",
                    new String[]{visitId, clientId, Constants.EVENT_TYPE.PrEP_FOLLOWUP_VISIT})) {
                if (!visit.moveToFirst()) {
                    throw new IllegalStateException("The selected PrEP visit is unavailable for local result entry");
                }
            }
            updateLocalResult(db, rowId, clientId, type, selectedSubmission, answer);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    private static void updateLocalResult(SQLiteDatabase db, String rowId, String clientId, String type,
                                          String selectedSubmission, String answer) {
        ContentValues values = new ContentValues();
        values.put("test_results", answer);
        values.put("form_submission_id", newLocalSubmission());
        if (db.update(PREP_HEPATITIS_AND_CRCL_TEST_RESULTS, values, IDENTITY + " AND form_submission_id = ?",
                new String[]{rowId, clientId, type, selectedSubmission}) != 1) {
            throw new IllegalStateException("The selected PrEP specimen changed before saving");
        }
    }

    static LocalResult forProcessing(SQLiteDatabase db, Visit visit, String type) {
        // The KVP library also has consumers without the Facility result projection table.
        try (Cursor table = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?",
                new String[]{PREP_HEPATITIS_AND_CRCL_TEST_RESULTS})) {
            if (!table.moveToFirst()) {
                return null;
            }
        }
        return findLocal(db, rowId(visit.getVisitId(), type), visit.getBaseEntityId(), type);
    }

    private static LocalResult findLocal(SQLiteDatabase db, String rowId, String clientId, String type) {
        try (Cursor row = db.rawQuery("SELECT form_submission_id, test_results, test_date FROM "
                + PREP_HEPATITIS_AND_CRCL_TEST_RESULTS + " WHERE " + IDENTITY,
                new String[]{rowId, clientId, type})) {
            if (row.moveToFirst() && isLocalSubmission(row.getString(0))) {
                return new LocalResult(row.getString(0), row.getString(1), row.getString(2));
            }
            return null;
        }
    }

    static String rowId(String visitId, String type) {
        return visitId + "-" + type;
    }

    private static boolean isHepatitisAnswer(String answer) {
        return "negative".equals(answer) || "positive".equals(answer);
    }

    private static String newLocalSubmission() {
        return LOCAL_SUBMISSION_PREFIX + UUID.randomUUID();
    }

    static final class LocalResult {
        final String submissionId;
        final String result;
        final String date;

        LocalResult(String submissionId, String result, String date) {
            this.submissionId = submissionId;
            this.result = result;
            this.date = date;
        }

        Date specimenDate() {
            return JsonFormUtils.gson.fromJson(new JsonPrimitive(date), Date.class);
        }
    }
}
