# Period Tracking IG integration notes

This demo adds Period Tracking MVP FHIR sharing
(https://build.fhir.org/ig/jmandel/periodicity/) to Euki. It maps the cycle data Euki already
stores into a FHIR R4 Bundle, encrypts it on-device as a SMART Health Link, uploads only ciphertext
to `https://ktc.joshuamandel.com`, and hands the clinician a `https://periodicity.fhir.me/#shlink:/…`
link (QR + copy + share), revocable from inside the app.

## Success checklist

- Privacy & Data screen can seed a synthetic seven-cycle history as ordinary `CalendarItem` rows
  that are visible and editable in Euki's own calendar.
- The share screen builds a Period Tracking MVP FHIR R4 Bundle from the same stored `CalendarItem`
  records — no hidden fixture.
- The app encrypts the exact Bundle on-device as a compact JWE (`alg:dir`, `enc:A256GCM`,
  `zip:DEF`, `cty:application/fhir+json`) with a fresh 12-byte IV.
- Only ciphertext and opaque metadata go to KTC. The AES-256 content key rides in the `shlink:/`
  fragment after `#` and is never sent to the host.
- The share UI shows an on-screen QR, copy-to-clipboard, OS share-sheet, an honest expiry/use-limit
  policy line, and a real **Stop sharing** action (`DELETE /api/manage`) that purges the ciphertext.

## What is mapped (normalized layer)

Only user-entered facts that fit the IG common clinical core are emitted, one `period-tracking-fact`
Observation each, grouped per day under a `daily-tracking-panel`.

| Euki source (`CalendarItem`) | FHIR fact | Value |
|---|---|---|
| `bleeding_size` (SPOTING/LIGHT/MEDIUM/HEAVY) | `cycle#menstrual-flow` | `flow-spotting` / `flow-light` / `flow-moderate` / `flow-heavy` |
| `include_cycle_summary == true` with bleeding | LOINC `8678-5` menstrual status | SNOMED `289894009` (menstruation present) |
| `body[]` symptoms | LOINC `75325-1` symptom | SNOMED finding where exact, else Euki-native code |
| `emotions[]` | LOINC `80296-7` mood | SNOMED finding where exact, else Euki-native code |
| `note` | — | `note.text` on that day's `daily-tracking-panel` |

### Terminology choices

- Flow uses the project `cycle` CodeSystem ordinal categories — never converted to mL.
- `include_cycle_summary` is Euki's explicit "this bleeding is my period" flag, so it (and only it)
  produces the `menstrual-status` present assertion. A `bleeding_size` day **without** that flag is
  exported as flow only — i.e. intermenstrual bleeding — exactly as the IG models it. Euki has no
  "not menstruating" control, so the explicit-negative status `289895005` is never emitted.
- Confident standard SNOMED CT findings are used for: cramps `431416001`, headache `25064002`,
  fatigue `84229001`, abdominal bloating `116289008`, nausea `422587007`, acne `11381005`,
  fever `386661006`, vaginal discharge `271939006` (body); stress `73595000`, low mood `366979004`,
  irritability `24199005` (emotions).
- Everything else (food cravings, itchiness, severe pain, stomachache, tender breasts, ovulation
  marker; calm, unmotivated, happy, angry, energetic, increased libido) uses the Euki-native
  CodeSystem `https://euki.app/fhir/CodeSystem/euki-tracking` with display text, rather than bending
  a standard code to fit.

## What is deliberately NOT shared

Euki tracks several categories that are outside the IG common core **and** especially sensitive in
Euki's threat model. These are intentionally excluded from the shared Bundle, and no full native
snapshot is attached, so they never leave the device in the link:

- Contraception (pills, IUD, implant, patch, ring, shot, daily barrier methods, long-term methods)
- Sexual activity (STI/pregnancy protection counts, masturbation, oral/anal sex, orgasm, sex toys)
- STI and pregnancy test results
- Appointments and reminders
- Bleeding product and clot counts (proxy data, not the clinical core)

Predicted periods, fertility windows, and any roll-up cycle statistics are also out of scope — the
viewer derives cycles and medians from the granular facts.

## Bundle shape

`collection` Bundle → one `Patient` (no identifying details), one source `Device` (Euki +
versionName), per-day `daily-tracking-panel` Observations that `hasMember` the day's facts, the
granular `period-tracking-fact` Observations, and a `Provenance`. Facts are grouped with
`hasMember`, never `Observation.component`.

## Where it lives in the app

- `fhir/ShlinkCrypto.java` — on-device compact JWE + HKDF (auth/key derivation for managed links).
- `fhir/FhirBundleBuilder.java` — `CalendarItem` → FHIR R4 Bundle (Gson).
- `fhir/SmartHealthLink.java` — KTC create (`POST /api/links`), upload (`POST /api/manage/files`),
  revoke (`DELETE /api/manage`); builds the `shlink:/` and viewer URL.
- `fhir/FhirSampleData.java` — synthetic seven-cycle `CalendarItem` history.
- `fhir/QrEncoder.java` — ZXing QR bitmap.
- `ui/fhir/FhirSharingActivity.java` + `res/layout/activity_fhir_sharing.xml` — the share surface,
  launched from `ui/privacy/PrivacyFragment` ("Share health data with a clinician").

## Build & run

```sh
echo "sdk.dir=$HOME/Android/Sdk" > local.properties   # or set ANDROID_SDK_ROOT
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Open Euki → Privacy & Data → "Share health data with a clinician". Tap "Load Euki demo data", then
"Create SMART Health Link", and scan or copy the `https://periodicity.fhir.me/#shlink:/…` link.

## Verification

Verified end to end on an `android-34` emulator with the rebuilt `com.kollectivemobile.euki`
debug APK:

- `./gradlew :app:assembleDebug` builds cleanly with the new `fhir/` package and the
  `com.google.zxing:core` dependency.
- Privacy & Data → "Share health data with a clinician" opens the share screen. "Load Euki demo
  data" seeds the synthetic history; the days appear in Euki's own Calendar list view as ordinary
  entries (Light flow, Cramps, Unmotivated, Ovulation/Discharge, the "Flow lighter than usual this
  cycle." note, etc.) and drive Euki's own next-period prediction.
- "Create SMART Health Link" builds the Bundle from those records, encrypts on-device, creates the
  managed link (`POST /api/links`), uploads ciphertext (`POST /api/manage/files`), and shows a
  scannable QR plus the `periodicity.fhir.me/#shlink:/…` link, the copy / share actions, and an
  honest "Auto-expires … · up to 25 opens" policy line.
- Opening the resulting link in the published viewer at `https://periodicity.fhir.me/` decrypts
  client-side and renders the full "Menstrual cycle review" (SOURCE = Euki, 6 complete cycles +
  1 in progress, bleeding/pain timeline, and the irritability / low mood / headache / bloating /
  fatigue symptom heatmap) — all computed from the granular facts.
- Take-down works: the link's data URL returns `200` while live and `404` after tapping
  "Stop sharing (take it down)" (`DELETE /api/manage`), confirming the ciphertext is purged.
- Privacy boundary confirmed: KTC only ever receives the compact JWE and opaque metadata; the
  decryption key stays in the URL fragment.
