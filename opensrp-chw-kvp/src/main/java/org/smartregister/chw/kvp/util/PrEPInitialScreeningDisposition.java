package org.smartregister.chw.kvp.util;

import android.database.Cursor;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

import org.apache.commons.lang3.StringUtils;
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

/** Reads the local first-Screening outcome stored by the Facility Card Save. */
enum PrEPInitialScreeningDisposition {
    ELIGIBLE, INELIGIBLE;

    private static final String ENCOUNTER = Constants.EVENT_TYPE.PrEP_FOLLOWUP_VISIT;
    private static final String VISIT_TYPE = "visit_type";
    private static final String WEIGHT = "client_weight";
    private static final String TESTING = "prep_hiv_testing";
    private static final String RESULT = "prep_hiv_result";
    private static final String SYMPTOMS = "acute_hiv";
    private static final String MARKER = "prep_initial_screening_disposition";
    private static final List<String> SCREENING_FIELDS = Arrays.asList(VISIT_TYPE, WEIGHT, TESTING, RESULT, SYMPTOMS);
    private static final Pattern DECIMAL = Pattern.compile("[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+");
    private static final BigDecimal MIN_WEIGHT = new BigDecimal("20");
    private static final BigDecimal MAX_WEIGHT = new BigDecimal("250");
    private static final BigDecimal ELIGIBLE_ABOVE = new BigDecimal("35.0");
    private static final Gson GSON = new Gson();

    // VisitDetails have no client or submission column. Read them in one statement with
    // the exact visit version that owns them. Local card saves replace both together.
    private static final String SELECT_SCREENING = "SELECT d.visit_key, d.details, d.json_details,"
            + " d.visit_details_id, d.preprocessed_type, d.preprocessed_details"
            + " FROM " + VisitRepository.VISIT_TABLE + " v"
            + " JOIN prep_visit_state s ON s.visit_id = v.visit_id"
            + " JOIN " + VisitDetailsRepository.VISIT_DETAILS_TABLE + " d ON d.visit_id = v.visit_id"
            + " WHERE v.base_entity_id = ? AND v.visit_id = ? AND v.form_submission_id = ? AND v.visit_type = ?"
            + " AND v.visit_json = ?"
            + " AND ((v.processed = 0 AND v.pre_processed = ?) OR (v.processed = 1 AND v.pre_processed = ''))"
            + " AND (s.submitted = 1 OR (s.submitted = 0 AND v.processed = 0))"
            + " AND d.visit_key IN ('" + VISIT_TYPE + "', '" + WEIGHT + "', '" + TESTING + "', '" + RESULT
            + "', '" + SYMPTOMS + "')"
            + " AND NOT EXISTS (SELECT 1 FROM " + VisitRepository.VISIT_TABLE + " other"
            + " WHERE other.rowid <> v.rowid AND (other.visit_id = v.visit_id"
            + " OR other.form_submission_id = v.form_submission_id))";

    static PrEPInitialScreeningDisposition read(VisitRepository repository, Visit visit, JSONObject event) {
        if (!ENCOUNTER.equals(visit.getVisitType()) || !ENCOUNTER.equals(event.opt("eventType"))
                || StringUtils.isAnyBlank(visit.getBaseEntityId(), visit.getVisitId(), visit.getFormSubmissionId())
                || !visit.getBaseEntityId().equals(event.opt("baseEntityId"))
                || !visit.getFormSubmissionId().equals(event.opt("formSubmissionId"))) {
            return null;
        }

        boolean processed = Boolean.TRUE.equals(visit.getProcessed());
        String staged = StringUtils.defaultString(visit.getPreProcessedJson());
        try {
            if (!processed && (staged.isEmpty() || !matchesStagedEvent(visit.getJson(), staged))) {
                return null;
            }
            Map<String, String> answers = screeningAnswers(event.getJSONArray("obs"));
            if (answers == null || !"new_client".equals(answers.get(VISIT_TYPE))) {
                return null;
            }
            try (Cursor cursor = repository.getReadableDatabase().rawQuery(SELECT_SCREENING,
                    new String[]{visit.getBaseEntityId(), visit.getVisitId(), visit.getFormSubmissionId(), ENCOUNTER,
                            visit.getJson(), staged})) {
                return verifiedDisposition(cursor, answers);
            }
        } catch (Exception e) {
            // A legacy database or incomplete local evidence keeps the existing completion rule.
            return null;
        }
    }

