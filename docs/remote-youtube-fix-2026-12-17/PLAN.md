# CastPanel: YouTube crash fix + full Toshiba remote + Pi power off

Date: 2026-12-17
Project: `C:\Users\purpo\Documents\Anubis\project\castpanel`
Status: PROPOSED. No source changes made. Waiting for user approval.

## 0. Scope and constraints

User wants:
1. Fix the YouTube-link cast crash in the Android app.
2. Full QA audit of the Android -> Pi -> TV path, not just the crash.
3. Full Toshiba TV remote page.
4. Source/Input button as a main control (change TV inputs).
5. TV power off in the remote.
6. Pi power off button next to Clean memory / Reboot TV.
7. Do not break CEC volume up/down/mute.

Constraints:
- Until approval: only research, reading files, and this MD.
- Do not modify `mediartsp` (separate local-file RTSP server) or BitChord.
- Do not edit `PLAN.md` / `REPORT.md` (owner docs).
- Do not add Step 3 / MCP until P0 exit criteria are green.
- UI status must come from a Pi acknowledgement, not an optimistic local state.
- Pi 3B+: H.264 1080p30 max, no 1080p60, no HEVC. No Kodi / Android TV / desktop.
- Tests that count are on the real phone + real Pi + real TV. Emulator does not count for video.

## 1. YouTube crash: verified root cause

### Evidence collected (read-only)

| Check | Result |
|---|---|
| JVM repro with the exact `NewPipeExtractor v0.27.1` jar + its cached deps (`nanojson`, `jsoup 1.24.1`, `rhino 1.8.1`, `protobuf-javalite 4.36.2`, `jsr305`) | Resolves a normal YouTube URL: title, duration 213 s, 16 video-only, 5 audio, HLS present. So the extractor itself works on a desktop JVM. |
| `newpipe-extractor` bytecode | `Utils.encodeUrlUtf8` calls `java/net/URLEncoder.encode(String, Charset)`; `Utils.decodeUrlUtf8` calls `java/net/URLDecoder.decode(String, Charset)`; `YoutubeParsingHelper` calls `java/util/stream/Collectors.toUnmodifiableList()`. All three are Java 10+ APIs. |
| `android/app/build.gradle.kts` lines 34-37 | `sourceCompatibility`/`targetCompatibility` = Java 17, but **no** `isCoreLibraryDesugaringEnabled`, **no** `coreLibraryDesugaring` dependency. |
| Built APK dex scan | Contains `java/util/stream/Collectors` and `toUnmodifiableList` references, no `j$/...` desugared copies. So the Java 10 calls were not backported. |
| Device | `ZF6226X65K` is Android 11 (API 30). Android 11 lacks the Java 10 `URLEncoder`/`URLDecoder` Charset overloads and `Collectors.toUnmodifiableList` (added to Android later). |
| Prior art | TeamNewPipe issue #11270: NewPipeExtractor v0.24.0 crashes on Android with `NoSuchMethodError: No static method toUnmodifiableList()`; maintainer fix is `coreLibraryDesugaring 'com.android.tools:desugar_jdk_libs_nio:2.0.4'`. NewPipeExtractor issue #1534: `NoSuchMethodError` on `URLDecoder.decode(String, Charset)` on Android 11/9. |

### Why the app crashes instead of showing an error

- `AdFreeResolver.resolve()`:
  - `initOnce()` (line 69) is outside the `try`.
  - `try` starts at line 70, `catch (e: Exception)` at line 115. A `NoSuchMethodError` is a `java.lang.Error`, not an `Exception`, so it escapes.
- `CastPanelState` runs the resolver in a coroutine on `SupervisorJob() + Dispatchers.Main.immediate` with no `CoroutineExceptionHandler`. An uncaught `Error` on the main dispatcher terminates the process.
- Result: tapping Cast on a YouTube link kills the app before any status/error can be shown.

### Fix (after approval)

1. `android/app/build.gradle.kts`
   - In `compileOptions`: `isCoreLibraryDesugaringEnabled = true`.
   - In `dependencies`: `coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")` (latest on Google Maven as of today).
2. Optional cleanup in the same block: exclude `org.mozilla:rhino-engine` from `NewPipeExtractor` (it pulls `javax.script`, absent on Android, and the extractor does not use the JSR-223 engine). Re-check after the first build; do not add ProGuard rules unless a release build complains.
3. `AdFreeResolver.kt`
   - Move `initOnce()` inside the `try`.
   - Catch `Throwable` (keep the existing friendly message mapping for `Exception`, add a short honest message for `LinkageError`/other `Error`).
   - Log the stack trace with `Log.e`, not just `e.message`.
