#!/usr/bin/env python3
"""Unit tests for the CEC remote whitelist and Pi power-off helper wiring."""
import os
import sys
import threading
import time
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "pi"))
import receiverd  # noqa: E402


EXPECTED = {
    "input_select": "input-select",
    "select_av_input": "select-av-input-function",
    "up": "up",
    "down": "down",
    "left": "left",
    "right": "right",
    "select": "select",
    "enter": "enter",
    "exit": "back",
    "root_menu": "device-root-menu",
    "setup_menu": "device-setup-menu",
    "electronic_program_guide": "electronic-program-guide",
    "display_information": "display-information",
    "channel_up": "channel-up",
    "channel_down": "channel-down",
    "previous_channel": "previous-channel",
    "number_0": "number-0-or-number-10",
    "number_1": "number-1",
    "number_2": "number-2",
    "number_3": "number-3",
    "number_4": "number-4",
    "number_5": "number-5",
    "number_6": "number-6",
    "number_7": "number-7",
    "number_8": "number-8",
    "number_9": "number-9",
    "clear": "clear",
    "play": "play",
    "stop": "stop",
    "pause": "pause",
    "rewind": "rewind",
    "fast_forward": "fast-forward",
    "forward": "skip-forward",
    "backward": "skip-backward",
    "page_up": "page-up",
    "page_down": "page-down",
    "timer_programming": "timer-programming",
    "help": "help",
}


class CecWhitelistTests(unittest.TestCase):
    def test_whitelist_actions_and_cmds(self):
        for action, cmd in EXPECTED.items():
            self.assertEqual(receiverd.CEC_UI_CMDS.get(action), cmd, action)

    def test_non_volume_key_sends_press_and_release_one_call(self):
        calls = []

        def fake_run(args, timeout=5):
            calls.append(list(args))
            return 0, "Tx, Acknowledged"

        with mock.patch.object(receiverd, "_cec_run", side_effect=fake_run), \
                mock.patch.object(receiverd, "_mpv_cmd") as mpv:
            res = receiverd._cec_action("input_select")
        self.assertEqual(res, {"ok": True, "method": "cec", "cec": True})
        self.assertEqual(len(calls), 1)
        args = calls[0]
        self.assertIn("--user-control-pressed", args)
        self.assertIn("ui-cmd=input-select", args)
        self.assertIn("--user-control-released", args)
        self.assertEqual(
            args[args.index("--user-control-pressed") + 1],
            "ui-cmd=input-select")
        mpv.assert_not_called()

    def test_every_whitelisted_key_uses_its_ui_cmd(self):
        seen = {}

        def fake_run(args, timeout=5):
            seen["args"] = list(args)
            return 0, "ok"

        with mock.patch.object(receiverd, "_cec_run", side_effect=fake_run):
            for action, cmd in EXPECTED.items():
                seen.clear()
                res = receiverd._cec_action(action)
                self.assertTrue(res.get("ok"), action)
                self.assertIn("ui-cmd=" + cmd, seen["args"], action)
                self.assertIn("--user-control-released", seen["args"], action)

    def test_non_volume_nack_no_mpv_fallback(self):
        with mock.patch.object(receiverd, "_cec_run",
                               return_value=(0, "Tx, Not Acknowledged (4)")), \
                mock.patch.object(receiverd, "_mpv_cmd") as mpv:
            res = receiverd._cec_action("up")
        self.assertEqual(res, {"ok": False, "method": "none", "cec": False,
                               "message": "TV did not answer CEC"})
        mpv.assert_not_called()

    def test_non_volume_rc_nonzero_fails(self):
        with mock.patch.object(receiverd, "_cec_run",
                               return_value=(1, "cec unavailable")), \
                mock.patch.object(receiverd, "_mpv_cmd") as mpv:
            res = receiverd._cec_action("select")
        self.assertFalse(res["ok"])
        self.assertFalse(res["cec"])
        self.assertEqual(res["method"], "none")
        self.assertEqual(res["message"], "TV did not answer CEC")
        mpv.assert_not_called()

    def test_unknown_action(self):
        res = receiverd._cec_action("subtitles")
        self.assertEqual(res, {"ok": False, "error": "unknown_action",
                               "action": "subtitles"})

    def test_status_compatible(self):
        with mock.patch.object(receiverd, "_cec_available", return_value=True):
            res = receiverd._cec_action("status")
        self.assertTrue(res["available"])
        self.assertEqual(res["device"], receiverd.CEC_DEV)
        self.assertIn("note", res)


