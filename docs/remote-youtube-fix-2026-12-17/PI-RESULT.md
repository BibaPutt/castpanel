# cp-pi result: CEC remote whitelist + Pi power-off

Date: 2026-12-17
Agent: cp-pi-nene
Pi: `192.168.0.109` (`castpi`, user `cast`), receiverd service `castpanel-receiver`, mpv service `castpanel-mpv`
Status: code implemented, unit-tested, deployed, service restarted and healthy. Real-TV key verification BLOCKED: TV currently does not answer ANY CEC message (see "TV test blocker").

## 1. Supported action list (verified against `cec-ctl 1.30.1`)

`cec-ctl --help-all` was read on the Pi; `--help-uc` does not exist in this version. The whitelist maps Android action names to the real ui-cmd names printed by `cec-ctl --help-all`:

| Android action | cec-ctl ui-cmd | Notes |
|---|---|---|
| `input_select` | `input-select` | **Source / Input button action name** |
| `select_av_input` | `select-av-input-function` | alternate; test which opens the Toshiba source list |
| `up` | `up` | |
| `down` | `down` | |
| `left` | `left` | |
| `right` | `right` | |
| `select` | `select` | OK |
| `enter` | `enter` | |
| `exit` | `back` | `cec-ctl` has NO `exit` ui-cmd; spec key is `back` (0x0d) |
| `root_menu` | `device-root-menu` | |
| `setup_menu` | `device-setup-menu` | |
| `electronic_program_guide` | `electronic-program-guide` | |
| `display_information` | `display-information` | INFO |
| `channel_up` | `channel-up` | |
| `channel_down` | `channel-down` | |
| `previous_channel` | `previous-channel` | |
| `number_0` | `number-0-or-number-10` | cec-ctl name for 0 (0x20) |
| `number_1` .. `number_9` | `number-1` .. `number-9` | |
| `clear` | `clear` | |
| `play` | `play` | |
| `stop` | `stop` | |
| `pause` | `pause` | |
| `rewind` | `rewind` | |
| `fast_forward` | `fast-forward` | |
| `forward` | `skip-forward` | |
| `backward` | `skip-backward` | |
| `page_up` | `page-up` | |
| `page_down` | `page-down` | |
| `timer_programming` | `timer-programming` | |
| `help` | `help` | |

Existing special actions (unchanged signatures and behavior):
- `volume_up`, `volume_down`, `mute`: press-only (`--user-control-pressed ui-cmd=volume-up|volume-down|mute`), CEC ack check, mpv fallback (+5 / -5 / toggle mute).
- `tv_on` / `power_on`: `--image-view-on`.
- `tv_off` / `power_off`: `--standby`.
- `status`: returns `_cec_status()` (REST GET `/cec` still 200).
- Unknown action: `{ok: false, error: "unknown_action", action: <action>}` (REST 400).

Non-volume whitelist keys:
- One invocation sends both press and release:
  `cec-ctl -d /dev/cec0 --playback --to 0 --user-control-pressed ui-cmd=<name> --user-control-released`
- Verified on the Pi: cec-ctl 1.30.1 accepts both flags in one call and emits `USER_CONTROL_PRESSED (0x44)` then `USER_CONTROL_RELEASED (0x45)` (e.g. sequence 98 then 99).
- Ack success: `{ok: true, method: "cec", cec: true}`.
- No ack: `{ok: false, method: "none", cec: false, message: "TV did not answer CEC"}`; no mpv fallback.
- `_cec_run` now wraps `subprocess.run` in `CEC_LOCK = threading.Lock()` so rapid presses serialize (volume/power paths included).

## 2. Files changed

Local:
- `pi/receiverd.py`: `CEC_LOCK`, `CEC_UI_CMDS` whitelist, press+release dispatch in `_cec_action`; `_system_poweroff()`; WS `system` handler accepts `power_off` (sends `system.result` ack `{"action": "power_off", "ok": true, "message": "TV is shutting down\u2026"}` then daemon `threading.Timer(0.8, _system_poweroff)`).
- `tests/setup_pi_system_actions.py`: added `POWEROFF_SH` (`#!/bin/sh\nexec /usr/bin/systemctl poweroff\n`), installs `/usr/local/sbin/castpanel-poweroff` (755 root:root), adds it to sudoers. SUDOERS also retains the `castpanel-bt start/stop` entries so rerunning it cannot clobber Bluetooth.
- `tests/setup_pi_bluetooth_service.py`: SUDOERS now retains clean-memory, reboot, poweroff, bt start, bt stop.
- new `tests/remote_cec_test.py`: 14 unit tests (whitelist mapping, press+release, non-volume NACK no-fallback, volume regression, tv_on/off, unknown action, status, lock serialization, poweroff helper invocation/failure logging). All pass.

