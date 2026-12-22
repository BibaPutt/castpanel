# Development and testing

This page covers the local checks, the Pi deploy/setup helpers and the test harness. Everything here is run from a checkout of this repository.

## Repository layout at a glance

| Path | What to know |
| --- | --- |
| `android/` | Gradle project. `./gradlew` wrapper is committed. `local.properties` is machine-specific and ignored. |
| `pi/` | Receiver files that get installed to `/home/cast/castpanel` on the Pi. See [pi/README.md](../pi/README.md). |
| `tests/` | Python unit tests (`remote_cec_test.py`, `test_iptv.py`), Pi deploy/setup scripts, live probing scripts and `tests/e2e/` (device test harness). |
| `docs/` | User guides (this set), screenshots and dated engineering notes. |
| `third_party/NOTICE.md` | Pattern references, linked dependencies, license notes. |

## 1. Python checks (no Pi or phone needed)

Run from the repository root with Python 3:

```bash
python -m unittest tests.remote_cec_test tests.test_iptv
```

Current result at the time of writing: **39 tests, OK** (about 16 seconds). These cover the CEC/remote dispatcher helpers and the IPTV catalogue/M3U/HLS ranking logic. They import receiver modules with mocks and do not need network access or a running Pi.

Useful individual runs:

```bash
python -m unittest tests.test_iptv
python -m unittest tests.remote_cec_test
```

The Pi deploy/setup and probe scripts import `paramiko` on the computer; the live probe scripts also use `websockets`. Install them in your normal Python environment when you use those scripts (`python -m pip install paramiko websockets`). The receiver on the Pi itself does not need them.

## 2. Android checks

From `android/`:

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
```

- `testDebugUnitTest` runs the JVM unit tests (for example `LinkStreamPickerTest` for the link/quality picker).
- `assembleDebug` produces `app/build/outputs/apk/debug/app-debug.apk`.
- `lintDebug` runs Android lint.

Install the debug APK on a connected device:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### Keystore gotcha

Debug APKs are signed with the debug keystore under the active Android user home. If an APK built in one environment will not install over an installed app (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`), the two builds used different debug keys. Build with the same `ANDROID_USER_HOME` / Android config that signed the installed app, or uninstall the old app (which wipes stored pairing tokens). Verify the signer with:

```bash
apksigner verify --print-certs app/build/outputs/apk/debug/app-debug.apk
```

## 3. Full test runners

`tests/run_all.ps1` (Windows) and `tests/run_all.sh` (POSIX shell) wrap the fast suite:

