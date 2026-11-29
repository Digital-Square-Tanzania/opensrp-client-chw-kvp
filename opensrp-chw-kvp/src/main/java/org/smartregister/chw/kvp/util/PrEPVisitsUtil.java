package org.smartregister.chw.kvp.util;

import static org.smartregister.chw.kvp.util.PrEPHepatitisSpecimens.HBV;
import static org.smartregister.chw.kvp.util.PrEPHepatitisSpecimens.HCV;
import static org.smartregister.util.JsonFormUtils.getFieldValue;

import android.database.Cursor;

import com.google.gson.Gson;

import net.zetetic.database.sqlcipher.SQLiteDatabase;

import org.apache.commons.lang3.StringUtils;
import org.joda.time.DateTime;
import org.joda.time.DateTimeZone;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.smartregister.chw.kvp.KvpLibrary;
import org.smartregister.chw.kvp.domain.Visit;
import org.smartregister.chw.kvp.repository.VisitRepository;
import org.smartregister.clientandeventmodel.Event;
import org.smartregister.clientandeventmodel.Obs;
import org.smartregister.domain.db.EventClient;
import org.smartregister.repository.BaseRepository;
import org.smartregister.sync.ClientProcessorForJava;
import org.smartregister.util.JsonFormUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import timber.log.Timber;

public class PrEPVisitsUtil extends VisitUtils {

    public static String Complete = "complete";
    public static String Pending = "pending";
    public static String Ongoing = "ongoing";

    private static final Gson GSON = new Gson();
    public static final String TEST_RESULTS_EVENT = "Hepatitis and CrCL Test Results Registration";
    private static final String CRCL = "crcl";
    private static final String CLOSURE = "closure";
    private static final String OTHER_SERVICES_RULE = "prep_other_services_rule";
    private static final String CONDOM_RULE = "condoms";
    private static final int PROCESS_BATCH_SIZE = 100;

    private static volatile ProcessingReceipt processingReceipt;

    /** A Facility may opt in to tracking local PrEP projection separately from transport. */
    public interface ProcessingReceipt {
        void record(SQLiteDatabase database, Visit visit, List<Event> orderedEvents);

        List<String> unfinished(SQLiteDatabase database);

        default boolean hasCreatinineTransition(Visit visit) {
            return false;
        }

        /** Facility can bind a creatinine companion to an existing exact specimen before enqueue. */
        default Event prepareCreatinineCompanion(SQLiteDatabase db, Visit visit, Event companion) {
            return companion;
        }
    }

    public static void setProcessingReceipt(ProcessingReceipt receipt) {
        processingReceipt = receipt;
    }

    public static void processVisits() throws Exception {
        VisitRepository repository = KvpLibrary.getInstance().visitRepository();
        processVisits(repository, PrEPVisitsUtil::addEvent, ids -> processQueuedEvents(repository, ids));
    }

    static void processVisits(VisitRepository repository, EventWriter writer, PendingProcessor processor)
            throws Exception {
        String groupId = UUID.randomUUID().toString();
        for (Visit visit : repository.getAllUnSynced()) {
            if (Constants.EVENT_TYPE.PrEP_FOLLOWUP_VISIT.equalsIgnoreCase(visit.getVisitType())
                    && TimeUtils.getElapsedDays(visit.getUpdatedAt()) > 1
                    && getPrEPVisitStatus(visit, repository).equals(Complete)) {
                try {
                    enqueue(repository, visit, groupId, writer);
                } catch (UnavailableMarpSpecimenException e) {
                    Timber.w(e);
                }
            }
        }
        // A previous call may have committed its visit and event rows before projection failed.
        processIfPending(pendingPrEPSubmissionIds(repository), processor);
    }