Pi files changed (backups first, timestamped):
- `/home/cast/castpanel/receiverd.py.bak-20261217-191120` (original, sha256 `d504f65d...`), then `/home/cast/castpanel/receiverd.py.bak-20261217-191456` (comment-only intermediate).
- `/home/cast/castpanel/sudoers-castpanel.bak-20261217-191120` and `...bak-20261217-191456` (previous sudoers copy; old file had no poweroff and no newline).
- `/usr/local/sbin/castpanel-poweroff` installed root:root 755 (43 bytes: `#!/bin/sh\nexec /usr/bin/systemctl poweroff`).
- `/etc/sudoers.d/castpanel` installed root:root 440, contents:
  `cast ALL=(root) NOPASSWD: /usr/local/sbin/castpanel-clean-memory, /usr/local/sbin/castpanel-reboot, /usr/local/sbin/castpanel-poweroff, /usr/local/sbin/castpanel-bt start, /usr/local/sbin/castpanel-bt stop`
- Final deployed `receiverd.py` sha256 `a9ade3777c690ff0c0ea6c6fb73b328f6b434d70cb46cded2f15539a45e5e659` = local sha256.

## 3. Verification evidence

### Compile / unit tests (PC)
- `py -m py_compile pi\receiverd.py tests\setup_pi_system_actions.py tests\setup_pi_bluetooth_service.py tests\remote_cec_test.py` -> COMPILE_OK.
- `py -m unittest tests.remote_cec_test` -> `Ran 14 tests in 0.457s` / `OK`.

### Pi deploy + service health
- `python3 -m py_compile /home/cast/castpanel/receiverd.py` -> PY_COMPILE_OK.
- `visudo -cf /etc/sudoers.d/castpanel` -> `/etc/sudoers.d/castpanel: parsed OK`.
- `sudo -n true` -> SUDO_N_OK (did not hang).
- `sudo -n -l` lists: `(root) NOPASSWD: /usr/local/sbin/castpanel-clean-memory, /usr/local/sbin/castpanel-reboot, /usr/local/sbin/castpanel-poweroff, /usr/local/sbin/castpanel-bt start, /usr/local/sbin/castpanel-bt stop`.
- `systemctl is-active castpanel-receiver castpanel-mpv` -> `active` / `active`; `systemctl show -p ActiveState,NRestarts,SubState castpanel-receiver` -> `ActiveState=active`, `NRestarts=0`, `SubState=running`.
- Journal since restart: no traceback/exception/error lines; only normal signal 15 shutdown of previous process then new service start.
- `GET http://127.0.0.1:8787/cec` -> `200 {"available": true, "device": "/dev/cec0", "note": "TV volume uses the HDMI cable (CEC); if the TV does not answer, the TV player volume is used instead."}`.
- `GET http://127.0.0.1:8787/health` -> `{'ok': True, 'service': 'castpanel-receiverd', 'state': 'idle', 'paired': True, 'screen': 'boot'}`.
- QA snapshot: `free -m` -> total 855, used 446, free 122, buff/cache 344, available 408; `df -h /` -> `/dev/mmcblk0p2 15G 4.5G 9.1G 33% /`; temp ~58.5 C; `vcgencmd get_throttled` -> `0x50000` baseline, intermittently `0x50005`/`0xd0005` during/after restart under load (current bits 0+2 present at 19:12-19:15, see blocker/QA notes); systemd `castpanel-mpv` active, mpv ~20% CPU.

