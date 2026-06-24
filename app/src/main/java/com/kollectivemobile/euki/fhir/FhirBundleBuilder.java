package com.kollectivemobile.euki.fhir;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.kollectivemobile.euki.model.database.entity.CalendarItem;
import com.kollectivemobile.euki.utils.Constants.BleedingSize;
import com.kollectivemobile.euki.utils.Constants.Body;
import com.kollectivemobile.euki.utils.Constants.Emotions;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Maps Euki's stored {@link CalendarItem} daily records into a Period Tracking MVP FHIR R4
 * {@code collection} Bundle (https://build.fhir.org/ig/jmandel/periodicity/).
 *
 * <p>Mapping is deliberately restrained — it emits <em>only</em> facts the user actually entered,
 * mapped to the IG common clinical core (menstrual flow, the explicit "this is my period" status,
 * symptoms, mood, and free-text notes). Euki categories that are not part of that core and are
 * sensitive in Euki's threat model — contraception, sexual activity, STI/pregnancy test results,
 * appointments, and product/clot counts — are intentionally NOT placed in the shared bundle. See
 * docs/period-tracking-ig.md for the full mapping journal.
 */
public final class FhirBundleBuilder {
    private static final String SYS_LOINC = "http://loinc.org";
    private static final String SYS_SCT = "http://snomed.info/sct";
    private static final String SYS_UCUM = "http://unitsofmeasure.org";
    private static final String SYS_OBS_CAT = "http://terminology.hl7.org/CodeSystem/observation-category";
    private static final String SYS_CYCLE = "https://cycle.fhir.me/CodeSystem/cycle";
    private static final String SYS_EUKI = "https://euki.app/fhir/CodeSystem/euki-tracking";
    private static final String FHIR_BASE = "https://euki.app/fhir";

    private static final String PROFILE_BUNDLE = "https://cycle.fhir.me/StructureDefinition/period-tracking-bundle";
    private static final String PROFILE_PANEL = "https://cycle.fhir.me/StructureDefinition/daily-tracking-panel";
    private static final String PROFILE_FACT = "https://cycle.fhir.me/StructureDefinition/period-tracking-fact";

    private static final String[] FLOW_CODES = {"flow-spotting", "flow-light", "flow-moderate", "flow-heavy"};

    private final SimpleDateFormat dayFormat = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
    private final SimpleDateFormat compactFormat = new SimpleDateFormat("yyyyMMdd", Locale.US);
    private final SimpleDateFormat instantFormat = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US);

    private FhirBundleBuilder() {
    }

    public static String build(List<CalendarItem> items, String appVersion, Date now) {
        return new FhirBundleBuilder().assemble(items, appVersion, now);
    }

    private String assemble(List<CalendarItem> items, String appVersion, Date now) {
        List<CalendarItem> days = new ArrayList<>();
        for (CalendarItem item : items) {
            if (item != null && item.getDate() != null) {
                days.add(item);
            }
        }
        Collections.sort(days, new Comparator<CalendarItem>() {
            @Override
            public int compare(CalendarItem a, CalendarItem b) {
                return a.getDate().compareTo(b.getDate());
            }
        });

        String patientId = "euki-user";
        String deviceId = "euki-app";
        String timestamp = instantFormat.format(now);
        String bundleId = "euki-period-tracking-" + compactFormat.format(now);

        JsonArray entries = new JsonArray();
        entries.add(entry("Patient", patientId, patientResource(patientId)));
        entries.add(entry("Device", deviceId, deviceResource(deviceId, appVersion)));

        JsonArray provenanceTargets = new JsonArray();
        provenanceTargets.add("Patient/" + patientId);
        provenanceTargets.add("Device/" + deviceId);

        JsonArray factEntries = new JsonArray();
        JsonArray panelEntries = new JsonArray();

        for (CalendarItem day : days) {
            String date = dayFormat.format(day.getDate());
            String compact = compactFormat.format(day.getDate());
            List<JsonObject> facts = buildFactsForDay(day, date, compact, patientId, deviceId);
            String note = day.hasNote() ? day.getNote() : null;

            if (facts.isEmpty() && note == null) {
                continue;
            }

            for (JsonObject fact : facts) {
                factEntries.add(entry("Observation", fact.get("id").getAsString(), fact));
                provenanceTargets.add("Observation/" + fact.get("id").getAsString());
            }

            JsonObject panel = dailyPanel(date, compact, facts, note, patientId, deviceId);
            panelEntries.add(entry("Observation", panel.get("id").getAsString(), panel));
            provenanceTargets.add("Observation/" + panel.get("id").getAsString());
        }

        if (factEntries.size() == 0 && panelEntries.size() == 0) {
            throw new IllegalStateException("No FHIR-exportable period tracking data was found");
        }

        entries.addAll(factEntries);
        entries.addAll(panelEntries);
        entries.add(entry("Provenance", "euki-period-tracking-export",
                provenanceResource(provenanceTargets, timestamp, patientId, deviceId)));

        JsonObject bundle = new JsonObject();
        bundle.addProperty("resourceType", "Bundle");
        bundle.addProperty("id", bundleId);
        JsonObject meta = new JsonObject();
        meta.add("profile", arrayOf(PROFILE_BUNDLE));
        bundle.add("meta", meta);
        JsonObject identifier = new JsonObject();
        identifier.addProperty("system", FHIR_BASE + "/period-tracking-export");
        identifier.addProperty("value", bundleId);
        bundle.add("identifier", identifier);
        bundle.addProperty("type", "collection");
        bundle.addProperty("timestamp", timestamp);
        bundle.add("entry", entries);
        return bundle.toString();
    }

    private List<JsonObject> buildFactsForDay(CalendarItem day, String date, String compact,
                                              String patientId, String deviceId) {
        List<JsonObject> facts = new ArrayList<>();

        // Menstrual flow (ordinal source category) and, when the user marked the day as part of a
        // period, the explicit menstrual-status assertion. Flow without that flag is intermenstrual
        // bleeding and carries no status, exactly as the IG describes.
        BleedingSize size = day.getBleedingSize();
        if (size != null) {
            int ordinal = size.ordinal();
            if (ordinal < 0 || ordinal >= FLOW_CODES.length) {
                throw new IllegalStateException("Unsupported bleeding size " + size + " on " + date);
            }
            if (Boolean.TRUE.equals(day.getIncludeCycleSummary())) {
                facts.add(fact("status-" + compact, date, patientId, deviceId, "survey",
                        loinc("8678-5", "Menstrual status - Reported"),
                        sctConcept("289894009", "Menstruation present"), null, null, null));
            }
            facts.add(fact("flow-" + compact, date, patientId, deviceId, "survey",
                    cycleCode("menstrual-flow", "Patient-reported menstrual flow category"),
                    cycleConcept(FLOW_CODES[ordinal]), null, null, null));
        }

        if (day.getBody() != null) {
            for (Body body : day.getBody()) {
                JsonObject value = symptomConcept(body);
                facts.add(fact("body-" + body.name().toLowerCase(Locale.US) + "-" + compact, date,
                        patientId, deviceId, "survey", loinc("75325-1", "Symptom"), value, null, null, null));
            }
        }

        if (day.getEmotions() != null) {
            for (Emotions emotion : day.getEmotions()) {
                JsonObject value = moodConcept(emotion);
                facts.add(fact("mood-" + emotion.name().toLowerCase(Locale.US) + "-" + compact, date,
                        patientId, deviceId, "survey", loinc("80296-7", "Mood"), value, null, null, null));
            }
        }

        return facts;
    }

    // --- Terminology -------------------------------------------------------------------------

    // Confident standard SNOMED CT findings (IG starter set or unambiguous classics); everything
    // else falls back to the Euki-native CodeSystem with display text rather than bending a
    // standard code to fit.
    private JsonObject symptomConcept(Body body) {
        switch (body) {
            case ACNE: return sctConcept("11381005", "Acne");
            case BLOATING: return sctConcept("116289008", "Abdominal bloating");
            case CRAMPS: return sctConcept("431416001", "Cramp");
            case DISCHARGE: return sctConcept("271939006", "Vaginal discharge");
            case FATIGUE: return sctConcept("84229001", "Fatigue");
            case FEVER: return sctConcept("386661006", "Fever");
            case HEADACHE: return sctConcept("25064002", "Headache");
            case NAUSEAS: return sctConcept("422587007", "Nausea");
            case CRAVINGS: return eukiConcept("food-cravings", "Food cravings");
            case ITCHY: return eukiConcept("itchy", "Itchiness");
            case SEVEREPAIN: return eukiConcept("severe-pain", "Severe pain");
            case STOMACHACHE: return eukiConcept("stomachache", "Stomachache");
            case TENDERBREASTS: return eukiConcept("tender-breasts", "Tender breasts");
            case OVULATION: return eukiConcept("ovulation", "Ovulation (user-marked)");
            default: return eukiConcept(body.name().toLowerCase(Locale.US), titleCase(body.name()));
        }
    }

    private JsonObject moodConcept(Emotions emotion) {
        switch (emotion) {
            case STRESSED: return sctConcept("73595000", "Stress");
            case SAD: return sctConcept("366979004", "Low mood");
            case IRRITABLE: return sctConcept("24199005", "Irritability");
            case CALM: return eukiConcept("calm", "Calm");
            case UNMOTIVATED: return eukiConcept("unmotivated", "Unmotivated");
            case HAPPY: return eukiConcept("happy", "Happy");
            case ANGRY: return eukiConcept("angry", "Angry");
            case ENERGETIC: return eukiConcept("energetic", "Energetic");
            case HORNY: return eukiConcept("increased-libido", "Increased libido");
            default: return eukiConcept(emotion.name().toLowerCase(Locale.US), titleCase(emotion.name()));
        }
    }

    // --- Resource builders -------------------------------------------------------------------

    private JsonObject dailyPanel(String date, String compact, List<JsonObject> facts, String note,
                                  String patientId, String deviceId) {
        JsonObject panel = new JsonObject();
        panel.addProperty("resourceType", "Observation");
        panel.addProperty("id", "panel-" + compact);
        JsonObject meta = new JsonObject();
        meta.add("profile", arrayOf(PROFILE_PANEL));
        panel.add("meta", meta);
        panel.addProperty("status", "final");
        panel.add("category", arrayOfObject(category("survey", "Survey")));
        panel.add("code", cycleCode("daily-tracking-panel", "Daily tracking panel"));
        panel.add("subject", reference("Patient", patientId));
        panel.addProperty("effectiveDateTime", date);
        panel.add("performer", arrayOfObject(reference("Patient", patientId)));
        panel.add("device", reference("Device", deviceId));

        if (!facts.isEmpty()) {
            JsonArray hasMember = new JsonArray();
            for (JsonObject f : facts) {
                hasMember.add(reference("Observation", f.get("id").getAsString()));
            }
            panel.add("hasMember", hasMember);
        }
        if (note != null) {
            panel.add("note", arrayOfObject(noteObject(note)));
        }
        return panel;
    }

    private JsonObject fact(String id, String date, String patientId, String deviceId,
                            String categoryCode, JsonObject code, JsonObject valueCodeableConcept,
                            JsonObject valueQuantity, JsonObject method, String note) {
        JsonObject obs = new JsonObject();
        obs.addProperty("resourceType", "Observation");
        obs.addProperty("id", id);
        JsonObject meta = new JsonObject();
        meta.add("profile", arrayOf(PROFILE_FACT));
        obs.add("meta", meta);
        obs.addProperty("status", "final");
        obs.add("category", arrayOfObject(category(categoryCode,
                categoryCode.equals("vital-signs") ? "Vital Signs" : "Survey")));
        obs.add("code", code);
        obs.add("subject", reference("Patient", patientId));
        obs.addProperty("effectiveDateTime", date);
        obs.add("performer", arrayOfObject(reference("Patient", patientId)));
        obs.add("device", reference("Device", deviceId));
        if (valueCodeableConcept != null) {
            obs.add("valueCodeableConcept", valueCodeableConcept);
        }
        if (valueQuantity != null) {
            obs.add("valueQuantity", valueQuantity);
        }
        if (method != null) {
            obs.add("method", method);
        }
        if (note != null) {
            obs.add("note", arrayOfObject(noteObject(note)));
        }
        return obs;
    }

    private JsonObject patientResource(String id) {
        JsonObject patient = new JsonObject();
        patient.addProperty("resourceType", "Patient");
        patient.addProperty("id", id);
        JsonObject text = new JsonObject();
        text.addProperty("status", "generated");
        text.addProperty("div", "<div xmlns=\"http://www.w3.org/1999/xhtml\"><p>Euki local app user. "
                + "No directly identifying patient details are included in this export.</p></div>");
        patient.add("text", text);
        return patient;
    }

    private JsonObject deviceResource(String id, String appVersion) {
        JsonObject device = new JsonObject();
        device.addProperty("resourceType", "Device");
        device.addProperty("id", id);
        device.addProperty("status", "active");
        JsonObject name = new JsonObject();
        name.addProperty("name", "Euki");
        name.addProperty("type", "user-friendly-name");
        device.add("deviceName", arrayOfObject(name));
        JsonObject type = new JsonObject();
        type.addProperty("text", "Period-tracking application");
        device.add("type", type);
        JsonObject version = new JsonObject();
        version.addProperty("value", appVersion == null ? "unknown" : appVersion);
        device.add("version", arrayOfObject(version));
        return device;
    }

    private JsonObject provenanceResource(JsonArray targets, String timestamp, String patientId,
                                          String deviceId) {
        JsonObject provenance = new JsonObject();
        provenance.addProperty("resourceType", "Provenance");
        provenance.addProperty("id", "euki-period-tracking-export");
        JsonArray targetRefs = new JsonArray();
        for (int i = 0; i < targets.size(); i++) {
            JsonObject ref = new JsonObject();
            ref.addProperty("reference", targets.get(i).getAsString());
            targetRefs.add(ref);
        }
        provenance.add("target", targetRefs);
        provenance.addProperty("recorded", timestamp);
        JsonArray agents = new JsonArray();
        agents.add(agent("Assembler", reference("Device", deviceId)));
        agents.add(agent("Author", reference("Patient", patientId)));
        provenance.add("agent", agents);
        return provenance;
    }

    private JsonObject agent(String typeText, JsonObject who) {
        JsonObject agent = new JsonObject();
        JsonObject type = new JsonObject();
        type.addProperty("text", typeText);
        agent.add("type", type);
        agent.add("who", who);
        return agent;
    }

    // --- Small JSON helpers ------------------------------------------------------------------

    private JsonObject entry(String type, String id, JsonObject resource) {
        JsonObject entry = new JsonObject();
        entry.addProperty("fullUrl", FHIR_BASE + "/" + type + "/" + id);
        entry.add("resource", resource);
        return entry;
    }

    private JsonObject category(String code, String display) {
        JsonObject coding = new JsonObject();
        coding.addProperty("system", SYS_OBS_CAT);
        coding.addProperty("code", code);
        coding.addProperty("display", display);
        JsonObject cc = new JsonObject();
        cc.add("coding", arrayOfObject(coding));
        return cc;
    }

    private JsonObject reference(String type, String id) {
        JsonObject ref = new JsonObject();
        ref.addProperty("reference", type + "/" + id);
        return ref;
    }

    private JsonObject loinc(String code, String display) {
        return concept(SYS_LOINC, code, display);
    }

    private JsonObject cycleCode(String code, String display) {
        return concept(SYS_CYCLE, code, display);
    }

    private JsonObject sctConcept(String code, String display) {
        return concept(SYS_SCT, code, display);
    }

    private JsonObject eukiConcept(String code, String display) {
        return concept(SYS_EUKI, code, display);
    }

    private JsonObject cycleConcept(String code) {
        JsonObject coding = new JsonObject();
        coding.addProperty("system", SYS_CYCLE);
        coding.addProperty("code", code);
        JsonObject cc = new JsonObject();
        cc.add("coding", arrayOfObject(coding));
        return cc;
    }

    private JsonObject concept(String system, String code, String display) {
        JsonObject coding = new JsonObject();
        coding.addProperty("system", system);
        coding.addProperty("code", code);
        coding.addProperty("display", display);
        JsonObject cc = new JsonObject();
        cc.add("coding", arrayOfObject(coding));
        return cc;
    }

    private JsonObject noteObject(String text) {
        JsonObject note = new JsonObject();
        note.addProperty("text", text);
        return note;
    }

    private JsonArray arrayOf(String value) {
        JsonArray array = new JsonArray();
        array.add(value);
        return array;
    }

    private JsonArray arrayOfObject(JsonObject value) {
        JsonArray array = new JsonArray();
        array.add(value);
        return array;
    }

    private String titleCase(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        String lower = value.toLowerCase(Locale.US);
        return Character.toUpperCase(lower.charAt(0)) + lower.substring(1);
    }

    /** Convenience for the share flow: pull every stored day out of the date-keyed map. */
    public static List<CalendarItem> toDayList(Map<String, CalendarItem> map) {
        return new ArrayList<>(map.values());
    }
}