class CecVolumeRegressionTests(unittest.TestCase):
    def test_volume_up_queues_without_blocking_http(self):
        with mock.patch.object(receiverd, "_cec_available", return_value=True), \
                mock.patch.object(receiverd, "_cec_volume_enqueue") as enq:
            res = receiverd._cec_action("volume_up")
        self.assertEqual(res, {"ok": True, "method": "cec", "cec": True,
                               "queued": True})
        enq.assert_called_once_with(1)

    def test_volume_down_queues_without_blocking_http(self):
        with mock.patch.object(receiverd, "_cec_available", return_value=True), \
                mock.patch.object(receiverd, "_cec_volume_enqueue") as enq:
            res = receiverd._cec_action("volume_down")
        self.assertEqual(res, {"ok": True, "method": "cec", "cec": True,
                               "queued": True})
        enq.assert_called_once_with(-1)

    def test_volume_step_cec_press_only(self):
        seen = {}

        def fake_run(args, timeout=5):
            seen["args"] = list(args)
            return 0, "Tx, Acknowledged"

        with mock.patch.object(receiverd, "_cec_available", return_value=True), \
                mock.patch.object(receiverd, "_cec_run", side_effect=fake_run), \
                mock.patch.object(receiverd, "_mpv_cmd") as mpv:
            method = receiverd._cec_volume_step(1)
        self.assertEqual(method, "cec")
        self.assertIn("ui-cmd=volume-up", seen["args"])
        self.assertNotIn("--user-control-released", seen["args"])
        mpv.assert_not_called()

    def test_volume_step_fallback(self):
        with mock.patch.object(receiverd, "_cec_available", return_value=True), \
                mock.patch.object(receiverd, "_cec_run",
                                  return_value=(0, "Not Acknowledged")), \
                mock.patch.object(receiverd, "_mpv_cmd") as mpv:
            method = receiverd._cec_volume_step(-1)
        self.assertEqual(method, "mpv")
        mpv.assert_called_once_with("add", "volume", -5)



    def test_mute_fallback(self):
        with mock.patch.object(receiverd, "_cec_run",
                               return_value=(0, "Not Acknowledged")), \
                mock.patch.object(receiverd, "_mpv_cmd") as mpv:
            res = receiverd._cec_action("mute")
        self.assertEqual(res["method"], "mpv")
        mpv.assert_called_once_with("cycle", "mute")

    def test_tv_on_off_unchanged(self):
        with mock.patch.object(receiverd, "_cec_run",
                               return_value=(0, "ok")) as run:
            res = receiverd._cec_action("tv_on")
            self.assertTrue(res["ok"])
            self.assertIn("--image-view-on", run.call_args[0][0])
            res = receiverd._cec_action("tv_off")
            self.assertTrue(res["ok"])
            self.assertIn("--standby", run.call_args[0][0])


class CecLockTests(unittest.TestCase):
    def test_cec_run_serializes_invocations(self):
        active = []
        peak = [0]
        lock = threading.Lock()

        def fake_proc(cmd, capture_output=True, text=True, timeout=5):
            with lock:
                active.append(cmd)
                peak[0] = max(peak[0], len(active))
            time.sleep(0.15)
            with lock:
                active.pop()
            return mock.Mock(returncode=0, stdout="ok", stderr="")

        with mock.patch.object(receiverd, "_cec_available", return_value=True), \
                mock.patch.object(receiverd, "_cec_bin", return_value="cec-ctl"), \
                mock.patch.object(receiverd.subprocess, "run",
                                  side_effect=fake_proc):
            threads = [threading.Thread(target=receiverd._cec_run,
                                        args=(["--playback"],))
                       for _ in range(3)]
            for t in threads:
                t.start()
            for t in threads:
                t.join()
        self.assertEqual(peak[0], 1)


class SystemPoweroffTests(unittest.TestCase):
    def test_poweroff_runs_sudo_helper(self):
        with mock.patch.object(receiverd.subprocess, "run") as run:
            run.return_value = mock.Mock(returncode=0)
            receiverd._system_poweroff()
        args, kwargs = run.call_args
        self.assertEqual(args[0], ["sudo", "-n",
                                   "/usr/local/sbin/castpanel-poweroff"])
        self.assertEqual(kwargs.get("timeout"), 15)

    def test_poweroff_failure_logged_not_raised(self):
        with mock.patch.object(receiverd.subprocess, "run",
                               side_effect=OSError("boom")), \
                mock.patch.object(receiverd, "log") as log:
            receiverd._system_poweroff()
        log.assert_called_once()
        self.assertIn("poweroff helper failed", log.call_args[0][0])


if __name__ == "__main__":
    unittest.main()
