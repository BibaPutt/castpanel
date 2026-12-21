# Research: cec-ctl remote keys, Toshiba CT-90336 family, Android desugaring

Date: 2026-12-17. Author: cp-qa (read-only research; sources below). Pi facts were read from
`cec-ctl` 1.30.1 on the Pi (`192.168.0.109`, `cast`); web facts are cited with URLs.

---

## 1. `cec-ctl` (v4l-utils 1.30.1 on the Pi)

### 1.1 Flags that exist on this Pi (authoritative help output saved in temp `pi-cec-help.txt`)

- `--user-control-pressed ui-cmd=<val>[,has-opt-arg=..,play-mode=..,ui-function-media=..,ui-function-select-av-input=..,...]` — sends `USER_CONTROL_PRESSED` (0x44).
- `--user-control-released` — "Send USER_CONTROL_RELEASED message (0x45)". It takes **no argument** and no `ui-cmd=`.
- `--standby` — "Send STANDBY message (0x36)".
- `--image-view-on` — "Send IMAGE_VIEW_ON message (0x04)".
- `--list-ui-commands` exists in v4l-utils master help (`utils/cec-ctl/cec-ctl.cpp:832`), but the Pi's 1.30.1 top-level help does not list it and `--help-uc` does not exist in this build (cp-pi finding). The ui-cmd values are printed under `--user-control-pressed` in `--help`/`--help-all`, which is what was used.

### 1.2 Can press and release go in ONE invocation? Yes.

- `cec-ctl` parses options into a `std::vector<cec_msg> msgs` (`cec-ctl.cpp`, `msgs.push_back(msg)` at lines 1858, 1901, 1940, 1974, 1979, 1995) and transmits each message in order.
- Confirmed by upstream usage: v4l-utils issue `cz172638/v4l-utils#3` shows a single command
  `cec-ctl ... --user-control-pressed ui-cmd=power-toggle-function --user-control-released`
  transmitting `USER_CONTROL_PRESSED (0x44)` then `USER_CONTROL_RELEASED (0x45)`, both `Tx, OK`.
- cp-pi verified the same on the real Pi: cec-ctl 1.30.1 accepts both flags in one call and emits sequence 0x44 then 0x45.
- Order matters: put `--user-control-pressed ...` **before** `--user-control-released` (message order follows option order). `pi/receiverd.py:3965-3967` does this.
- For a key to register (and not stick) the release must follow the press; a press-only send is only right for the hold-style volume keys, which keep their existing proven path (`volume_up`, `volume_down`, `mute`).

### 1.3 ui-cmd names (from the Pi help output)

| Action | ui-cmd (value) | Notes |
|---|---|---|
| Source / Input | `input-select` (0x34) | opens the TV's source list on CEC TVs that implement UI command "Input Select" |
| fallback Source | `select-av-input-function` (0x69) | different command; needs optional arg `ui-function-select-av-input=...` to pick a specific input |
| OK | `select` (0x00) | primary; `enter` exists separately |
| D-pad | `up` (0x01), `down` (0x02), `left` (0x03), `right` (0x04) | |
| Back / Exit | `back` (0x0d) | **there is no `exit` ui-cmd**; `back` is the Return/Exit key |
| Menu | `device-root-menu` (0x09) | `device-setup-menu` (0x0a) is the settings menu |
| Guide | `electronic-program-guide` (0x53) | |
| Info | `display-information` (0x35) | |
| Numbers | `number-1`..`number-9` (0x21-0x29), `number-0-or-number-10` (0x20) | 0 has no `number-0` name |
| Channel | `channel-up`, `channel-down`, `previous-channel` (0x32) | |
| Transport | `play`, `stop`, `pause`, `rewind`, `fast-forward`, `skip-forward` (0x4b), `skip-backward` (0x4c) | skip = next/prev |
| Other | `clear`, `page-up`, `page-down`, `timer-programming` (0x54), `help` | |
| Power (alt) | `power-toggle-function` (0x6b) | not used; direct `--standby` / `--image-view-on` is cleaner |

All mapped names in `pi/receiverd.py:3857-3896` match this help output.

### 1.4 Ack detection and `--standby` / `--image-view-on`

