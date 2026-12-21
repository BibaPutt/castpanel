# QA Baseline, Research and Read-only Audit — 2026-12-17

Owner: cp-qa (read-only QA; no source edits).
Repo: `C:\Users\purpo\Documents\Anubis\project\castpanel`.

---

## Task A — Baseline YouTube cast logcat

### Device / installed build

| Item | Value |
|---|---|
| Serial (adb) | `HA2A041R` (the only device listed by `adb devices -l`) |
| Model / product / device | `XT2571-1` / `XT2571-1` / `XT2571-1` |
| Android | 16 (API 36), `ro.build.version.release=16`, `ro.build.version.sdk=36` |
| Screen | 1840x2944 physical, density 340, `user_rotation=0` |
| Package | `app.castpanel` |
| versionName / versionCode | `0.2.0` / `2` (`minSdk=26`, `targetSdk=36`) |
| firstInstallTime / lastUpdateTime | `2026-12-14 19:43:36` / `2026-12-17 15:04:18` |
| APK path | `/data/app/~~n0BlTK_dp6qNBcNt9bfrVw==/app.castpanel-pPV0EgJshCyrTHMcrTq42w==/base.apk` (21,524,216 bytes) |
| Installed APK dex scan (pulled to temp, read-only) | 14 dex files; **0** `j$/` desugared classes; raw `toUnmodifiableList` and `java/net/URLEncoder` references present |

Conclusion: the installed APK on the tablet is the **pre-fix** build (no core-library desugaring, no `j$/` copies), matching the PLAN.md baseline dex scan.

### Cast flow exercised

1. `adb -s HA2A041R logcat -c`; launched app with `monkey -p app.castpanel -c android.intent.category.LAUNCHER 1`.
2. Home (Cast) tab, lane chip showed `Auto`; tapped lane chip (top right, bounds ~`[1950,1344][2109,1446]`) → menu `Auto / Audio only / App capture / Link`; tapped `Link`.
3. Swiped up to reach the link field (`android.widget.EditText`, bounds `[835,1202][2109,1338]`, hint "Paste a YouTube, website or direct link").
4. Tapped the field and injected `https://www.youtube.com/watch?v=dQw4w9WgXcQ` via `adb shell input text`; verified the text in a `uiautomator dump`.
5. Cleared logcat, tapped `Send link to Living Room Pi` (bounds `[835,1364][2109,1475]`).
6. Captured `adb logcat -d -v time` (974 lines) to temp `logcat-baseline.txt`.

Receiver was already paired and connected: "Living Room Pi · Connected · 192.168.0.109", ambient slideshow active ("TV idle screen / Ambient slideshow · 254 photos").

### Result: NO crash on this device

- App PID before tap: `14484`; PID 5 s after tap: `14484` (same process, still resumed `app.castpanel/.MainActivity`).
- No `FATAL EXCEPTION`, no `AndroidRuntime`, no `NoSuchMethodError`, no `NoSuchFieldError`, no `LinkageError` anywhere in the 974-line logcat.
- Relevant logcat lines:

```
12-17 19:08:55.193 I/CastPanelState(14484): control target -> Pi (link=WaitingPiAck)
12-17 19:08:55.211 I/CastPanelState(14484): link sent to Pi: 'Rick Astley - Never Gonna Give You Up (Official Video) (4K Remaster)' muxed=false
```

- Pi side (`journalctl -u castpanel-receiver`) confirms the resolve+playback path succeeded:

