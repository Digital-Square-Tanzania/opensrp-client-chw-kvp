package org.smartregister.chw.kvp.util;

import static org.smartregister.chw.kvp.util.Constants.EVENT_TYPE.PrEP_FOLLOWUP_VISIT;

import android.database.Cursor;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

import org.apache.commons.lang3.StringUtils;
import org.joda.time.DateTime;
import org.joda.time.DateTimeZone;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.smartregister.chw.kvp.domain.Visit;
import org.smartregister.chw.kvp.repository.VisitDetailsRepository;
import org.smartregister.chw.kvp.repository.VisitRepository;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** Reads the dedicated diabetes assessment from an exact ordinary PrEP visit. */
public final class PrEPDiabetesScreening {
    public static final String STATUS = "diabetes_screening";
    public static final String GLUCOSE = "diabetes_glucose";
    public static final String SCREENED_GLUCOSE = "diabetes_glucose_screened";
    public static final String KNOWN_GLUCOSE = "diabetes_glucose_known";
    public static final String TREATMENT = "diabetes_treatment";
    public static final String HIDDEN_TREATMENT_EVIDENCE = "kituoniPrepDiabetesTreatmentHiddenV1";

    private static final String LEGACY = "diabetes";
    private static final String SUPERSEDED = "kituoniPrepSupersededSubmissions";
    private static final Gson GSON = new Gson();
    private static final List<String> FIELDS = Arrays.asList(STATUS, SCREENED_GLUCOSE, KNOWN_GLUCOSE, TREATMENT);
    private static final List<String> LEGACY_CHOICES = Arrays.asList("treated", "not_treated", "not_diabetic");
    private static final List<String> TREATMENTS = Arrays.asList(
            "started", "continuing", "discontinued", "referred", "not_started");
    private static final Pattern DECIMAL = Pattern.compile("(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)");
    private static final BigDecimal THRESHOLD = new BigDecimal("11.0");
    private static final String SELECT_DETAILS = "SELECT d.visit_key, d.details, d.json_details, d.visit_details_id,"
            + " (typeof(d.created_at) = 'integer' AND typeof(d.updated_at) = 'integer'"
            + " AND d.created_at >= v.created_at AND d.updated_at >= d.created_at"
            + " AND (? = '' OR d.updated_at < CAST(? AS INTEGER))) AS valid_detail"
            + " FROM " + VisitRepository.VISIT_TABLE + " v"
            + " JOIN prep_visit_state s ON s.visit_id = v.visit_id"
            + " JOIN " + VisitDetailsRepository.VISIT_DETAILS_TABLE + " d ON d.visit_id = v.visit_id"
            + " WHERE v.base_entity_id = ? AND v.visit_id = ? AND v.form_submission_id = ? AND v.visit_type = ?"
            + " AND v.visit_json = ? AND v.pre_processed = ? AND v.processed = CAST(? AS INTEGER)"
            + " AND s.submitted = CAST(? AS INTEGER)"
            + " AND typeof(s.saved_at) = 'integer' AND typeof(v.created_at) = 'integer'"
            + " AND typeof(v.updated_at) = 'integer' AND v.created_at > 0"
            + " AND v.created_at <= v.updated_at AND s.saved_at > 0 AND s.saved_at <= v.updated_at"
            + " AND (s.saved_at >= v.created_at OR (CAST(v.visit_date AS TEXT) = ?"
            + " AND s.saved_at <= CAST(v.visit_date AS INTEGER) AND CAST(v.visit_date AS INTEGER) <= v.created_at"
            + " AND s.saved_at / 1000 = v.created_at / 1000))"
            + " AND (? = '' OR v.updated_at < CAST(? AS INTEGER))"
            + " AND d.visit_key COLLATE NOCASE IN ('" + String.join("','", FIELDS) + "', '" + LEGACY + "', '" + GLUCOSE + "')"
            + " AND NOT EXISTS (SELECT 1 FROM " + VisitRepository.VISIT_TABLE + " other"
            + " WHERE other.rowid <> v.rowid AND (other.visit_id = v.visit_id"
            + " OR other.form_submission_id = v.form_submission_id))";

    private PrEPDiabetesScreening() {
    }

    public static final class Assessment {
        public final String status;
        public final String glucose;
        public final String treatment;
        /** True is positive, false is confirmed absence, null is Not Screened. */
        public final Boolean diabetesContext;