- `cec-ctl` exits 0 even when the message is NACKed: the output contains `Tx, Not Acknowledged (n), Max Retries`. Success must therefore be judged by the absence of `"Not Acknowledged"` in combined stdout/stderr (`pi/receiverd.py:3932,3940,3948,3955,3960,3968`). Confirmed on the Pi (NACKs return rc 0).
- `--standby` sends CEC `STANDBY` (0x36) to logical address 0 (TV); `--image-view-on` sends `IMAGE_VIEW_ON` (0x04). Both are standard CEC features a CEC-enabled Toshiba should support; `image-view-on` is the normal way for a playback device to wake a TV from standby when HDMI-CEC control is on. **Unverified on the real Toshiba**: the connected sink at test time answered no CEC at all (PI-RESULT §4). A monitor usually has no CEC at all.
- TV prerequisites for any of this: HDMI-CEC enabled on the TV (Toshiba menu wording: "Regza Link" / "HDMI Control"/"CEC"), the Pi on the TV's HDMI port with the CEC pin wired through, and the TV supporting "System Audio / device control". If the TV NACKs everything, the app correctly reports `TV did not answer CEC` (non-volume keys never fall back to mpv).
- Note: on a single-invocation press+release, if the press is ACKed but the release is NACKed, output contains `Not Acknowledged` → function returns `ok:false` even though the press may have registered. Low risk; keep release in the same call (sending separately would still NACK). Watch for stuck keys on real TV.

---

## 2. Toshiba remote family CT-90336 / CT-90334 / URC103TSBLCD

### 2.1 Sources

- Replacement-remote manual for the Toshiba LCD family **CT-90326, CT-90380, CT-90336, CT-90351, RM-L890** (VODOOL; `manuals.plus/ae/1005005732205221`, fetched via search snippet; the site returns 403 to direct fetch): Power, 0-9, Vol+/-, CH (P^/Pv), Up/Down/Left/Right, OK, Menu, Return/Exit, Quick, AD, ATV/DTV, TEXT, SUBTITLE, colored R/G/Y/B, plus the usual Input/Source, Mute, Guide, Info listed in the family.
- **CT-90326 interactive key map** (`mandisremotes.com/en/1039106/Toshiba-CT-90326-75014827-layout.html`): Power, INPUT, MUTE, Menu, Up/Left/OK/Right/Down, Exit, Return, Vol+/-, Quick, Guide, PR+/-, 1-9, RED/GREEN/YELLOW/BLUE, SUBTITLE, AD, ATV/DTV, Text, Timer. This is the closest verifiable button list for the family.
- CT-90336/CT-90334 are sold as compatible models by generic replacement sellers (lipiworld, Amazon ANM, dukanindia). **No official Toshiba manual for CT-90336/CT-90334 specifically was retrievable**; the list below is the union of the family manuals above.
- Comparable official Toshiba manuals: CT-90302 (INPUT, PIC SIZE, FREEZE, CH RTN, BACK, MENU, EXIT, transport PAUSE/PLAY/STOP/SKIP/REW/FF, SUBS, AUDIO), CT-90325 (INPUT, POWER, SLEEP, FREEZE, PIC MODE, PIC SIZE, 100, FAV, RECALL, C.CAPTION, CH RTN, ENTER).

### 2.2 Physical keys → CEC ui-cmd / no CEC equivalent

| Physical key (family) | CEC ui-cmd | Verdict |
|---|---|---|
| Power | `--standby` (off), `--image-view-on` (on) | sent as CEC direct messages |
| Input / Source | `input-select` (fallback `select-av-input-function`) | supported in principle; wrong key if the Toshiba uses the "list" variant vs cycle |
| 0-9 | `number-0-or-number-10`, `number-1..9` | |
| Vol+ / Vol- / Mute | `volume-up` / `volume-down` / `mute` (press-only) | keep existing proven path + mpv fallback |
| CH+ / CH- | `channel-up` / `channel-down` | |
| Up/Down/Left/Right | `up`/`down`/`left`/`right` | |
| OK / Enter | `select`, `enter` | |
| Menu | `device-root-menu` | setup/settings menu: `device-setup-menu` |
| Return / Exit / Back | `back` | |
| Info / i+ | `display-information` | |
| Guide / EPG | `electronic-program-guide` | |
| Prev CH / CH RTN / Recall | `previous-channel` | maps if the TV implements it; if not, TV NACKs |
| Transport Play/Pause/Stop/Rew/FF | `play`/`pause`/`stop`/`rewind`/`fast-forward` | |
| Skip / Next / Prev | `skip-forward` / `skip-backward` | |
| Timer | `timer-programming` | |
| Quick / Help | `help` | closest CEC key; Toshiba "Quick" has no guaranteed CEC key |
| ATV/DTV | — (no CEC key) | would be TV tuner mode; not applicable while the Pi is the source; unsupported |
| Subtitle / SUBTITLE | — | no CEC ui-cmd for subtitle toggle in this list; needs IR blaster |
| TEXT / Teletext | — | no CEC ui-cmd; IR only |
| Red/Green/Yellow/Blue | — | CEC has no color-key ui-cmd in `cec-ctl`; IR only |
| Picture mode / PIC SIZE / Aspect / FREEZE | — | IR only |
| Sleep | — | IR only |
| Favourites / 100 / FAV | — | IR only |
| AD (audio description) | — | IR only |
| Colored / RECALL etc. | — | as above |

