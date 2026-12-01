package org.smartregister.chw.kvp.util;

import static org.smartregister.chw.kvp.util.Constants.EVENT_TYPE.KVP_BIO_MEDICAL_SERVICE_VISIT;
import static org.smartregister.chw.kvp.util.Constants.EVENT_TYPE.PrEP_FOLLOWUP_VISIT;
import static org.smartregister.chw.kvp.util.Constants.TABLES.KVP_HEPATITIS_TEST_RESULTS;

import android.database.Cursor;

import net.zetetic.database.sqlcipher.SQLiteDatabase;

import org.apache.commons.lang3.StringUtils;
import org.joda.time.DateTime;
import org.joda.time.DateTimeZone;
import org.joda.time.LocalDate;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.smartregister.chw.kvp.repository.VisitRepository;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;

/** Verifies the registration, visit and live projection of a specimen owned by MARP. */
public final class PrEPMarpHepatitis {
    public static final String RESULT_EVENT = "KVP Hepatitis Results";
    private static final String REGISTRATION = "Hepatitis Test Results Registration";
    private static final String PARENT_VISIT = "marp_parent_visit_id";
    private static final String PARENT_SUBMISSION = "marp_parent_submission_id";
    private static final String KEY_PREFIX = "prep_marp_hepatitis_";

    private PrEPMarpHepatitis() {
    }

    public static String key(String type) {
        return KEY_PREFIX + type;
    }

    public static Source sameDay(SQLiteDatabase db, String clientId, String type, Date date, TimeZone zone) {
        DateTimeZone timeZone = DateTimeZone.forTimeZone(zone);
        LocalDate day = new LocalDate(date.getTime(), timeZone);
        Source match = null;
        int candidates = 0;
        try (Cursor visits = db.rawQuery("SELECT visit_id, visit_json, processed FROM " + VisitRepository.VISIT_TABLE
                        + " WHERE base_entity_id = ? AND visit_type = ?"
                        + " AND CAST(visit_date AS INTEGER) >= ? AND CAST(visit_date AS INTEGER) < ?",
                new String[]{clientId, KVP_BIO_MEDICAL_SERVICE_VISIT,
                        Long.toString(day.toDateTimeAtStartOfDay(timeZone).getMillis()),
                        Long.toString(day.plusDays(1).toDateTimeAtStartOfDay(timeZone).getMillis())})) {
            while (visits.moveToNext()) {
                if ("yes".equals(observation(json(visits.getString(1)), type + "_testing"))) {
                    if (++candidates > 1) {
                        return null;
                    }
                    if (visits.getInt(2) == 1) {
                        match = findSource(db, clientId, type, PrEPHepatitisSpecimens.rowId(visits.getString(0), type));
                    }
                }
            }
        }
        return match;
    }

    static String savedLink(String visitJson, String type) {
        JSONObject details = json(visitJson).optJSONObject("details");
        return details == null ? "" : details.optString(key(type));
    }

    static Source resolve(SQLiteDatabase db, String clientId, String type, String link) {
        String rowId = linkedRowId(link);
        if (rowId.isEmpty()) {
            return null;
        }
        Source source = findSource(db, clientId, type, rowId);
        return source != null && source.link().equals(link) ? source : null;
    }

    private static String linkedRowId(String link) {
        int separator = link.lastIndexOf(':');
        return separator > 0 ? link.substring(0, separator) : "";
    }