```
Dec 17 19:08:54 castpi python3[430]: [receiverd] link session start queued (async)
Dec 17 19:08:54 castpi python3[430]: [receiverd] mpv loadfile https://...googlevideo.com/videoplayback?...itag=136... IPC failed: [Errno 11] Resource temporarily unavailable
Dec 17 19:08:54 castpi python3[430]: [receiverd] link buffer wait done pos=0.0 ahead=0.0s released=True after 0.3s
Dec 17 19:08:55 castpi python3[430]: [receiverd] link separate audio attached (try 1)
Dec 17 19:08:55 castpi python3[430]: [receiverd] link playing after 0.6s: Rick Astley - Never Gonna Give You Up (Official Video) (4K Remaster)
Dec 17 19:08:55 castpi python3[430]: [receiverd] link session playing: Rick Astley - Never Gonna Give You Up (Official Video) (4K Remaster)
Dec 17 19:09:53 castpi python3[430]: [receiverd] "POST /cec HTTP/1.1" 400 -
Dec 17 19:09:54 castpi python3[430]: [receiverd] watch ABR: throttle -> 480p at 59.6s (480p (Pi power cap))
Dec 17 19:09:54 castpi python3[430]: [receiverd] link resume seek -> 59.6s
Dec 17 19:09:55 castpi python3[430]: [receiverd] link separate audio attached (try 1)
Dec 17 19:09:55 castpi python3[430]: [receiverd] link playing after 0.4s: Rick Astley - Never Gonna Give You Up (Official Video) (4K Remaster)
```

- Note: the 1080p itag=136 load was followed ~60 s later by an ABR downshift to 480p labelled "Pi power cap". The Pi reported `vcgencmd get_throttled` = `0x50005` during this session (see Task C). This is consistent with the earlier finding that under-voltage drives the 480p cap.

### Why the crash did not reproduce here

- The tablet is Android 16 (API 36), whose platform `libcore` already provides the Java 10 APIs NewPipeExtractor calls (`java.net.URLDecoder.decode(String, Charset)`, `java.net.URLEncoder.encode(String, Charset)`, `java.util.stream.Collectors.toUnmodifiableList`). The missing-desugaring call therefore resolves at runtime on API 36.
- The crash is expected on the Android 11 device `ZF6226X65K` (API 30), which lacks those Java 10 overloads. **That device was not attached to adb during this run** (`adb devices -l` listed only `HA2A041R`), and no wireless adb endpoint was visible. Therefore the exact `NoSuchMethodError` stack trace could **not** be captured on real hardware from this agent.
- Expected failure (from PLAN.md and NewPipeExtractor bytecode, to be confirmed on the A11 phone): `java.lang.NoSuchMethodError` thrown inside `org.schabi.newpipe.extractor.utils.Utils` (`decodeUrlUtf8` / `encodeUrlUtf8`) or `YoutubeParsingHelper` (`Collectors.toUnmodifiableList`), escaping `AdFreeResolver.resolve()` because the pre-fix code calls `initOnce()` outside `try` and catches only `Exception` (a `NoSuchMethodError` is an `Error`).

### Worktree note

At the time of this capture the working tree already contained uncommitted edits by other agents (`git status --short` shows modified `android/app/build.gradle.kts`, `AdFreeResolver.kt`, `CastPanelState.kt`, `HomeScreen.kt`, etc.) that implement the planned fix. That does **not** affect this baseline: the build installed on `HA2A041R` (15:04:18) was verified from its pulled `base.apk` to contain zero `j$/` desugared classes, i.e. the pre-fix APK.

### Reproduce / evidence files

- Temp evidence (this host): `C:\Users\purpo\AppData\Local\Temp\opencode\logcat-baseline.txt`, `installed-base.apk`, `ui-*.xml`, `tablet-after-send.png`, `pi-audit.txt`.
- Re-run: same 6 steps above; filter with
  `adb -s HA2A041R logcat -d -v time | Select-String -Pattern "FATAL EXCEPTION|AndroidRuntime|AdFreeResolver|CastPanel|NoSuchMethodError|NoSuchFieldError|LinkageError"`.

---

## Task C — Read-only QA audit (2026-12-17, ~19:10-19:25 IST)

