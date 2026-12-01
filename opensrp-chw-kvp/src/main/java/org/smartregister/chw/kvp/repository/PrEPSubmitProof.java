package org.smartregister.chw.kvp.repository;

import android.content.ContentValues;
import android.database.Cursor;

import net.zetetic.database.sqlcipher.SQLiteDatabase;

import org.apache.commons.lang3.StringUtils;
import org.json.JSONException;
import org.json.JSONObject;
import org.smartregister.chw.kvp.domain.Visit;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import java.util.function.LongSupplier;

/** Local, versioned evidence for the exact kidney details committed by ordinary PrEP Submit. */
public final class PrEPSubmitProof {
    public static final String TABLE = "prep_submit_kidney_proof";
    public static final String STATE_MARKER = "kidney_proof_submission";
    public static final int VERSION = 1;
    private static final String STATE = "prep_visit_state";
    private static final String KIDNEY = "kidney_disease";
    private static final String TREATMENT = "kidney_disease_treatment";
    private static final String KIDNEY_KEYS = " ('" + KIDNEY + "', '" + TREATMENT + "')";

    private PrEPSubmitProof() {
    }

    static void ensureSchema(SQLiteDatabase db) {
        if (!hasStateMarker(db)) {
            db.execSQL("ALTER TABLE " + STATE + " ADD COLUMN " + STATE_MARKER + " TEXT");
        }
        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE + " ("
                + "visit_id TEXT NOT NULL, submission_id TEXT NOT NULL, client_id TEXT NOT NULL, "
                + "encounter TEXT NOT NULL, version INTEGER NOT NULL, valid INTEGER NOT NULL, "
                + "clinic_lock INTEGER NOT NULL, captured_at INTEGER NOT NULL, "
                + "visit_created INTEGER NOT NULL, visit_updated INTEGER NOT NULL, "
                + "event_sha TEXT NOT NULL, legacy_sha TEXT, treatment_sha TEXT, PRIMARY KEY (visit_id, submission_id))");
        String detailTable = VisitDetailsRepository.VISIT_DETAILS_TABLE;
        String oldKidney = "visit_id = OLD.visit_id AND OLD.visit_key IN" + KIDNEY_KEYS;
        String newKidney = "visit_id = NEW.visit_id AND NEW.visit_key IN" + KIDNEY_KEYS;
        invalidateOn(db, "detail_insert", "INSERT", detailTable, newKidney);
        invalidateOn(db, "detail_delete", "DELETE", detailTable, oldKidney);
        invalidateOn(db, "detail_update", "UPDATE OF visit_id, visit_key, visit_details_id, parent_code, "
                + "details, json_details, created_at, updated_at", detailTable, oldKidney + " OR " + newKidney);