    public static boolean hasSavedLink(SQLiteDatabase db, String clientId, String rowId) {
        if (StringUtils.isAnyBlank(clientId, rowId)) {
            return false;
        }
        try (Cursor visits = savedLinks(db, clientId)) {
            while (visits.moveToNext()) {
                if (rowId.equals(linkedRowId(savedLink(visits.getString(0), PrEPHepatitisSpecimens.HBV)))
                        || rowId.equals(linkedRowId(savedLink(visits.getString(0), PrEPHepatitisSpecimens.HCV)))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The local visit exists only after Card Save commits. Multiple links may refer to the same row. */
    public static Map<String, Source> linkedSources(SQLiteDatabase db, String clientId) {
        if (StringUtils.isBlank(clientId)) {
            return Collections.emptyMap();
        }
        Map<String, Source> sources = new LinkedHashMap<>();
        try (Cursor visits = savedLinks(db, clientId)) {
            while (visits.moveToNext()) {
                for (String type : new String[]{PrEPHepatitisSpecimens.HBV, PrEPHepatitisSpecimens.HCV}) {
                    Source source = resolve(db, clientId, type, savedLink(visits.getString(0), type));
                    if (source != null) {
                        sources.put(source.rowId, source);
                    }
                }
            }
        }
        return sources;
    }

    private static Cursor savedLinks(SQLiteDatabase db, String clientId) {
        return db.rawQuery("SELECT visit_json FROM " + VisitRepository.VISIT_TABLE
                        + " WHERE base_entity_id = ? AND visit_type = ? AND instr(visit_json, ?) > 0",
                new String[]{clientId, PrEP_FOLLOWUP_VISIT, KEY_PREFIX});
    }

    private static Source findSource(SQLiteDatabase db, String clientId, String type, String rowId) {
        if (!rowId.endsWith("-" + type)) {
            return null;
        }
        String visitId = rowId.substring(0, rowId.length() - type.length() - 1);
        String parentSubmission;
        try (Cursor visit = db.rawQuery("SELECT form_submission_id, visit_json, processed FROM "
                + VisitRepository.VISIT_TABLE + " WHERE visit_id = ? AND base_entity_id = ? AND visit_type = ? LIMIT 2",
                new String[]{visitId, clientId, KVP_BIO_MEDICAL_SERVICE_VISIT})) {
            if (visit.getCount() != 1 || !visit.moveToFirst() || visit.getInt(2) != 1
                    || !"yes".equals(observation(json(visit.getString(1)), type + "_testing"))) {
                return null;
            }
            parentSubmission = visit.getString(0);
        }
        if (StringUtils.isBlank(parentSubmission) || activeEvent(db, clientId, parentSubmission,
                KVP_BIO_MEDICAL_SERVICE_VISIT) == null) {
            return null;
        }
        // Match the exact follow-up ID assigned by MarpVisitProcessing.
        String eventKey = "marp:" + type + ":" + visitId + ":" + parentSubmission;
        String registrationId = UUID.nameUUIDFromBytes(eventKey.getBytes(StandardCharsets.UTF_8)).toString();
        JSONObject registration = activeEvent(db, clientId, registrationId, REGISTRATION);
        JSONObject provenance = registration == null ? null : registration.optJSONObject("details");
        if (provenance == null || !visitId.equals(provenance.optString(PARENT_VISIT))
                || !parentSubmission.equals(provenance.optString(PARENT_SUBMISSION))
                || !matchesSpecimen(registration, rowId, type)) {
            return null;
        }
        String specimenDate = observation(registration, DBConstants.KEY.TEST_DATE);
        if (StringUtils.isBlank(specimenDate)) {
            return null;
        }
        try {
            DateTime.parse(specimenDate);
        } catch (IllegalArgumentException e) {
            return null;
        }
        try (Cursor row = db.rawQuery("SELECT form_submission_id, test_date, test_results FROM "
                        + KVP_HEPATITIS_TEST_RESULTS
                        + " WHERE base_entity_id = ? AND entity_id = ? AND test_type = ? AND is_closed = 0 LIMIT 2",
                new String[]{rowId, clientId, type})) {
            if (row.getCount() != 1 || !row.moveToFirst()) {
                return null;
            }
            String revision = row.getString(0);
            String date = row.getString(1);
            String result = row.getString(2);
            JSONObject projected = registrationId.equals(revision) ? registration
                    : activeEvent(db, clientId, revision, RESULT_EVENT);
            if (!matchesSpecimen(projected, rowId, type) || !specimenDate.equals(date)
                    || !specimenDate.equals(observation(projected, DBConstants.KEY.TEST_DATE))
                    || !StringUtils.defaultString(result).equals(
                            observation(projected, DBConstants.KEY.HEP_TEST_RESULTS))
                    || (StringUtils.isNotBlank(result) && !"positive".equals(result) && !"negative".equals(result))) {
                return null;
            }
            return new Source(rowId, type, registrationId, revision, date, result);
        }
    }

    private static boolean matchesSpecimen(JSONObject event, String rowId, String type) {
        return event != null && rowId.equals(observation(event, DBConstants.KEY.VISIT_ID))
                && type.equals(observation(event, DBConstants.KEY.HEPATITIS_TEST_TYPE));
    }

    private static JSONObject activeEvent(SQLiteDatabase db, String clientId, String submissionId, String type) {
        if (StringUtils.isBlank(submissionId)) {
            return null;
        }
        JSONObject event;
        try (Cursor events = db.rawQuery("SELECT json, baseEntityId, eventType FROM event"
                + " WHERE formSubmissionId = ? LIMIT 2", new String[]{submissionId})) {
            if (events.getCount() != 1 || !events.moveToFirst() || !clientId.equals(events.getString(1))
                    || !type.equals(events.getString(2))) {
                return null;
            }
            event = json(events.getString(0));
            if (!submissionId.equals(event.optString("formSubmissionId"))
                    || !clientId.equals(event.optString("baseEntityId")) || !type.equals(event.optString("eventType"))) {
                return null;
            }
        }
        try (Cursor deletions = db.rawQuery("SELECT json FROM event WHERE baseEntityId = ? AND eventType = ?"
                + " AND instr(json, ?) > 0", new String[]{clientId, Constants.EVENT_TYPE.DELETE_EVENT, submissionId})) {
            while (deletions.moveToNext()) {
                JSONObject details = json(deletions.getString(0)).optJSONObject("details");
                if (details != null && submissionId.equals(
                        details.optString(Constants.JSON_FORM_EXTRA.DELETE_FORM_SUBMISSION_ID))) {
                    return null;
                }
            }
        }
        return event;
    }

    private static JSONObject json(String value) {
        try {
            return value == null ? new JSONObject() : new JSONObject(value);
        } catch (JSONException invalid) {
            return new JSONObject();
        }
    }

    private static String observation(JSONObject event, String key) {
        JSONArray observations = event.optJSONArray("obs");
        String value = "";
        boolean found = false;
        for (int i = 0; observations != null && i < observations.length(); i++) {
            JSONObject observation = observations.optJSONObject(i);
            if (observation != null && key.equals(observation.optString("fieldCode"))) {
                JSONArray values = observation.optJSONArray("values");
                if (found || values == null || values.length() != 1) {
                    return null;
                }
                found = true;
                value = values.optString(0, "");
            }
        }
        return value;
    }

    public static final class Source {
        public final String rowId;
        public final String type;
        public final String registrationId;
        public final String revision;
        public final String date;
        public final String result;

        private Source(String rowId, String type, String registrationId, String revision, String date, String result) {
            this.rowId = rowId;
            this.type = type;
            this.registrationId = registrationId;
            this.revision = revision;
            this.date = date;
            this.result = result;
        }

        public String link() {
            return rowId + ":" + registrationId;
        }
    }
}