Scope: read-only review of the current working tree (which already contains other agents' edits) and a read-only Pi snapshot. No files edited outside this doc. No builds run by QA (UI reported Gradle still busy); the findings marked "verify" are static until the fixed APK exists.

### Device / build identity
- Tablet `HA2A041R` = `XT2571-1`, Android 16 (API 36); installed `app.castpanel` 0.2.0 / code 2 (pre-fix, 0 `j$/` classes) — see Task A.
- Pi `castpi` 192.168.0.109: `castpanel-receiver` + `castpanel-mpv` active since 17:00:16 IST, 3B+ H.264 1080p30.

### Findings

| ID | Sev | Finding | Evidence | Fix / retest |
|---|---|---|---|---|
| QA-01 | P0 (root cause, fix present in tree, unverified build) | Pre-fix APK lacks core-library desugaring; `NoSuchMethodError` on API < 33 escapes `catch (Exception)`. Worktree now enables `isCoreLibraryDesugaringEnabled` + `desugar_jdk_libs_nio:2.1.5`, moves `initOnce()` inside `try`, catches `Throwable` and logs with `Log.e`, and adds `CoroutineExceptionHandler` + `castLink` `catch (Throwable)`. | `android/app/build.gradle.kts:37,73-77`; `AdFreeResolver.kt:70,115-118`; `CastPanelState.kt:135-139,889-901` | Blocked on build: assembleDebug, pull APK, scan dex for `j$/` classes and no raw `java.net.URLEncoder.encode(String,Charset)` refs; run on A11 `ZF6226X65K`. Tablet (A16) cannot prove the fix. |
| QA-02 | Medium | `scopeGuard` only logs uncaught coroutine errors; PLAN §1 asked for a user-visible error. For `castLink` this is covered by its own `catch (Throwable)`; other `scope.launch` sites can still fail silently to the user. | `CastPanelState.kt:135-137` | Acceptable for this round if documented; otherwise set a `_linkState`/`_systemNotice` in the handler. Follow-up. |
| QA-03 | Medium (latent) | `AdFreeResolver.resolve` is blocking code inside `withTimeoutOrNull(20 s)` on `Dispatchers.IO`; a blocking call cannot be preempted by the coroutine timeout, so a hung extraction can exceed 20 s and the "timed out" message only appears after it returns (last observed: extractor returned OK). OkHttp downloader defaults apply. | `CastPanelState.kt:920-923`; `AdFreeResolver.kt:53-133` | Low likelihood (SponsorBlock has 5 s timeouts); add explicit call timeout later if seen. |
| QA-04 | Low/Medium | Double-tap Cast launches concurrent `castLink` coroutines; only `linkAckJob` is cancelled, not an in-flight resolve job. Two resolves can race and send two `session.start.link`. | `CastPanelState.kt:889-904` | Track a `linkResolveJob` and cancel it before starting a new cast; test rapid double tap. |
| QA-05 | Low (honesty) | `remoteAck("input_select")` says "Input list opened." and volume says "TV volume changed." after only a CEC ACK; an ACK confirms the key was accepted, not the TV-side result. | `CastPanelState.kt:1426-1433` | Prefer ack-level wording ("Source key sent.") or keep if owner approves. |
| QA-06 | Low | Press+release sent in one `cec-ctl` call is checked with a single `"Not Acknowledged" not in out`; a press ACK + release NACK yields `ok:false` and a possible stuck key (rare). No debounce implemented (PLAN §3); only `CEC_LOCK` serialisation, 5 s timeout per call, rapid taps queue. | `pi/receiverd.py:3911,3965-3971`; PI-RESULT §3 | Real-TV T11 (rapid presses) is the test; add debounce only if backlog is observed. |
| QA-07 | Low (spec) | `cec-ctl` exits 0 on NACK — receiverd correctly parses output text. `--user-control-released` takes no argument and follows pressed; all whitelist names match Pi's 1.30.1 help (input-select 0x34, select-av-input-function 0x69, back 0x0d, number-0-or-number-10 0x20, device-root-menu 0x09). | `pi/receiverd.py:3857-3896`; RESEARCH.md §1 | Verified statically. |
| QA-08 | Medium (pre-existing, security) | Pi `cast` user also has the image-default `(ALL : ALL) ALL` sudo group rule, so the sudoers drop-in is not the only privileged path for `cast`. | PI-RESULT §3 note | Out of scope this round; hardening follow-up (remove group sudo or tighten). |
| QA-09 | High (environment, blocks T1/T5/T6-T8) | Under-voltage on the Pi: `vcgencmd get_throttled` = `0x50005` at 19:09 (bit0 under-voltage now, bit2 throttled now, bits 16/18 occurred) and `0x50000`/`0xd0005` after restart. Coincides with ABR downshift to 480p ("Pi power cap") ~60 s into the link play. Memory: 855 MB total, ~408 MB available, 344 MB cache; `/` 4.5G/15G used; temp ~58.5 C. Fails the `get_throttled = 0x0` pass criterion. | Task A journal; PI-RESULT §3; `pi-audit.txt` | PSU/cable fix (5 V/2.5 A supply/quality cable) separate from this round; until then 1080p playback may cap. |
| QA-10 | Info | `Power off TV` (Pi) added to ReceiverSheet with confirmation dialog; WS system `power_off` is distinct from REST `/cec` `power_off` (TV standby). Helper `/usr/local/sbin/castpanel-poweroff` + NOPASSWD entry installed and `visudo -cf` OK; helper NOT invoked (Pi stayed up). `power_off` handler acks `{ok:true}` then runs helper after 0.8 s timer, mirrors reboot. | `ReceiverSheet.kt:298,308,341-351`; `CastPanelState.kt:536-540,1632-1640`; `pi/receiverd.py:5641-5650,7131-7138`; PI-RESULT §2-3 | Live poweroff test deferred (would take Pi down). Code path static + unit-tested. |
| QA-11 | Low (docs) | README says `minSdk 29 / targetSdk 36 / compileSdk 36`; `build.gradle.kts` has `minSdk = 26`. | `README.md:30`; `build.gradle.kts:9,13-14` | Align doc (or minSdk) per owner decision. |
| QA-12 | Info | Manifest: `INTERNET` + `ACCESS_NETWORK_STATE` + `ACCESS_WIFI_STATE` + `CHANGE_WIFI_MULTICAST_STATE` + `POST_NOTIFICATIONS` + `RECORD_AUDIO` + `FOREGROUND_SERVICE*`; `usesCleartextTraffic="true"` app-wide (LAN HTTP to Pi, needed); services declare `mediaProjection`. No `networkSecurityConfig` restricting cleartext to LAN. | `AndroidManifest.xml:7-17,36,59-69` | Acceptable for LAN app; note only. |
| QA-13 | Info | Logcat warnings `W/CastPanelAmbient` pointed at `CastPanelState.kt:257-259` (`refreshAmbient` calls `fetchStatus/fetchPiTemp/fetchPiStats`); non-fatal, image-freezing-avoidance noise, not a crash. | `logcat-baseline.txt`; `CastPanelState.kt:257-262` | No action needed unless it spams. |
| QA-14 | Blocker (env) | Real TV/monitor at 19:07-19:15 answered NO CEC message (`POLL`, `GIVE_DEVICE_VENDOR_ID`, `IMAGE_VIEW_ON`, ui-cmds all "Not Acknowledged"; topology only Pi LA 4). User clarified the display is currently a **monitor**, not the Toshiba TV — so TV-side tests (T5-T8, T11, Source list, tv_off/tv_on) cannot be run now. | PI-RESULT §4; user message 2026-12-17 | First try on the real Toshiba must have HDMI-CEC/Regza Link enabled and the Pi on that HDMI port; run the order in PI-RESULT §4 (volume_up, display_information, dpad, select, exit, root_menu, input_select last, then tv_off/tv_on). Until then environment-blocked. |
| QA-15 | Blocker (env) | A11 phone `ZF6226X65K` not on adb → exact pre-fix `NoSuchMethodError` stack not captured; the fix's crash-free proof on API 30 still needs the phone. | Task A; `adb devices -l` | Attach phone / allow USB debugging; retest T1-T3. |

### Android source review notes (current tree)
- `AdFreeResolver.kt:70` `initOnce()` is now inside `try`; `:115` rethrows `CancellationException`; `:117-118` catches `Throwable` and `Log.e`s the stack; failed result message includes class name fallback. Good.
- `CastPanelState.kt:889-901` catches `Throwable` (except cancellation) and sets `LinkUiState.Failed`. `:920-923` resolves on `Dispatchers.IO`. `:135-139` scope has `SupervisorJob() + Dispatchers.Main.immediate + scopeGuard` (guard logs only, see QA-02).
- `tvRemote` (1407-1424) uses REST via `IptvClient.cec` on IO, updates `_cecNotice` from `res.ok/method/message`; `tvVolume` delegates to it (1405) so existing callers keep working. `powerOffPi` (1632-1640) mirrors `rebootPi`; `system.result` handler at 536-540 clears `systemBusy` and sets notice.
- `WsProtocol.kt:131-132` documents `clean_memory | reboot | power_off` and sends `{type:"system", action}`.
- `TvRemoteScreen.kt`: every key calls `state.tvRemote(action)` (helper `press` at 93); action strings match the Pi whitelist (tv_off/tv_on/input_select/root_menu/up/down/left/right/select/electronic_program_guide/setup_menu/display_information/volume_*/mute/channel_*/previous_channel/rewind/play/pause/stop/fast_forward/backward/forward/timer_programming/help/page_up/page_down/number_*/clear/enter). No unsupported action sent; disabled chips carry `disabled()` + reason content description (635-645). Static only: UI-RESULT says not yet compiled — needs build + on-device visual check (5 bottom tabs).
- `pi/receiverd.py`: CEC lock + whitelist + press+release, NACK detection by output text, volume/mute fallback unchanged, `tv_on`/`tv_off` direct messages, unknown action → `unknown_action`; `input_select` → `input-select`. All match RESEARCH.md.
- `tests/setup_pi_system_actions.py` and `tests/setup_pi_bluetooth_service.py` both write sudoers including `castpanel-poweroff`; `visudo -cf` OK on Pi.

### Pi read-only snapshot (temp `pi-audit.txt`, ~19:10 IST)
- `castpanel-receiver` PID 430 and `castpanel-mpv` PID 429 active since 17:00:16 IST; no tracebacks in journal; mpv idle/playing with `AV: ...` progress lines; recent 400 and `IPC failed: [Errno 11]` lines are the known non-fatal link-load noise.
- `/etc/sudoers.d/castpanel` NOPASSWD: clean-memory, reboot, bt start, bt stop (snapshot before PI-RESULT deployed poweroff); `/usr/local/sbin/castpanel-*` present; `cec-ctl` 1.30.1, `/dev/cec0` present, `vc4_hdmi`.
- `vcgencmd get_throttled` = `0x50005` at 19:09 (and `0x50000` baseline / `0xd0005` under restart load in PI-RESULT); `free -m` 855 total / 408 available; `/` 33% used; SoC ~58.5 C.
- CEC topology at snapshot: only the Pi's own logical address 4; no TV LA; all TV-bound messages NACKed (monitor, no CEC).

### Retest gate for the real TV (first try)
1. TV has HDMI-CEC enabled (Toshiba: Regza Link / HDMI Control) and Pi is on a TV HDMI input; ear/display shows Pi input.
2. `cec-ctl -d /dev/cec0 -S` shows the TV logical address 0 (not just Pi LA 4).
3. `POST /cec {"action":"volume_up"}` → `method:"cec"` (not mpv) to prove ack path.
4. `display_information` (info), D-pad `up/down`, `select`, `exit` (back), `root_menu`, then `input_select` last (restore Pi input).
5. Only then `tv_off` (standby) and `tv_on` (`image-view-on`) — confirm wake works before relying on standby.
6. A11 phone: install fixed APK, cast YouTube URL, confirm no `FATAL EXCEPTION`, playback 1080p30 (power permitting), audio sync.