1. Gradle unit tests + debug assemble + lint;
2. install the APK with `adb install -r`;
3. `adb forward tcp:8790 tcp:8790` (the app's loopback test API);
4. run `tests/e2e/test_p0_e2e.py` against the phone/emulator.

Options on `run_all.ps1`: `-T21` (lock test), `-Soak` (soak run; `CASTPANEL_SOAK_SEC`, default 7200), `-Emulator` (headless API 29/26 AVD smokes), `-Quick` (harness quick mode), `-Serial`.

Notes:

- These runners reference the author's local JDK / Android SDK paths and expect a connected device or emulator; adjust paths for your machine.
- The e2e harness needs a real Android device or a booted emulator and can take minutes. It is not required for documentation-only changes.
- Unit tests (Python and Gradle) are the fast, portable check.

## 4. Pi deploy and setup helpers

All of these connect over SSH (Paramiko) using the Pi account password, and run remote sudo through a PTY. **Pass your own host/user/password.** The scripts' built-in defaults are the author's old LAN values (`192.168.1.17`, user `cast`, password `cast`) and must not be reused on a real network.

### Deploy `receiverd.py` + `iptv.py`

```bash
python tests/deploy_pi_receiver.py --host <pi-ip> --user cast --password '<password>' --restart
```

What it does:

- uploads `pi/receiverd.py` and `pi/iptv.py` to `/home/cast/castpanel/`;
- keeps timestamped `.bak-*` copies of the previous files;
- runs `python3 -m py_compile` on both;
- with `--restart`, restarts `castpanel-receiver.service` and checks it is active.

It does **not** update the mpv unit or `castpanel-stats.lua`; install those manually when they change (see [setup guide, section 11](SETUP-RASPBERRY-PI.md#11-updating-the-receiver)).

### Install privileged helpers

```bash
python tests/setup_pi_system_actions.py --host <pi-ip> --user cast --password '<password>'
python tests/setup_pi_bluetooth_service.py --host <pi-ip> --user cast --password '<password>'
```

- `setup_pi_system_actions.py` installs `/usr/local/sbin/castpanel-clean-memory`, `castpanel-reboot`, `castpanel-poweroff` and the `/etc/sudoers.d/castpanel` drop-in.
- `setup_pi_bluetooth_service.py` installs `/usr/local/sbin/castpanel-bt` and the combined sudoers drop-in, validates it with `visudo -cf`, and disables `bluealsa-aplay.service`.
- Both are idempotent. See [setup step 7](SETUP-RASPBERRY-PI.md#7-install-the-privileged-helpers-optional-but-recommended) for the manual equivalent.

### Other scripts in `tests/`

`phase0_enable_pi_bluetooth.py`, `phase1_*`, `phase4_pi_reboot_check.py`, `pi_live_probe.py`, `pi_mpv_stats.py`, `pi_bt_admin.py`, `profile_memory.py`, `mpv_ambient_memory_experiment.py`, `test_p0_ambient_live.py` are one-off probes/experiments from the project's tuning history. They are kept as reference and expect a real Pi and specific historical state; read the script before running it.

## 5. Verifying a Pi deployment manually

After deploying, from the Pi (or via SSH):

```bash
systemctl show castpanel-mpv -p ActiveState -p SubState -p NRestarts
systemctl show castpanel-receiver -p ActiveState -p SubState -p NRestarts
curl -s http://127.0.0.1:8787/health
journalctl -u castpanel-receiver -n 30 --no-pager
```

And from the LAN:

```bash
curl -s http://<pi-ip>:8787/health
```

The `health` payload's `ok: true` plus both services `active` with `NRestarts=0` is the normal baseline. The TV should be on the idle card (or ambient slideshow if enabled).

To test the WebSocket control path directly from the Pi, a minimal script can read `/home/cast/castpanel/token.txt`, connect to `ws://127.0.0.1:8787/control`, send `{"type":"hello","token":...}` and wait for `welcome`, then send a `session.command` such as `{"type":"session.command","action":"stats","stats":false}` and expect a `command.ack`. Treat this as a debugging aid, not a stable public API; the phone app is the reference client.

## 6. Housekeeping

- Read-only engineering notes in the repo root (`OWNER-LOG.md`, `STATUS-REPORT-2026-12-14.md`, `PROGRESS-FOR-REVIEW-2026-12-15.md`, `WH021-REPORT-2026-12-15.md`, `LIVE-TV-REPORT-2026-12-17.md`, `S-CR0-EVIDENCE-2026-12-14.md`) and the dated `docs/*-2026-*` folders are historical records. They are intentionally left in place; the README and this guide set describe the current state where they differ (for example, the old README's "Milestone 1 only" status is obsolete).
- `.gitignore` excludes builds, `.venv`, `__pycache__`, local session dumps and the original planning folder. Keep APKs, keystores, `local.properties` and real credentials out of git.
- Never commit edited copies of `third_party/NOTICE.md` obligations away: if you add a new pattern reference or dependency, record its license there. The Android app's GPL-3.0 license (matching NewPipeExtractor) is in [`LICENSE`](../LICENSE).
- When changing the mpv unit or `castpanel-stats.lua`, reinstall them into `/etc/systemd/system/` and `/opt/castpanel/` on the Pi, then `systemctl daemon-reload` and restart the player. `deploy_pi_receiver.py` only deploys the two Python files.