4. `CastPanelState.kt`
   - Add a `CoroutineExceptionHandler` to the cast scope so any remaining uncaught `Throwable` becomes a user-visible error, not a process crash.
   - Confirm `castLinkInternal` returns a `Failed` result for all throwables.
5. Rebuild debug, install on `ZF6226X65K`, capture `adb logcat -s AdFreeResolver AndroidRuntime` while casting a YouTube link, confirm no `FATAL EXCEPTION` and that the TV plays.

Fallback only if logcat proves it: Rhino 1.8.1 / `jdk.dynalink` or `java.lang.invoke` issue. Do not pin Rhino preemptively; the extractor never calls `setOptimizationLevel` or `optimizer.*`, and D8 already removed `StringConcatFactory` references.

### Acceptance for the crash fix

- Full URL, `youtu.be`, Shorts, `/embed/`, `/live/` (live should show "live streams are not supported yet", not crash), and a playlist link behave as designed.
- Private / age-restricted / unavailable links show the existing honest messages; no crash.
- Cast starts 1080p30 H.264 playback on the TV; audio stays in sync.
- CEC volume up/down/mute still work before and after the change.
- No `FATAL EXCEPTION` in logcat during the run.

## 2. Full QA audit

### Android
- `assembleDebug` and `assembleRelease` both build; release minify is off today, verify no missing-class warnings for NewPipeExtractor/Rhino.
- Manifest: INTERNET, network security, foreground service types, cleartext for Pi IP.
- `minSdk = 26` in Gradle vs "29" in README: confirm intended value and align docs.
- YouTube URL extraction (`extractYouTubeId`, `extractUrl`): full, short, Shorts, embed, music, with text around the link, with tracking params.
- Threading: resolver off main thread; timeout 20 s; double-tap Cast; navigating away while resolving; rotation.
- Error UI: no paired receiver, WS disconnected, Pi unreachable, Pi returns 4xx/5xx, malformed JSON.
- Reconnect after Pi reboot; state restore after process death.

### Protocol
- WS message types: cast, system, system.result, error, session state.
- Ack/timeout rules; unknown action returns an honest error; no optimistic success.
- REST `/cec` and `/iptv` payload shapes match Android `IptvClient`.

### Pi (`pi/receiverd.py`)
- `_cec_run` / `_cec_action` return codes and "Not Acknowledged" handling.
- mpv/RTSP 8654 and WS 8787 remain healthy while remote commands are pressed rapidly.
- Serialize `cec-ctl` calls (a lock) so overlapping presses cannot interleave.
- systemd services `castpanel-receiver`, `castpanel-mpv` restart cleanly; journal has no tracebacks.
- `vcgencmd get_throttled` = `0x0` under load; memory/CPU headroom.
- sudoers drop-in only allows the exact helper paths; `visudo -cf` passes.

### End-to-end
- Phone -> Pi -> TV for the three primary lanes: app/YouTube, direct media, Live TV.
- URL expiry / resume after ~6 h; under-voltage state; packet loss/reconnect.
- Regression: CEC volume up/down/mute; mpv fallback; Clean memory; Reboot TV.

### Audit output
- A short findings table: ID, severity, symptom, root cause, fix, retest result, evidence path (logcat / journal / screenshot).
- Fix only what is in scope for this round; list anything else as follow-up.

## 3. Full Toshiba remote

### Remote research summary
- CT-90336 / CT-90334 / URC103TSBLCD are Toshiba LCD/LED universal remotes (~2010-2013).
- Physical buttons found across the family: Power, Input/Source, 0-9, Menu, Guide/EPG, Up/Down/Left/Right, OK, Exit/Return, Vol+/-, CH+/-, Mute, Red/Green/Yellow/Blue, Info, Subtitle, Text/Teletext, Quick, ATV/DTV, Recall, transport (Play/Pause/Stop/Rew/FF/Prev/Next), Timer.

### Button -> CEC plan (`cec-ctl` `ui-cmd`)

Supported over CEC (candidate list; verify each on the real TV):
- Power off: existing `--standby` (`tv_off` / `power_off` already in `_cec_action` line 3913).
- Power on: existing `--image-view-on` (`tv_on` / `power_on`, line 3908).
- Source/Input: `input_select`; fallback `select_av_input` (test which one opens the source list on the Toshiba).
- D-pad: `up`, `down`, `left`, `right`.
- OK: `select` (try `enter` as fallback if the TV ignores `select`).
- Back/Exit: `exit`.
- Menu: `root_menu` (try `setup_menu` if the TV uses that for settings).
- Home: `root_menu` (same key; label it "Home/Menu" if the TV behaves identically).
- Guide: `electronic_program_guide`.
- Info: `display_information`.
- Volume: `volume_up`, `volume_down`, `mute` (must stay on the existing proven path).
- Channel: `channel_up`, `channel_down`, `previous_channel`.
- Numbers: `number_0` .. `number_9`, `enter`, `clear`.
- Transport: `play`, `stop`, `pause`, `rewind`, `fast_forward`, `forward`, `backward`.
- Page: `page_up`, `page_down`.
- Timer: `timer_programming`.
- Help: `help`.