        private Assessment(String status, String glucose, String treatment, Boolean diabetesContext) {
            this.status = status;
            this.glucose = glucose;
            this.treatment = treatment;
            this.diabetesContext = diabetesContext;
        }
    }

    public static Boolean screenedContext(String glucose) {
        return glucose != null && DECIMAL.matcher(glucose).matches()
                ? new BigDecimal(glucose).compareTo(THRESHOLD) > 0 : null;
    }

    /** Binds the separate visibility evidence to the recorded branch and its exact active reading. */
    public static String hiddenTreatmentEvidence(String status, String screened, String known) {
        if ("screened".equals(status) && known == null && Boolean.TRUE.equals(screenedContext(screened))) {
            return status + "|" + screened;
        }
        if ("already_has_diabetes".equals(status) && screened == null
                && (known == null || screenedContext(known) != null)) {
            return status + "|" + StringUtils.defaultString(known);
        }
        return null;
    }

    public static boolean hasDedicatedEvidence(Visit visit) {
        return visit != null && (hasDedicatedEvidence(visit.getJson()) || hasDedicatedEvidence(visit.getPreProcessedJson()));
    }

    private static boolean hasDedicatedEvidence(String json) {
        try {
            JSONArray obs = new JSONObject(json).optJSONArray("obs");
            for (int i = 0; obs != null && i < obs.length(); i++) {
                JSONObject item = obs.optJSONObject(i);
                if (item != null && (isDedicatedKey(item.optString("formSubmissionField"))
                        || isDedicatedKey(item.optString("fieldCode")))) {
                    return true;
                }
            }
        } catch (JSONException | RuntimeException e) {
            // Invalid JSON cannot identify an assessment.
        }
        return false;
    }

    public static boolean isDedicatedKey(String key) {
        return GLUCOSE.equalsIgnoreCase(key) || FIELDS.stream().anyMatch(field -> field.equalsIgnoreCase(key));
    }

    public static Assessment readDraft(VisitRepository repository, Visit visit) {
        return read(repository, visit, false, "");
    }

    public static Assessment readSubmitted(VisitRepository repository, Visit visit) {
        return read(repository, visit, true, "");
    }

    public static Assessment readPrior(VisitRepository repository, Visit visit, long cutoff) {
        return cutoff > 0 ? read(repository, visit, true, Long.toString(cutoff)) : null;
    }

    private static Assessment read(VisitRepository repository, Visit visit, boolean submitted, String cutoff) {
        if (repository == null || visit == null || !PrEP_FOLLOWUP_VISIT.equals(visit.getVisitType())
                || StringUtils.isAnyBlank(visit.getBaseEntityId(), visit.getVisitId(), visit.getFormSubmissionId())
                || visit.getProcessed() == null) {
            return null;
        }
        try {
            JsonObject saved = GSON.fromJson(visit.getJson(), JsonObject.class);
            JSONObject event = new JSONObject(visit.getJson());
            if (!visit.getBaseEntityId().equals(event.opt("baseEntityId"))
                    || !visit.getFormSubmissionId().equals(event.opt("formSubmissionId"))
                    || !PrEP_FOLLOWUP_VISIT.equals(event.opt("eventType"))) {
                return null;
            }
            JSONObject routing = event.optJSONObject("details");
            if (routing == null || !"condoms".equals(routing.opt("prep_other_services_rule"))
                    || (routing.has(SUPERSEDED) && (!submitted || !cutoff.isEmpty()))) {
                return null;
            }
            String pending = visit.getPreProcessedJson();
            boolean processed = visit.getProcessed();
            if (processed ? !submitted || !"".equals(pending) : !sameSnapshot(saved, pending)) {
                return null;
            }
            Map<String, JsonObject> observations = new HashMap<>();
            Map<String, String> answers = new HashMap<>();
            JSONArray items = event.getJSONArray("obs");
            for (int i = 0; i < items.length(); i++) {
                JSONObject obs = items.getJSONObject(i);
                String field = obs.optString("formSubmissionField");
                String concept = obs.optString("fieldCode");
                if (isDedicatedKey(field) || isDedicatedKey(concept)
                        || LEGACY.equalsIgnoreCase(field) || LEGACY.equalsIgnoreCase(concept)) {
                    String expected = SCREENED_GLUCOSE.equals(field) || KNOWN_GLUCOSE.equals(field) ? GLUCOSE : field;
                    JSONArray values = obs.optJSONArray("values");
                    if ((!FIELDS.contains(field) && !LEGACY.equals(field)) || !expected.equals(concept)
                            || !"concept".equals(obs.opt("fieldType"))
                            || values == null || values.length() != 1 || !(values.opt(0) instanceof String)
                            || answers.put(field, values.getString(0)) != null) {
                        return null;
                    }
                    observations.put(field, saved.getAsJsonArray("obs").get(i).getAsJsonObject());
                }
            }
            Assessment assessment = assess(answers, routing.opt(HIDDEN_TREATMENT_EVIDENCE));
            if (assessment == null) {
                return null;
            }
            String[] args = {cutoff, cutoff, visit.getBaseEntityId(), visit.getVisitId(), visit.getFormSubmissionId(),
                    PrEP_FOLLOWUP_VISIT, visit.getJson(), pending, processed ? "1" : "0", submitted ? "1" : "0",
                    originalServiceInstant(visit, event, pending, processed), cutoff, cutoff};
            try (Cursor rows = repository.getReadableDatabase().rawQuery(SELECT_DETAILS, args)) {
                while (rows.moveToNext()) {
                    String field = rows.getString(0);
                    JsonObject observation = observations.remove(field);
                    if (rows.getInt(4) != 1 || observation == null || !answers.get(field).equals(rows.getString(1))
                            || StringUtils.isBlank(rows.getString(3))
                            || !observation.equals(GSON.fromJson(rows.getString(2), JsonObject.class))) {
                        return null;
                    }
                }
            }
            return observations.isEmpty() ? assessment : null;
        } catch (JSONException | RuntimeException e) {
            return null;
        }
    }