        String visitTable = VisitRepository.VISIT_TABLE;
        invalidateOn(db, "visit_insert", "INSERT", visitTable, "visit_id = NEW.visit_id");
        invalidateOn(db, "visit_delete", "DELETE", visitTable, "visit_id = OLD.visit_id");
        // Process updates only queue state. A canonical write, including an identical one, retires proof.
        invalidateOn(db, "visit_update", "UPDATE OF visit_id, base_entity_id, visit_type, form_submission_id, "
                + "visit_json, visit_date, created_at, updated_at", visitTable,
                "visit_id = OLD.visit_id OR visit_id = NEW.visit_id");
    }

    private static void invalidateOn(SQLiteDatabase db, String name, String operation, String table, String match) {
        db.execSQL("CREATE TRIGGER IF NOT EXISTS " + TABLE + "_" + name + " AFTER " + operation + " ON " + table
                + " BEGIN UPDATE " + TABLE + " SET valid = 0 WHERE " + match + "; END");
    }

    public static boolean hasStateMarker(SQLiteDatabase db) {
        try (Cursor columns = db.rawQuery("PRAGMA table_info(" + STATE + ")", null)) {
            int name = columns.getColumnIndexOrThrow("name");
            while (columns.moveToNext()) {
                if (STATE_MARKER.equals(columns.getString(name))) {
                    return true;
                }
            }
            return false;
        }
    }

    static void capture(SQLiteDatabase db, Visit expected, long actionTime, long lock, LongSupplier clock) {
        String visitId = expected.getVisitId();
        String submission = expected.getFormSubmissionId();
        String event;
        long created;
        long updated;
        try (Cursor row = db.rawQuery("SELECT base_entity_id, visit_type, form_submission_id, visit_json, "
                + "created_at, updated_at, visit_id FROM " + VisitRepository.VISIT_TABLE + " WHERE visit_id = ? "
                + "OR form_submission_id = ?", new String[]{visitId, submission})) {
            if (!row.moveToFirst() || !expected.getBaseEntityId().equals(row.getString(0))
                    || !expected.getVisitType().equals(row.getString(1)) || !submission.equals(row.getString(2))
                    || !visitId.equals(row.getString(6))) {
                throw invalid();
            }
            event = row.getString(3);
            created = integer(row, 4);
            updated = integer(row, 5);
            if (row.moveToNext() || !Objects.equals(expected.getJson(), event)
                    || created <= 0 || updated < created || lock <= 0 || lock > actionTime) {
                throw invalid();
            }
        }
        try {
            JSONObject canonical = new JSONObject(event);
            if (!expected.getBaseEntityId().equals(canonical.opt("baseEntityId"))
                    || !expected.getVisitType().equals(canonical.opt("eventType"))
                    || !submission.equals(canonical.opt("formSubmissionId"))) {
                throw invalid();
            }
        } catch (JSONException e) {
            throw invalid();
        }

        String legacyId = null;
        String treatmentId = null;
        String legacySha = null;
        String treatmentSha = null;
        long latestDetail = created;
        try (Cursor rows = db.rawQuery("SELECT visit_details_id, visit_key, parent_code, details, json_details, "
                + "created_at, updated_at FROM " + VisitDetailsRepository.VISIT_DETAILS_TABLE
                + " WHERE visit_id = ? AND visit_key IN" + KIDNEY_KEYS, new String[]{visitId})) {
            while (rows.moveToNext()) {
                String id = rows.getString(0);
                String key = rows.getString(1);
                long detailCreated = integer(rows, 5);
                long detailUpdated = integer(rows, 6);
                if (StringUtils.isBlank(id) || detailCreated < created || detailUpdated < detailCreated) {
                    throw invalid();
                }
                String digest = detailDigest(id, key, rows.getString(2), rows.getString(3), rows.getString(4),
                        detailCreated, detailUpdated);
                if (KIDNEY.equals(key) && legacyId == null && !id.equals(treatmentId)) {
                    legacyId = id;
                    legacySha = digest;
                } else if (TREATMENT.equals(key) && treatmentId == null && !id.equals(legacyId)) {
                    treatmentId = id;
                    treatmentSha = digest;
                } else {
                    throw invalid();
                }
                latestDetail = Math.max(latestDetail, detailUpdated);
            }
        }
        long captured = clock.getAsLong();
        if (captured < Math.max(actionTime, Math.max(updated, latestDetail))) {
            throw invalid();
        }
        ContentValues values = new ContentValues();
        values.put("visit_id", visitId);
        values.put("submission_id", submission);
        values.put("client_id", expected.getBaseEntityId());
        values.put("encounter", expected.getVisitType());
        values.put("version", VERSION);
        values.put("valid", 1);
        values.put("clinic_lock", lock);
        values.put("captured_at", captured);
        values.put("visit_created", created);
        values.put("visit_updated", updated);
        values.put("event_sha", eventDigest(event));
        values.put("legacy_sha", legacySha);
        values.put("treatment_sha", treatmentSha);
        if (db.insertOrThrow(TABLE, null, values) == -1) {
            throw invalid();
        }
    }

    public static String eventDigest(String json) {
        return digest(json);
    }

    public static String detailDigest(String id, String key, String parent, String value, String json,
                                      long created, long updated) {
        return digest(id, key, parent, value, json, Long.toString(created), Long.toString(updated));
    }

    private static String digest(String... fields) {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            for (String field : fields) {
                byte[] bytes = field == null ? null : field.getBytes(StandardCharsets.UTF_8);
                hash.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes == null ? -1 : bytes.length).array());
                if (bytes != null) {
                    hash.update(bytes);
                }
            }
            byte[] bytes = hash.digest();
            StringBuilder result = new StringBuilder(bytes.length * 2);
            for (byte value : bytes) {
                result.append(Character.forDigit((value & 0xff) >>> 4, 16));
                result.append(Character.forDigit(value & 0x0f, 16));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static long integer(Cursor row, int index) {
        return row.getType(index) == Cursor.FIELD_TYPE_INTEGER ? row.getLong(index) : -1;
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("Could not attest the exact PrEP Submit revision");
    }
}
