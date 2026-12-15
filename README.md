# CastPanel

Android control panel (phone) + Raspberry Pi 3B+ receiver (`pi\`) for casting
phone audio/video to a TV. Built from
`docs\phone-to-pi-casting-2026-12-14\PLAN.md` (read its §2 locked decisions
and §5 architecture before changing anything).

Ground rules: `project\mediartsp` and BitChord are **not** modified or copied.
BitChord is a visual reference only; the font is system Roboto, never SF Pro.

## Status: Milestone 1 complete (M0 skeleton + M1 live)

M1 = mDNS discovery, 6-digit pairing with lockout, persistent token,
WebSocket control, and the Pi receiver (`pi/receiverd.py`, systemd
`castpanel-receiver`) showing an mpv idle card on the TV. Verified on the
real phone + real Pi. Media lanes (M2 audio capture, M3 app capture, M4
URL cast) are **not** started yet — awaiting owner's next feature.

## Build (Android)

Requires JDK 17+ and Android SDK platform 36.

```powershell
cd castpanel\android
# create local.properties with:  sdk.dir=<path to android-sdk>
.\gradlew assembleDebug lintDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

`applicationId` is `app.castpanel`, minSdk 29 / targetSdk 36 / compileSdk 36,
Compose BOM 2024.12.01, Kotlin 2.0.21, AGP 8.9.2, Gradle wrapper 8.11.1.

## Layout

- `android\` — the panel app (single module, package `app.castpanel`)
  - `ui/theme/` — tokens from PLAN.md §4.1/Appendix A (`Color`, `Type`,
    `Shapes`, `Theme` + reduced-motion helper)
  - `ui/components/` — `GlassCard`, `SquirclePill`, `ArtworkBackdrop`,
    `TransportBar`, `ReceiverChip` (+ `LiveDot`), `LaneChip`, `StatRow`,
    `EmptyState`
  - `ui/screens/` — `HomeScreen` (S1), `ReceiverSheetScreen` (S2),
    `SettingsScreen` (S4)
  - `session/NotificationAccess.kt` — declared notification-listener service;
    session monitoring lands in M1/M2
- `pi\` — `receiverd` placeholder (M1, PLAN.md §8)
- `docs\screenshots\` — M0 acceptance screenshots

## M0 acceptance evidence

- `assembleDebug` + `lintDebug`: BUILD SUCCESSFUL.
- Installed and launched on an API 36 emulator (no physical phone was
  attached during this build; owner-device install is still owed at the gate).
- Screenshots at exactly 390×844 and 1280×800 px, all three screens:
  `docs\screenshots\{home,receivers,settings}-{390x844,1280x800}.png`
  (captured with `wm size` + density 160 so the PNGs are exact-size and the
  UI is at true dp size).
- No SF Pro, no BitChord source files anywhere in this tree.

## M1 acceptance evidence (real phone + real Pi)

- Discovery: logcat `resolved name=Living Room Pi ... in 20ms` (<2 s).
- Pairing via phone UI: journal `POST /pair 200` + `paired with a phone
  (code accepted)`; token in phone prefs and Pi `token.txt` (0600).
- Token survives app restart, reinstall, and Pi reboot (token md5
  unchanged; phone auto-reconnected after reboot, ~1 s after service up).
- Idle card: mpv (`--vo=gpu`, DRM) on HDMI showing CASTPANEL card with
  boot pair code; evidence in `docs/screenshots-m1/`.
- Wrong-code lockout: 3 wrong codes → 60 s lock (429), correct code while
  locked also 429.

## Known M0 deviations (see gate report for details)

- S2 is a full-screen tab in M0, not a modal bottom sheet.
- `CaptureService`/`SessionService` manifest entries deferred to M1/M2 with
  their implementations; the FGS permissions are already declared.
- S3 Live, S5 Onboarding, S6 Diagnostics screens not built yet (M0 scope).
- `ArtworkBackdrop` draws synthetic gradient art (no bitmap blur pipeline;
  flat `Surface` fallback when there is no art).
- Wide windows cap content at 640 dp centered.
