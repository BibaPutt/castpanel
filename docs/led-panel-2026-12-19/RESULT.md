# LED Panel — Result Report (2026-12-19)

## Behaviour changed
- Added hidden `Tab.LedPanel` destination reachable only from Settings via "LED Panel" row; excluded from bottom nav.
- Added `LedPanelScreen` (Bitcard/Bitcoin-ledger styled) with preview, power, channels dropdown (all 7 combos), mode selector (Manual/Ambient Flow/Sound Reactive), brightness/speed/sensitivity, mic permission + level meter.
- Added `LedClient` using OkHttp pattern; state flows in `CastPanelState`.
- Pi: new isolated `pi/led.py` driver + `/led` GET/POST on port 8787, persistence, startup init, ambient/sound loops.
- Sound reactive captures mic on phone, sends normalized level at ~15 Hz; stops on leave/mode/off/background.

## Files touched
- android/app/src/main/java/app/castpanel/net/LedClient.kt (new)
- android/app/src/main/java/app/castpanel/ui/screens/LedPanelScreen.kt (new)
- android/app/src/main/java/app/castpanel/ui/CastPanelApp.kt
- android/app/src/main/java/app/castpanel/ui/CastPanelState.kt
- android/app/src/main/java/app/castpanel/ui/screens/SettingsScreen.kt
- pi/led.py (new)
- pi/receiverd.py (routes + startup init)
- docs/led-panel-2026-12-19/RESULT.md (new)

## API contract
- GET /led -> {enabled, mode, channels, brightness, speed, sensitivity, driverOK, soundActive, running, lastError, pins, updatedAt}
- POST /led {action: set_enabled|set_mode|set_channels|set_brightness|set_speed|set_sensitivity|set_pins|audio_frame, ...}
- Persisted: /var/lib/castpanel/led.json (fallback ~/castpanel/led.json)

## Build/test
- .\gradlew.bat testDebugUnitTest -> BUILD SUCCESSFUL
- .\gradlew.bat assembleDebug -> BUILD SUCCESSFUL
- .\gradlew.bat lintDebug -> BUILD SUCCESSFUL

## Real-device verification
- NOT performed in this environment (no phone/Pi attached). Hardware behavior unverified. Pi GPIO backend detection (RPi.GPIO/lgpio) must be confirmed on device; vcgencmd throttling not checked.

## Known limits
- Pin selection UI not exposed beyond default mapping; can be changed via POST set_pins.
- Mic capture uses AudioRecord; OEM differences may require tuning.
- Ambient/sound loops are basic and should be load-tested on Pi.