Not available over standard CEC (do not fake; show disabled with a short reason):
- Subtitle, Teletext/Text, colour keys (R/G/Y/B), picture mode, aspect ratio, sleep timer, favourites, options, dedicated Recall if `previous_channel` does not map.
- These need an IR blaster; the Pi has none.

### Backend changes (`pi/receiverd.py`)
- Generalize `_cec_action(action)` (line 3881) into a whitelist map of Android action names -> `cec-ctl` ui-cmd.
- Add a press+release helper: `cec-ctl -d /dev/cec0 --playback --to 0 --user-control-pressed ui-cmd=<x>` then `--user-control-released ui-cmd=<x>` (or one invocation if `cec-ctl` accepts both; verify on the Pi). Navigation and OK must release, otherwise the TV key sticks.
- Keep the existing volume behavior exactly: press, check rc and "Not Acknowledged", fallback to mpv volume +5 / -5 / mute.
- Non-volume keys: no mpv fallback. Return `{ok: false, cec: false, message: "TV did not answer CEC"}` when the TV does not ack.
- Serialize `cec-ctl` calls with a lock; add a small debounce for repeated presses.
- Return shape: `{ok, method: "cec"|"none", cec: bool, message}`; unknown action stays `{ok: false, error: "unknown_action"}`.
- REST `/cec` (line 6568) continues to dispatch `action`; no new endpoint required.
- Optional: expose a `remote` capability list so the Android UI can disable unsupported keys from one source of truth.

### Android UI
- New `TvRemoteScreen.kt` (or an expanded section of `LiveTvScreen.kt`) reachable from the main/top bar, not buried at the bottom of Live TV.
- Layout:
  - Top row: Power off (TV), Source/Input (emphasized as the main button), Back/Exit.
  - D-pad + OK in the center; Home/Menu and Guide/Info around it.
  - Rockers: Vol +/- and CH +/-; Mute.
  - Keypad 0-9, Enter, Clear (collapsible/dialog to save space on phones).
  - Transport row: Play/Pause, Stop, Rew, FF.
  - Unsupported keys shown disabled with a short "not available over CEC" note, or omitted from the primary layout and documented.
- Every button calls `state.tvRemote(action)`; status line shows the Pi's last ack (`cecNotice`) with the actual method/fallback, not a local assumption.
- Reuse existing `SquirclePill` / Material 3 tokens; no new font; no hardcoded colors.
- Accessibility: content descriptions for icons, 48 dp touch targets, portrait and landscape.
- `CastPanelState.tvVolume` (line 1389) generalizes to `tvRemote(action)`; keep `tvVolume` compatibility for existing callers if easier.
- `IptvClient.cec` already posts `/cec`; no protocol change needed for REST.
- Error/toast: "No paired receiver", "Could not reach the TV", "TV did not answer CEC".

### Source/Input behavior
- "Source" opens the TV's input list via `input_select`; the user then picks with D-pad + OK.
- If the Toshiba only cycles inputs, document that and optionally add a "Next input" long-press.
- Acceptance: pressing Source shows the TV input list; D-pad + OK changes to the Pi's HDMI port; volume/mute still work afterwards.

### TV power off
- Existing backend `tv_off`/`power_off` sends `--standby`.
- Add a TV power-off button in the remote (distinct from the Pi power-off button).
- Keep `tv_on`/`power_on` as the way to wake the TV; test whether the Pi can wake the TV after standby with `--image-view-on`.

## 4. Pi power off (safe shutdown)

Current state:
- `_system_clean_memory()` line 5547 -> `sudo -n /usr/local/sbin/castpanel-clean-memory`.
- `_system_reboot()` line 5576 -> `sudo -n /usr/local/sbin/castpanel-reboot`.
- WS `system` handler lines 7051-7069 supports `clean_memory` and `reboot`.
- Helpers + sudoers are installed by `tests/setup_pi_system_actions.py`; `tests/setup_pi_bluetooth_service.py` also rewrites `/etc/sudoers.d/castpanel` and must keep all allowed helpers.
- No power-off helper exists yet.