So the CEC-capable set covers Power, Source, digits, D-pad/OK, Menu, Back, Info, Guide, channel, volume/mute, transport, prev-channel, timer, help. IR-only keys (subtitle, teletext, color keys, picture/aspect/AV mode, sleep, favourites, AD) are honestly disabled in the UI.

---

## 3. Android core library desugaring

### 3.1 Why the YouTube link crashes on Android 11

- `java.util.stream.Collectors.toUnmodifiableList()` was added in **API level 33** (Android API diff 33; Java 10). Source: https://developer.android.com/reference/kotlin/java/util/stream/Collectors and https://developer.android.com/sdk/api_diff/33/changes/java.util.stream.Collectors
- `java.net.URLEncoder.encode(String, Charset)` / `URLDecoder.decode(String, Charset)` also exist on Android only from API 33+; NewPipeExtractor's `Utils.encodeUrlUtf8` / `decodeUrlUtf8` call them (PLAN §1 bytecode scan). Related upstream issues: TeamNewPipe/NewPipe#11270 (`NoSuchMethodError: toUnmodifiableList`) and NewPipeExtractor#1534 (`URLDecoder.decode(String, Charset)` on Android 11/9).
- Without backporting, the call throws `java.lang.NoSuchMethodError` (an `Error`), which escapes `catch (Exception)` and kills the process. The baseline tablet (Android 16 / API 36) has these methods natively, so it does **not** crash — confirmed in QA-BASELINE Task A.

### 3.2 Correct artifact, version, AGP compatibility