    private static boolean enqueue(VisitRepository repository, Visit visit, String groupId, EventWriter writer)
            throws Exception {
        SQLiteDatabase database = repository.getWritableDatabase();
        ProcessingReceipt receipt = processingReceipt;
        return repository.processPrEPVisit(visit, current -> {
            if (PrEPDiabetesScreening.hasDedicatedEvidence(current)
                    && PrEPDiabetesScreening.readSubmitted(repository, current) == null) {
                throw new IllegalStateException("The submitted PrEP Screening could not be verified");
            }
            List<Event> orderedEvents = new ArrayList<>();
            EventWriter queue = event -> {
                enqueueOnce(database, event, writer);
                orderedEvents.add(event);
            };
            boolean linkedHbv = hasVerifiedMarpSpecimen(database, current, HBV);
            boolean linkedHcv = hasVerifiedMarpSpecimen(database, current, HCV);
            Event primary = primaryEvent(current, current.getPreProcessedJson());
            // The selected visit row supplies the instant for its submitted snapshot.
            primary.setEventDate(current.getDate());
            primary.addDetails(Constants.KVP_VISIT_GROUP, groupId);
            queue.write(primary);

            String primaryId = primary.getFormSubmissionId();
            if (!linkedHbv) {
                enqueueTestResult(database, current, primaryId, HBV, "tested_hbv", "hbv_results", queue);
            }
            if (!linkedHcv) {
                enqueueTestResult(database, current, primaryId, HCV, "tested_hcv", "hcv_results", queue);
            }
            enqueueTestResult(database, current, primaryId, CRCL, "tested_crcl", "crcl_results", queue, receipt);
            if (shouldCreateCloseVisitEvent(current)) {
                Event closure = GSON.fromJson(current.getJson(), Event.class);
                closure.setFormSubmissionId(derivedSubmissionId(primaryId, CLOSURE));
                closure.setEventId(null);
                closure.setEventType(Constants.EVENT_TYPE.PrEP_CLIENT_NOT_ELIGIBLE);
                queue.write(closure);
            }
            if (receipt != null && StringUtils.isNotBlank(current.getFormSubmissionId())) {
                if (!current.getFormSubmissionId().equals(primaryId)) {
                    throw new IllegalStateException("The PrEP primary does not match the selected submission");
                }
                receipt.record(database, current, Collections.unmodifiableList(orderedEvents));
            }
        });
    }

    private static Event primaryEvent(Visit visit, String json) {
        Event event = GSON.fromJson(json, Event.class);
        if (event == null || !visit.getBaseEntityId().equals(event.getBaseEntityId())
                || !visit.getVisitType().equals(event.getEventType())) {
            throw new IllegalStateException("The PrEP event does not match the selected visit");
        }
        if (StringUtils.isBlank(event.getFormSubmissionId())) {
            String id = StringUtils.defaultIfBlank(visit.getFormSubmissionId(),
                    derivedSubmissionId(visit.getVisitId(), "primary"));
            event.setFormSubmissionId(id);
        }
        return event;
    }