    private static String originalServiceInstant(Visit visit, JSONObject event, String pending, boolean processed)
            throws JSONException {
        if (visit.getDate() == null) {
            return "";
        }
        // Older first writes sampled the lock before creating the event and then the visit row.
        // Accept this ordering only within the original UTC second and when the exact event
        // snapshots corroborate the stored service instant between the two timestamps.
        long service = visit.getDate().getTime();
        String wireInstant = new DateTime(service, DateTimeZone.UTC).toString("yyyy-MM-dd'T'HH:mm:ss.SSSZZ");
        return wireInstant.equals(event.opt("eventDate"))
                && (processed || wireInstant.equals(new JSONObject(pending).opt("eventDate")))
                ? Long.toString(service) : "";
    }

    private static boolean sameSnapshot(JsonObject saved, String pending) {
        JsonObject staged = GSON.fromJson(pending, JsonObject.class);
        if (staged == null) {
            return false;
        }
        for (String key : new String[]{"baseEntityId", "eventType", "formSubmissionId", "obs", "details"}) {
            if (!Objects.equals(saved.get(key), staged.get(key))) {
                return false;
            }
        }
        return true;
    }

    private static Assessment assess(Map<String, String> answers, Object hiddenTreatment) {
        String status = answers.get(STATUS);
        String screened = answers.get(SCREENED_GLUCOSE);
        String known = answers.get(KNOWN_GLUCOSE);
        String treatment = answers.get(TREATMENT);
        String legacy = answers.get(LEGACY);
        boolean treatmentAccountedFor = TREATMENTS.contains(treatment);
        if (hiddenTreatment != null) {
            String expected = hiddenTreatmentEvidence(status, screened, known);
            if (treatment != null || expected == null || !expected.equals(hiddenTreatment)) {
                return null;
            }
            treatmentAccountedFor = true;
        }
        if ("not_screened".equals(status)) {
            // A resumed legacy draft can explicitly record Not Screened. Retain and verify the
            // original coded observation, without interpreting it as today's diabetes assessment.
            boolean retained = legacy == null || LEGACY_CHOICES.contains(legacy);
            return retained && screened == null && known == null && treatment == null
                    ? new Assessment(status, null, null, null) : null;
        }
        if (legacy != null) {
            return null; // Competing assessed answers lack a programme mapping.
        }
        if ("screened".equals(status) && known == null) {
            Boolean positive = screenedContext(screened);
            if (positive != null && (positive ? treatmentAccountedFor : treatment == null)) {
                return new Assessment(status, screened, treatment, positive);
            }
        }
        if ("already_has_diabetes".equals(status) && screened == null && treatmentAccountedFor
                && (known == null || screenedContext(known) != null)) {
            return new Assessment(status, known, treatment, true);
        }
        return null;
    }
}