    private static boolean matchesStagedEvent(String visitJson, String stagedJson) {
        // The two writers serialize dates differently. The queue payload must carry the
        // same identity, observations and routing details as the selected visit event.
        JsonObject saved = GSON.fromJson(visitJson, JsonObject.class);
        JsonObject staged = GSON.fromJson(stagedJson, JsonObject.class);
        return Objects.equals(saved.get("baseEntityId"), staged.get("baseEntityId"))
                && Objects.equals(saved.get("eventType"), staged.get("eventType"))
                && Objects.equals(saved.get("formSubmissionId"), staged.get("formSubmissionId"))
                && Objects.equals(saved.get("obs"), staged.get("obs"))
                && Objects.equals(saved.get("details"), staged.get("details"));
    }

    private static PrEPInitialScreeningDisposition verifiedDisposition(Cursor cursor, Map<String, String> answers)
            throws JSONException {
        PrEPInitialScreeningDisposition disposition = null;
        Map<String, String> remaining = new HashMap<>(answers);
        while (cursor.moveToNext()) {
            String field = cursor.getString(0);
            String answer = remaining.remove(field);
            if (answer == null || !answer.equals(cursor.getString(1)) || StringUtils.isBlank(cursor.getString(3))
                    || !answer.equals(codedAnswer(new JSONObject(cursor.getString(2)), field))) {
                return null;
            }
            if (WEIGHT.equals(field) && MARKER.equals(cursor.getString(4))) {
                disposition = readMarker(cursor.getString(5));
            }
        }
        return remaining.isEmpty() && disposition != null && consistent(disposition, answers) ? disposition : null;
    }

    private static PrEPInitialScreeningDisposition readMarker(String json) {
        // Facility writes a compact, single-key object. Match it before a lenient parser
        // can normalize malformed syntax or discard a duplicate outcome.
        if ("{\"outcome\":\"ELIGIBLE\"}".equals(json)) {
            return ELIGIBLE;
        }
        if ("{\"outcome\":\"INELIGIBLE\"}".equals(json)) {
            return INELIGIBLE;
        }
        return null;
    }

    private static Map<String, String> screeningAnswers(JSONArray observations) throws JSONException {
        Map<String, String> answers = new HashMap<>();
        for (int i = 0; i < observations.length(); i++) {
            JSONObject observation = observations.getJSONObject(i);
            String field = observation.optString("formSubmissionField");
            if (SCREENING_FIELDS.contains(field) || SCREENING_FIELDS.contains(observation.optString("fieldCode"))) {
                String answer = codedAnswer(observation, field);
                if (!SCREENING_FIELDS.contains(field) || answer == null || answers.put(field, answer) != null) {
                    return null;
                }
            }
        }
        return answers;
    }

    private static String codedAnswer(JSONObject observation, String field) throws JSONException {
        JSONArray values = observation.optJSONArray("values");
        return field.equals(observation.opt("formSubmissionField")) && field.equals(observation.opt("fieldCode"))
                && values != null && values.length() == 1 && values.opt(0) instanceof String
                ? values.getString(0) : null;
    }

    private static boolean consistent(PrEPInitialScreeningDisposition disposition, Map<String, String> answers) {
        String weight = answers.get(WEIGHT);
        String symptoms = answers.get(SYMPTOMS);
        if (weight == null || !DECIMAL.matcher(weight).matches() || !("yes".equals(symptoms) || "no".equals(symptoms))) {
            return false;
        }
        BigDecimal kilograms = new BigDecimal(weight);
        if (kilograms.compareTo(MIN_WEIGHT) < 0 || kilograms.compareTo(MAX_WEIGHT) > 0) {
            return false;
        }
        String result = answers.get(RESULT);
        String testing = answers.get(TESTING);
        boolean tested = "tested_received_results".equals(testing);
        if (tested ? !("negative".equals(result) || "positive".equals(result) || "indeterminate".equals(result))
                : result != null || !("not_tested".equals(testing) || "refused_testing".equals(testing)
                        || "refused_results".equals(testing))) {
            return false;
        }
        // Age at Card Save can make an otherwise clear Screening ineligible. The local
        // disposition retains that decision without recomputing age at processing time.
        return disposition == INELIGIBLE
                || (tested && "negative".equals(result) && kilograms.compareTo(ELIGIBLE_ABOVE) > 0
                        && "no".equals(symptoms));
    }
}