    private static String derivedSubmissionId(String parentId, String role) {
        return UUID.nameUUIDFromBytes(("prep:" + role + ":" + parentId).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static void enqueueTestResult(SQLiteDatabase database, Visit visit, String primaryId, String type,
                                          String testedField, String resultField, EventWriter writer) throws Exception {
        enqueueTestResult(database, visit, primaryId, type, testedField, resultField, writer, null);
    }

    private static void enqueueTestResult(SQLiteDatabase database, Visit visit, String primaryId, String type,
                                          String testedField, String resultField, EventWriter writer,
                                          ProcessingReceipt receipt) throws Exception {
        boolean tested = "yes".equals(getHepTesting(visit, testedField));
        if (tested || CRCL.equals(type) && receipt != null && receipt.hasCreatinineTransition(visit)) {
            PrEPHepatitisSpecimens.LocalResult local = CRCL.equals(type)
                    ? null : PrEPHepatitisSpecimens.forProcessing(database, visit, type);
            String answer = local != null ? local.result : tested ? getHepTesting(visit, resultField) : null;
            Date date = local != null ? local.specimenDate() : visit.getDate();
            Event result = generateHepAndCrclTestResultsRegistrationEvent(
                    PrEPHepatitisSpecimens.rowId(visit.getVisitId(), type), visit.getBaseEntityId(), type, answer, date);
            result.setFormSubmissionId(derivedSubmissionId(primaryId, type));
            Event companion = receipt == null ? result : receipt.prepareCreatinineCompanion(database, visit, result);
            if (companion != null) {
                writer.write(companion);
            }
        }
    }

    private static boolean hasVerifiedMarpSpecimen(SQLiteDatabase database, Visit visit, String type) {
        String link = PrEPMarpHepatitis.savedLink(visit.getJson(), type);
        if (StringUtils.isBlank(link)) {
            return false;
        }
        if (PrEPMarpHepatitis.resolve(database, visit.getBaseEntityId(), type, link) == null) {
            throw new UnavailableMarpSpecimenException();
        }
        return true;
    }

    private static class UnavailableMarpSpecimenException extends IllegalStateException {
        UnavailableMarpSpecimenException() {
            super("The linked MARP specimen is unavailable for PrEP visit processing");
        }
    }

    private static void enqueueOnce(SQLiteDatabase database, Event event, EventWriter writer) throws Exception {
        if (!isQueued(database, event)) {
            writer.write(event);
            if (!isQueued(database, event)) {
                throw new IllegalStateException("Could not enqueue the selected PrEP event");
            }
        }
    }

    private static boolean isQueued(SQLiteDatabase database, Event event) {
        try (Cursor cursor = database.rawQuery(
                "SELECT baseEntityId, eventType FROM event WHERE formSubmissionId = ? LIMIT 2",
                new String[]{event.getFormSubmissionId()})) {
            if (!cursor.moveToFirst()) {
                return false;
            }
            if (cursor.getCount() != 1 || !event.getBaseEntityId().equals(cursor.getString(0))
                    || !event.getEventType().equals(cursor.getString(1))) {
                throw new IllegalStateException("A different event has the PrEP submission ID");
            }
            return true;
        }
    }

    private static void addEvent(Event event) throws Exception {
        KvpJsonFormUtils.tagEvent(KvpLibrary.getInstance().context().allSharedPreferences(), event);
        JSONObject eventJson = new JSONObject(JsonFormUtils.gson.toJson(event));
        // The shared serializer uses local time with a literal Z. Correct only the event timestamp.
        Date eventDate = event.getEventDate();
        if (eventDate != null) {
            eventJson.put("eventDate", new DateTime(eventDate.getTime(), DateTimeZone.UTC).toString());
        }
        NCUtil.getSyncHelper().addEvent(event.getBaseEntityId(), eventJson);
    }

    private static List<String> pendingPrEPSubmissionIds(VisitRepository repository) {
        SQLiteDatabase database = repository.getReadableDatabase();
        ProcessingReceipt receipt = processingReceipt;
        Set<String> ids = new LinkedHashSet<>();
        if (receipt != null) {
            ids.addAll(receipt.unfinished(database));
        }
        try (Cursor cursor = database.rawQuery(
                "SELECT formSubmissionId FROM event WHERE syncStatus = ? AND eventType IN (?, ?, ?)"
                        + " AND formSubmissionId <> '' ORDER BY rowid",
                new String[]{BaseRepository.TYPE_Unprocessed, Constants.EVENT_TYPE.PrEP_FOLLOWUP_VISIT,
                        TEST_RESULTS_EVENT, Constants.EVENT_TYPE.PrEP_CLIENT_NOT_ELIGIBLE})) {
            while (cursor.moveToNext()) {
                ids.add(cursor.getString(0));
            }
        }
        return new ArrayList<>(ids);
    }

    private static void processIfPending(List<String> ids, PendingProcessor processor) throws Exception {
        if (!ids.isEmpty()) {
            processor.process(ids);
        }
    }

    private static void processQueuedEvents(VisitRepository repository, List<String> requested) throws Exception {
        ClientProcessorForJava processor = NCUtil.getClientProcessorForJava();
        synchronized (processor) {
            // The generic time-based scan can miss an unprocessed row behind its checkpoint.
            List<String> pending = pendingPrEPSubmissionIds(repository);
            pending.retainAll(new HashSet<>(requested));
            for (int start = 0; start < pending.size(); start += PROCESS_BATCH_SIZE) {
                List<String> ids = pending.subList(start, Math.min(start + PROCESS_BATCH_SIZE, pending.size()));
                Map<String, EventClient> byId = new HashMap<>();
                for (EventClient event : NCUtil.getSyncHelper().getEvents(ids)) {
                    if (event.getEvent() != null) {
                        byId.put(event.getEvent().getFormSubmissionId(), event);
                    }
                }
                List<EventClient> events = new ArrayList<>(ids.size());
                for (String id : ids) {
                    EventClient event = byId.get(id);
                    if (event == null) {
                        throw new IllegalStateException("Could not load the queued PrEP event");
                    }
                    events.add(event);
                }
                processor.processClient(events);
            }
        }
    }

    interface EventWriter {
        void write(Event event) throws Exception;
    }

    interface PendingProcessor {
        void process(List<String> ids) throws Exception;
    }

    public static String getPrEPVisitStatus(Visit lastVisit) {
        return getPrEPVisitStatus(lastVisit, null);
    }

    /** Includes the saved first-Screening outcome only for an exact local visit selection. */
    public static String getPrEPVisitStatus(Visit lastVisit, VisitRepository repository) {
        return getPrEPVisitStatus(lastVisit, repository, false);
    }

    public static boolean isPrEPDraftComplete(Visit draft, VisitRepository repository) {
        return Complete.equals(getPrEPVisitStatus(draft, repository, true));
    }

    private static String getPrEPVisitStatus(Visit lastVisit, VisitRepository repository, boolean draft) {
        HashMap<String, Boolean> completionObject = new HashMap<>();
        try {
            JSONObject jsonObject = new JSONObject(lastVisit.getJson());
            JSONArray obs = jsonObject.getJSONArray("obs");

            completionObject.put("is-visit_type-done", computeCompletionStatus(obs, "place"));
            completionObject.put("is-prep_screening-done", PrEPDiabetesScreening.hasDedicatedEvidence(lastVisit)
                    ? (draft ? PrEPDiabetesScreening.readDraft(repository, lastVisit)
                            : PrEPDiabetesScreening.readSubmitted(repository, lastVisit)) != null
                    : computeCompletionStatus(obs, "diabetes"));
            boolean condomCompletion = usesCondomCompletion(jsonObject);
            PrEPInitialScreeningDisposition screening = repository != null && condomCompletion
                    ? PrEPInitialScreeningDisposition.read(repository, lastVisit, jsonObject) : null;
            boolean requiresInitiation = screening == null
                    ? checkIfShouldInitiateToPrEP(obs) : screening == PrEPInitialScreeningDisposition.ELIGIBLE;
            if (requiresInitiation) {
                completionObject.put("is-prep_initiation-done", computeCompletionStatus(obs, "prep_status"));
            }
            if (screening != null || requiresInitiation) {
                completionObject.put("is-other_services-done", condomCompletion
                        ? hasCompletedOtherServices(obs)
                        : computeCompletionStatus(obs, "health_edu_sti_provided"));
            }
        } catch (Exception e) {
            Timber.e(e);
        }
        return getActionStatus(completionObject);
    }

    public static void markCondomCompletionRule(Event newVisit) {
        newVisit.addDetails(OTHER_SERVICES_RULE, CONDOM_RULE);
    }

    public static boolean usesCondomCompletion(Visit visit) throws JSONException {
        return usesCondomCompletion(new JSONObject(visit.getJson()));
    }

    private static boolean usesCondomCompletion(JSONObject visitJson) {
        JSONObject details = visitJson.optJSONObject("details");
        return details != null && CONDOM_RULE.equals(details.optString(OTHER_SERVICES_RULE));
    }

    private static boolean hasCompletedOtherServices(JSONArray obs) throws JSONException {
        String answer = null;
        for (int i = 0; i < obs.length(); i++) {
            JSONObject observation = obs.getJSONObject(i);
            if ("condoms_given".equalsIgnoreCase(observation.optString("fieldCode"))) {
                JSONArray values = observation.optJSONArray("values");
                if (answer != null || values == null || values.length() != 1
                        || !(values.opt(0) instanceof String)) {
                    return false;
                }
                answer = values.getString(0);
            }
        }
        return "yes".equals(answer) || "no".equals(answer);
    }


    public static String getActionStatus(Map<String, Boolean> checkObject) {
        for (Map.Entry<String, Boolean> entry : checkObject.entrySet()) {
            if (entry.getValue()) {
                if (checkObject.containsValue(false)) {
                    return Ongoing;
                }
                return Complete;
            }
        }
        return Pending;
    }

    public static boolean computeCompletionStatus(JSONArray obs, String checkString) throws JSONException {
        int size = obs.length();
        for (int i = 0; i < size; i++) {
            JSONObject checkObj = obs.getJSONObject(i);
            if (checkObj.getString("fieldCode").equalsIgnoreCase(checkString)) {
                return true;
            }
        }
        return false;
    }

    public static void manualProcessVisit(Visit visit) throws Exception {
        VisitRepository repository = KvpLibrary.getInstance().visitRepository();
        manualProcessVisit(repository, visit, PrEPVisitsUtil::addEvent,
                ids -> processQueuedEvents(repository, ids));
    }

    static void manualProcessVisit(VisitRepository repository, Visit visit, EventWriter writer,
                                   PendingProcessor processor) throws Exception {
        if (!getPrEPVisitStatus(visit, repository).equalsIgnoreCase(Complete)) {
            throw new IllegalStateException("The selected PrEP visit is no longer eligible for processing");
        }
        boolean enqueued = enqueue(repository, visit, UUID.randomUUID().toString(), writer);
        Visit current = repository.getPrEPVisit(visit.getBaseEntityId(), visit.getVisitId(), visit.getFormSubmissionId());
        if (current == null || !current.getProcessed()) {
            throw new IllegalStateException("The selected PrEP visit changed before processing");
        }

        String primaryId = primaryEvent(visit, StringUtils.defaultIfBlank(visit.getPreProcessedJson(),
                visit.getJson())).getFormSubmissionId();
        Set<String> selected = new HashSet<>(Arrays.asList(primaryId, derivedSubmissionId(primaryId, HBV),
                derivedSubmissionId(primaryId, HCV), derivedSubmissionId(primaryId, CRCL),
                derivedSubmissionId(primaryId, CLOSURE)));
        List<String> pending = pendingPrEPSubmissionIds(repository);
        pending.retainAll(selected);
        if (!enqueued && pending.isEmpty()) {
            throw new IllegalStateException("The selected PrEP visit has no pending events");
        }
        processIfPending(pending, processor);
        ProcessingReceipt receipt = processingReceipt;
        if (receipt != null && !Collections.disjoint(selected, receipt.unfinished(repository.getReadableDatabase()))) {
            throw new IllegalStateException("The selected PrEP visit still has unfinished processing");
        }
    }

    public static boolean checkIfShouldInitiateToPrEP(JSONArray obs) throws JSONException {
        String shouldInitiate = "";
        int size = obs.length();
        for (int i = 0; i < size; i++) {
            JSONObject checkObj = obs.getJSONObject(i);
            if (checkObj.getString("fieldCode").equalsIgnoreCase("should_initiate")) {
                JSONArray values = checkObj.getJSONArray("values");
                shouldInitiate = values.getString(0);
                break;
            }
        }
        return shouldInitiate.equalsIgnoreCase("yes");
    }

    public static boolean checkIfShouldRemainToPrEP(JSONArray obs) throws JSONException {
        String reasons_stopping_prep = "";
        int size = obs.length();
        for (int i = 0; i < size; i++) {
            JSONObject checkObj = obs.getJSONObject(i);
            if (checkObj.getString("fieldCode").equalsIgnoreCase("reasons_stopping_prep")) {
                JSONArray values = checkObj.getJSONArray("values");
                reasons_stopping_prep = values.toString();
                break;
            }
        }
        return reasons_stopping_prep.contains("hiv_positive");
    }

    private static boolean shouldCreateCloseVisitEvent(Visit v) {
        try {
            JSONObject jsonObject = new JSONObject(v.getJson());
            JSONArray obs = jsonObject.getJSONArray("obs");
            return checkIfShouldRemainToPrEP(obs);
        } catch (Exception e) {
            Timber.e(e);
        }
        return false;
    }

    protected static Event generateHepAndCrclTestResultsRegistrationEvent(String visitId, String baseEntityId, String testType, String testResults, Date testsDate) {
        Event hepTestResultsRegistrationEvent = new Event();

        hepTestResultsRegistrationEvent.setEntityType("ec_prep_hepatitis_and_crcl_test_results");
        hepTestResultsRegistrationEvent.setEventType(TEST_RESULTS_EVENT);
        hepTestResultsRegistrationEvent.setBaseEntityId(baseEntityId);
        hepTestResultsRegistrationEvent.addObs(
                (new Obs())
                        .withFormSubmissionField(DBConstants.KEY.VISIT_ID)
                        .withValue(visitId)
                        .withFieldCode(DBConstants.KEY.VISIT_ID)
                        .withFieldType("formsubmissionField")
                        .withFieldDataType("text")
                        .withParentCode("")
                        .withHumanReadableValues(new ArrayList<>()));

        hepTestResultsRegistrationEvent.addObs(
                (new Obs())
                        .withFormSubmissionField("test_type")
                        .withValue(testType)
                        .withFieldCode("test_type")
                        .withFieldType("formsubmissionField")
                        .withFieldDataType("text")
                        .withParentCode("")
                        .withHumanReadableValues(new ArrayList<>()));

        hepTestResultsRegistrationEvent.addObs(
                (new Obs())
                        .withFormSubmissionField("test_date")
                        .withValue(testsDate)
                        .withFieldCode("test_date")
                        .withFieldType("formsubmissionField")
                        .withFieldDataType("text")
                        .withParentCode("")
                        .withHumanReadableValues(new ArrayList<>()));

        if (testResults != null) {
            hepTestResultsRegistrationEvent.addObs(
                    (new Obs())
                            .withFormSubmissionField("test_results")
                            .withValue(testResults)
                            .withFieldCode("test_results")
                            .withFieldType("formsubmissionField")
                            .withFieldDataType("text")
                            .withParentCode("")
                            .withHumanReadableValues(new ArrayList<>()));

        }
        return hepTestResultsRegistrationEvent;
    }

    public static String getHepTesting(Visit lastVisit, String key) {
        try {
            JSONObject jsonObject = new JSONObject(lastVisit.getJson());
            JSONArray obs = jsonObject.getJSONArray("obs");

            for (int i = 0; i < obs.length(); i++) {
                JSONObject checkObj = obs.getJSONObject(i);
                if (checkObj.getString("fieldCode").equalsIgnoreCase(key)) {
                    JSONArray values = checkObj.getJSONArray("values");
                    return values.getString(0);
                }
            }
            return getFieldValue(obs, key);
        } catch (Exception e) {
            Timber.e(e);
        }
        return null;
    }
}