- NewPipeExtractor README: "To use NewPipe Extractor in Android projects with a `minSdk` below 33, core library desugaring with the `desugar_jdk_libs_nio` artifact is required."
- `desugar_jdk_libs_nio` is the variant that adds `java.nio` desugaring; plain `desugar_jdk_libs` does **not** cover `java.nio` (CHANGELOG 2.0.0: https://github.com/google/desugar_jdk_libs/blob/master/CHANGELOG.md). Real-world confirmation: spotube PR #3132 (merged 2026-11-03) switched plain → `_nio` for exactly this NewPipeExtractor crash and verified `desugar_jdk_libs_nio:2.1.5` resolves from Google Maven (runtime jar same, configuration jar larger).
- Compatibility: CHANGELOG 2.1.0 says **AGP 8.0.0 or later**; 2.1.5 is from 2025-02-14; 2.2.0 (2026-12-16, yesterday) requires compile API 37/36.1 — **do not use 2.2.0** on this project (`compileSdk = 36`). Repo AGP is 8.9.2 (Gradle 8.11.1), which satisfies ≥ 8.0.0. Google's Navigation SDK table pairs `desugar_jdk_libs_nio:2.1.5` with AGP 8.13.2 / Gradle 8.13 and `2.0.3` with AGP 8.10.0 / Gradle 8.11.1 (https://developers.google.com/.../navigation/android-sdk/android-studio-setup). So 2.1.5 is the right first choice on AGP 8.9.2; if the build fails on 8.9.2, fall back to `2.0.3` (known good with Gradle 8.11.1). The spotube PR states "2.1.x needs AGP >= 8.8.0" in its PR text while the changelog says 8.0.0 — the 8.9.2 build itself is the decisive check.
- License: `desugar_jdk_libs` is **GPL v2 with the Classpath Exception** (repo LICENSE + ADDITIONAL_LICENSE_INFO; Maven lists GPL 2.0; "not an official Google product"). The Classpath Exception permits linking with independent modules under any license; keep the license notice when redistributing. Tradeoff: APK grows (runtime jar ~5.8 MB per Maven, though R8/minify trims unused parts — and `isMinifyEnabled = false` today, so expect measurable APK growth in debug/release), plus D8 rewriting work at build time.

### 3.3 Kotlin DSL (as now applied in `android/app/build.gradle.kts`)

```kotlin
android {
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true   // line 37
    }
}
dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")   // line 77
}
```

Verification after build: pull the APK and scan the dex — expect `j$/` desugared classes (e.g. `j$/util/stream/Collectors`, `j$/net/URLEncoder`/`j$/net/URLDecoder`) and references rewritten away from the raw API-33 methods. Scripts already in temp: `scan_dex.py` / `scan2.py` / `scan3.py`. Note: desugaring only rewrites call sites in the app's own dex, which includes NewPipeExtractor classes packaged into the APK. The tablet (API 36) will keep using platform methods at runtime; real proof is the A11 phone.

### 3.4 Rhino 1.8.1 / NewPipeExtractor caveats on Android

- NewPipeExtractor v0.27.1 depends on Mozilla Rhino 1.8.1 (plus `rhino-engine`). `org.mozilla:rhino-engine` pulls `javax.script` (absent on Android) and is not used by the extractor; excluding it (`build.gradle.kts:74`) is safe and reduces the dex — keep it.
- Rhino's optimizer generates JVM bytecode through `org.mozilla.classfile.ClassFileWriter` (ASM-like) and on the JVM path touches `java.lang.invoke`/`jdk.dynalink`. Android has no `jdk.dynalink` and its `java.lang.invoke` is not a full JDK implementation, so interpreter-only mode (optimization level -1) is the Android-safe path: NewPipe app ships ProGuard keeps for `org.mozilla.javascript.**`, `org.mozilla.classfile.ClassFileWriter`, `jdk.dynalink.**`; NewPipeExtractor's own README says Android needs desugaring for minSdk < 33. NewPipeExtractor never calls `setOptimizationLevel`/`optimizer.*` itself.
- With `isMinifyEnabled = false` those keep rules are not needed. If a release build is ever minified, add a `proguard-rules.pro` keep block for NewPipeExtractor/Rhino; otherwise R8 could strip reflective entry points and cause a runtime `ClassNotFoundException`/`NoClassDefFoundError`.
- The JVM repro in PLAN §1 already proved the extractor (with Rhino 1.8.1) resolves a normal YouTube URL on desktop. If the A11 phone still fails after desugaring with an `Error` mentioning `dynalink`/`invoke`/`ClassFileWriter`, the fallback is Rhino 1.7.15 (the version NewPipe used on Android for years) or pinning optimization off — do **not** do this preemptively; re-measure via logcat (`-s AdFreeResolver AndroidRuntime`). `catch (Throwable)` now turns any such `Error` into a visible failure message instead of a crash.

### 3.5 Source URLs

- https://developer.android.com/reference/kotlin/java/util/stream/Collectors
- https://developer.android.com/sdk/api_diff/33/changes/java.util.stream.Collectors
- https://github.com/google/desugar_jdk_libs/blob/master/CHANGELOG.md
- https://github.com/google/desugar_jdk_libs/blob/master/LICENSE
- https://developer.android.com/build/jdks (core library desugaring setup)
- https://github.com/team-spotube/spotube/pull/3132
- https://github.com/TeamNewPipe/NewPipeExtractor (README: Android minSdk < 33 requires `desugar_jdk_libs_nio`)
- https://github.com/TeamNewPipe/NewPipe/issues/11270 (desugaring fix in NewPipe)
- https://github.com/TeamNewPipe/NewPipeExtractor/issues/1534
- https://manuals.plus/ae/1005005732205221 (VODOOL replacement manual, CT-90326/CT-90380/CT-90336/CT-90351/RM-L890)
- https://mandisremotes.com/en/1039106/Toshiba-CT-90326-75014827-layout.html (CT-90326 key map)
- https://mvnrepository.com/artifact/com.android.tools/desugar_jdk_libs_nio/2.1.5
