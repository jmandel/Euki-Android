package com.kollectivemobile.euki.fhir;

import com.kollectivemobile.euki.model.database.entity.CalendarItem;
import com.kollectivemobile.euki.utils.Constants.BleedingSize;
import com.kollectivemobile.euki.utils.Constants.Body;
import com.kollectivemobile.euki.utils.Constants.Emotions;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Builds a synthetic seven-cycle tracking history as ordinary {@link CalendarItem} rows. The demo
 * loader saves these through the normal calendar store, so the user can inspect or edit the data in
 * Euki's own calendar and the FHIR export reads the same records the app already shows — no hidden
 * fixture. Only the categories the Euki export maps (flow, period status, symptoms, emotions,
 * notes) are seeded.
 */
public final class FhirSampleData {
    private static final String[] CYCLE_STARTS = {
            "2025-12-08", "2026-01-05", "2026-02-02", "2026-03-03",
            "2026-03-31", "2026-04-28", "2026-05-26",
    };

    // Per-period-day flow, expressed as BleedingSize ordinals: MEDIUM, MEDIUM, LIGHT, LIGHT, SPOTING.
    private static final BleedingSize[] FLOW_PATTERN = {
            BleedingSize.MEDIUM, BleedingSize.MEDIUM, BleedingSize.LIGHT, BleedingSize.LIGHT, BleedingSize.SPOTING,
    };

    private FhirSampleData() {
    }

    public static List<CalendarItem> build() {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        Map<String, CalendarItem> days = new LinkedHashMap<>();

        try {
            for (int cycle = 0; cycle < CYCLE_STARTS.length; cycle++) {
                Date start = format.parse(CYCLE_STARTS[cycle]);

                for (int offset = 0; offset < FLOW_PATTERN.length; offset++) {
                    CalendarItem day = ensureDay(days, format, addDays(start, offset));
                    day.setBleedingSize(FLOW_PATTERN[offset]);
                    // The first four days are the period proper; the trailing spotting day is the
                    // tapering tail and is intentionally NOT flagged as a period day.
                    day.setIncludeCycleSummary(offset < 4);

                    List<Body> body = new ArrayList<>();
                    if (offset < 3) {
                        body.add(Body.CRAMPS);
                    }
                    if (offset == 0 || (cycle % 2 == 0 && offset == 1)) {
                        body.add(Body.HEADACHE);
                    }
                    if (offset == 1) {
                        body.add(Body.BLOATING);
                    }
                    day.setBody(body);

                    List<Emotions> emotions = new ArrayList<>();
                    if (offset < 2) {
                        emotions.add(Emotions.SAD);
                    }
                    if (offset < 4) {
                        emotions.add(Emotions.UNMOTIVATED);
                    }
                    if (cycle % 3 == 0 && offset == 0) {
                        emotions.add(Emotions.STRESSED);
                    }
                    day.setEmotions(emotions);
                }

                // A few PMS days before the next period and a mid-cycle ovulation marker.
                if (cycle + 1 < CYCLE_STARTS.length) {
                    Date nextStart = format.parse(CYCLE_STARTS[cycle + 1]);
                    for (int back = 4; back >= 2; back--) {
                        CalendarItem pms = ensureDay(days, format, addDays(nextStart, -back));
                        pms.setEmotions(new ArrayList<>(Arrays.asList(Emotions.IRRITABLE, Emotions.SAD)));
                        pms.setBody(new ArrayList<>(Arrays.asList(Body.TENDERBREASTS,
                                back == 3 ? Body.HEADACHE : Body.CRAVINGS)));
                    }
                }

                CalendarItem ovulation = ensureDay(days, format, addDays(start, 14));
                ovulation.setBody(new ArrayList<>(Arrays.asList(Body.OVULATION, Body.DISCHARGE)));
            }

            // Intermenstrual spotting (bleeding without a period flag) plus a couple of diary notes,
            // to exercise the missing-data and note paths end to end.
            CalendarItem spotting = ensureDay(days, format, format.parse("2026-03-18"));
            spotting.setBleedingSize(BleedingSize.SPOTING);
            spotting.setIncludeCycleSummary(false);
            spotting.setNote("Light spotting mid-cycle, not a period.");

            ensureDay(days, format, format.parse("2026-02-03"))
                    .setNote("Needed ibuprofen for cramps before work.");
            ensureDay(days, format, format.parse("2026-05-28"))
                    .setNote("Flow lighter than usual this cycle.");
        } catch (ParseException e) {
            throw new IllegalStateException("Invalid sample date", e);
        }

        return new ArrayList<>(days.values());
    }

    private static CalendarItem ensureDay(Map<String, CalendarItem> days, SimpleDateFormat format, Date date) {
        String key = format.format(date);
        CalendarItem existing = days.get(key);
        if (existing != null) {
            return existing;
        }
        CalendarItem item = new CalendarItem(date);
        days.put(key, item);
        return item;
    }

    private static Date addDays(Date date, int amount) {
        Calendar calendar = Calendar.getInstance();
        calendar.setTime(date);
        calendar.add(Calendar.DAY_OF_MONTH, amount);
        return calendar.getTime();
    }
}