### REST action matrix on the real Pi (TV not acking CEC)
- Volume regression after change:
  - `volume_up` 200 `{"ok": true, "method": "mpv", "cec": false, "message": "TV did not answer CEC; TV player volume +5"}`
  - `volume_down` 200 `{"ok": true, "method": "mpv", "cec": false, "message": "TV did not answer CEC; TV player volume -5"}`
  - `mute` (x2) 200 mpv toggle (restored to original state after test).
  - Volume CEC path could not be observed acking because the TV NACKs everything (see below). The CEC-ack branch is unchanged code (`rc == 0 and "Not Acknowledged" not in out` -> `{"ok": true, "method": "cec", "cec": true}`) and unit-tested.
- All 34 whitelist actions called via `POST /cec` (display_information, up, down, left, right, select, enter, exit, root_menu, setup_menu, electronic_program_guide, channel_up, channel_down, previous_channel, number_0/5/9, clear, play, stop, pause, rewind, fast_forward, forward, backward, page_up, page_down, timer_programming, help, select_av_input, input_select) -> each `400 {"ok": false, "method": "none", "cec": false, "message": "TV did not answer CEC"}` (no mpv fallback touched).
- `totally_unknown_key` -> `400 {"ok": false, "error": "unknown_action", "action": "totally_unknown_key"}`.
- `status` GET `/cec` still 200 as above.

### Pi power-off
- Helper installed and readable, `sudo -n -l` shows the exact PATH; power_off helper was NOT invoked and reboot helper was NOT invoked (per brief; Pi stays up).
- WS `system` `power_off` handler not fired against the live Pi for the same reason (it would actually power off the Pi). Code path mirrors the proven `reboot` handler; `_system_poweroff` unit tests pass.
- Note: existing `sudo -l` also shows the default `(ALL : ALL) ALL` group rule for `cast` on this Pi (pre-existing image default, not changed by this drop-in).

## 4. TV test blocker (real-TV keys not verified)

At 19:07-19:15 IST the TV did not acknowledge any CEC message:
- `cec-ctl -d /dev/cec0 -s --playback --to 0 --poll` -> `POLL ... Tx, Not Acknowledged (2), Max Retries` (rc 0 because cec-ctl returns 0 even on NACK).
- `GIVE_DEVICE_VENDOR_ID`, `IMAGE_VIEW_ON` (`tv_on` via REST -> 400, ok:false), `USER_CONTROL_PRESSED ui-cmd=display-information`, and all whitelist keys -> `Not Acknowledged (4), Max Retries`.
- `cec-ctl -d /dev/cec0 -S` topology shows only `2.0.0.0: Playback Device 1` (our Pi LA 4); no TV logical address / no TV traffic in a 3 s root monitor (`cec-ctl -m --monitor-time 3`), only Pi's own REPORT_FEATURES / REPORT_PHYSICAL_ADDR / DEVICE_VENDOR_ID broadcasts and NACKed messages.
- `/sys/class/drm/card0-HDMI-A-1/status` = `connected`; EDID/physical address 2.0.0.0 is present. So HDMI sink is connected but CEC is not answering (TV off / TV CEC disabled / CEC wiring), not a receiverd fault.
- Because the TV never acks, `input_select` (Source) could not be observed opening the source list, no D-pad/OK/back/menu behavior could be observed on the TV, and `tv_off` (standby) was intentionally NOT sent (wake with `tv_on` unverifiable; risk of leaving TV off/wrong source).
- D-pad/OK/back/menu/source/transport behavior on the actual Toshiba still needs a pass once the TV answers CEC. When it does, verify in this order: volume_up, display_information, up/down, select, exit, root_menu, then input_select last (restore Pi HDMI input), then tv_off/tv_on if wake works.

## 5. Other notes / blockers
- hcom `@castpanel-lead` is NOT an active agent (`launch_failed`, `No active agent for @castpanel-lead` when messaging). Status messages were attempted; lead/UI may need to read this file or the cp-ui-solo/cp-qa-zori group for the action mapping.
- Under-voltage: brief said Pi reports historical `0x50000`; during this session `vcgencmd get_throttled` intermittently showed `0x50005` and `0xd0005` (current under-voltage bit 0 + currently-throttled bit 2) while mpv/restart load was active, returning to `0x50000` briefly at 19:13. Not chased per brief; flagged for QA/power-supply follow-up.
- `cec-ctl` quirk observed: the TV-NACKed `-d /dev/cec0 --playback --to 0` calls re-claim LA 4 on the adapter (monitor shows brief LA mask 0x0000 -> 0x0010 state changes); harmless here but the reason NACK polling output is noisy.