Plan:
1. Add `POWEROFF_SH = "#!/bin/sh\nexec /usr/bin/systemctl poweroff\n"` to `tests/setup_pi_system_actions.py`, install it as `/usr/local/sbin/castpanel-poweroff` (mode 755, root:root), and add it to the sudoers NOPASSWD list.
2. Update `tests/setup_pi_bluetooth_service.py` SUDOERS to include `/usr/local/sbin/castpanel-poweroff` so running it later does not remove permission.
3. `pi/receiverd.py`:
   - Add `_system_poweroff()` using `sudo -n /usr/local/sbin/castpanel-poweroff`.
   - In the WS `system` handler, accept `power_off`: send `system.result` `{action: "power_off", ok: true, message: "TV is shutting down…"}` immediately, then run the helper from a short `threading.Timer` (0.8 s, like reboot).
   - Log the helper failure if any; no blocking of the WS thread.
4. Android:
   - `WsProtocol.systemAction`: allow `"power_off"` (update comment to list `clean_memory | reboot | power_off`).
   - `CastPanelState`: add `powerOffPi()` with the same connected check as `cleanPiMemory()`/`rebootPi()`.
   - `ReceiverSheet`: add a third pill "Power off TV" (Pi) next to Clean memory and Reboot TV, with an `AlertDialog` confirmation: "The Pi will shut down safely. After it stops, you can switch off the power." Confirm -> `state.powerOffPi()`.
   - Handle `system.result` for `power_off`; clear `systemBusy`; on WS disconnect after a power-off, show "TV is shutting down" instead of a generic error.
   - Keep Clean memory and Reboot TV unchanged.
5. Deploy helpers on the Pi with the setup script (idempotent), run `visudo -cf /etc/sudoers.d/castpanel`, restart `castpanel-receiver`.
6. Acceptance: pressing Power off asks for confirmation; Pi sends the ack; TV shuts down within a few seconds; services stop cleanly; no filesystem corruption on next boot; Clean memory and Reboot TV still work.

## 5. Verification and evidence

Build:
- From `castpanel\android`: `.\gradlew.bat :app:assembleDebug` (JDK 21 from `gradle.properties`).
- Install: `adb install -r app\build\outputs\apk\debug\app-debug.apk`.
- Logcat: `adb logcat -c` then `adb logcat -s AdFreeResolver AndroidRuntime CastPanel`.

Pi:
- Deploy via existing Paramiko setup scripts; remote host `ssh.bibaputt.dpdns.org` (never "LAN only").
- Check `journalctl -u castpanel-receiver -n 200`, `vcgencmd get_throttled`, `systemctl status castpanel-mpv`.

Test matrix (minimum):
- T1 YouTube full URL -> resolves, no crash, plays 1080p30, audio in sync.
- T2 YouTube short/Shorts/embed -> resolves, plays.
- T3 Private/age-restricted/unavailable -> honest message, no crash.
- T4 Direct mp4/HLS URL -> plays.
- T5 CEC Vol+/Vol-/Mute -> TV answers; fallback path still works with TV volume.
- T6 Remote D-pad + OK + Back + Menu -> TV navigates.
- T7 Source -> TV input list opens; D-pad + OK changes input.
- T8 TV power off / on -> standby and wake.
- T9 Pi power off -> confirm, ack, clean shutdown, reboot works.
- T10 Clean memory / Reboot TV -> regression pass.
- T11 Rapid remote presses -> no stuck keys, no receiverd errors.
- T12 Unsupported keys -> disabled, honest note.

Evidence to keep: logcat excerpt, Pi journal excerpt, `get_throttled`, screenshots of the remote in portrait and landscape, and one screenshot per remote flow on the TV.

## 6. Order of work

- M0: User taps Allow on the `ZF6226X65K` USB-debugging prompt. Capture baseline crash logcat for the YouTube cast. Confirm the exact `NoSuchMethodError` (expected from `Utils.decodeUrlUtf8` / `encodeUrlUtf8` / `YoutubeParsingHelper`).
- M1: Enable core library desugaring + harden `AdFreeResolver` / coroutine scope. Build, install, verify T1-T3.
- M2: QA audit pass; fix in-scope defects; record findings.
- M3: Pi CEC whitelist + press/release + lock; test T6-T8, T11 on the TV.
- M4: Full remote UI + Source button + TV power off; test on phone.
- M5: Pi power-off helper + sudoers + WS + Android button; test T9.
- M6: Regression T5, T10, T12; final report + evidence; update docs if approved.

## 7. Open questions / blockers

- ADB is `unauthorized` for `ZF6226X65K`: user must tap Allow USB debugging on the phone before logcat/repro.
- Confirm which phone to test (A11 ZF6226X65K; A16 tablet as second if needed).
- Confirm Pi deployment access (setup scripts default `192.168.0.109`, user `cast`) vs `ssh.bibaputt.dpdns.org`.
- Toshiba model/year for this TV? It affects whether `input_select` opens a list or cycles, and which CEC keys are accepted.
- Is a release build part of this round, or debug only?
