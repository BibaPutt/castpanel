#!/usr/bin/env python3
"""Unit tests for the CEC remote whitelist and Pi power-off helper wiring."""
import os
import sys
import threading
import time
import unittest
from types import SimpleNamespace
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


class LiveManualFailureTests(unittest.TestCase):
    def _state(self, **over):
        base = dict(
            session_gen=3, link_active=True, link_kind="live",
            screen="live", phase=receiverd.PHASE_PLAYBACK_STARTING,
            watch_started=True, live_source_name="720p",
            live_stream_idx=0,
            live_streams=[{"url": "http://bad", "quality": "720p"}],
            live_urls_left=[], live_attempts=0, live_auto=False,
            live_error=None, live_error_message="", live_watch_token=0,
            live_codec_warning="", live_channel_id="c1", link_title="Channel",
        )
        base.update(over)
        return SimpleNamespace(**base)

    def test_fail_soft_keeps_live_session_and_sources(self):
        st = self._state(session_gen=3, live_auto=False)
        with mock.patch.object(receiverd, "STATE", st), \
                mock.patch.object(receiverd, "_mpv_cmd") as mpv, \
                mock.patch.object(receiverd, "show_osd_text"), \
                mock.patch.object(receiverd, "to_idle") as idle, \
                mock.patch.object(receiverd, "_send_iptv_state") as send:
            res = receiverd._live_fail_soft(
                3, "Channel", "no_stream_worked", "Pick another source.")
        self.assertFalse(res)
        self.assertTrue(st.link_active)
        self.assertEqual(st.link_kind, "live")
        self.assertEqual(st.screen, "live")
        self.assertEqual(st.phase, receiverd.PHASE_ERROR)
        self.assertEqual(st.live_error, "no_stream_worked")
        self.assertEqual(st.live_error_message, "Pick another source.")
        mpv.assert_called_once_with("stop")
        idle.assert_not_called()
        self.assertEqual(send.call_args[0][0], "error")
        self.assertEqual(send.call_args.kwargs["message"],
                         "Pick another source.")

    def test_select_bumps_generation_clears_error_and_starts_recover(self):
        st = self._state(
            session_gen=7, phase=receiverd.PHASE_ERROR,
            live_error="stream_lost", live_error_message="failed",
            live_streams=[{"url": "http://a"}, {"url": "http://b"}],
            live_stream_idx=0, live_auto=False)
        started = []

        class FakeThread:
            def __init__(self, target=None, args=(), **kw):
                self.target, self.args = target, args

            def start(self):
                started.append(self)

        with mock.patch.object(receiverd, "STATE", st), \
                mock.patch.object(receiverd.threading, "Thread", FakeThread), \
                mock.patch.object(receiverd, "_live_recover") as recover:
            res = receiverd._select_live_source(1)
            self.assertTrue(res["ok"])
            self.assertEqual(len(started), 1)
            started[0].target(*started[0].args)
        self.assertEqual(st.session_gen, 8)
        self.assertEqual(st.live_stream_idx, 1)
        self.assertFalse(st.live_auto)
        self.assertIsNone(st.live_error)
        self.assertEqual(st.live_error_message, "")
        recover.assert_called_once_with(8, "Channel")

    def test_manual_recover_failure_soft_fails_not_idle(self):
        st = self._state(
            session_gen=4, live_auto=False, live_stream_idx=1,
            live_streams=[{"url": "http://a"}, {"url": "http://bad"}])
        with mock.patch.object(receiverd, "STATE", st), \
                mock.patch.object(receiverd, "_expand_live_stream",
                                  return_value=[{"url": "http://bad",
                                                 "label": "720p"}]), \
                mock.patch.object(receiverd, "_live_try_attempt",
                                  return_value=(False, "timeout")), \
                mock.patch.object(receiverd, "_send_iptv_state"), \
                mock.patch.object(receiverd, "to_idle") as idle, \
                mock.patch.object(receiverd, "_live_fail_soft") as fail:
            res = receiverd._live_recover(4, "Channel")
        self.assertFalse(res)
        idle.assert_not_called()
        fail.assert_called_once()
        self.assertEqual(fail.call_args[0][2], "stream_lost")
        self.assertIn("Pick another source", fail.call_args[0][3])

    def test_manual_watcher_dead_soft_fails_not_idle(self):
        st = self._state(session_gen=5, live_auto=False, live_watch_token=2)
        with mock.patch.object(receiverd, "STATE", st), \
                mock.patch.object(receiverd.time, "sleep"), \
                mock.patch.object(receiverd, "_link_time_pos",
                                  return_value=None), \
                mock.patch.object(receiverd, "_mpv_get",
                                  side_effect=lambda k: k == "eof-reached"), \
                mock.patch.object(receiverd, "_live_fail_soft") as fail, \
                mock.patch.object(receiverd, "to_idle") as idle:
            receiverd._live_watcher(5, "Channel", 2)
        idle.assert_not_called()
        fail.assert_called_once()
        self.assertEqual(fail.call_args[0][2], "stream_lost")


class MediaTrackTests(unittest.TestCase):
    TRACKS = [
        {"id": 1, "type": "video", "selected": True},
        {"id": 1, "type": "audio", "title": "Original", "lang": "hi",
         "codec": "aac", "channels": 2, "selected": True, "default": True},
        {"id": 2, "type": "audio", "title": "", "lang": "en",
         "codec": "aac", "channels": 6, "selected": False},
        {"id": 1, "type": "sub", "title": "English", "lang": "en",
         "codec": "subrip", "selected": False},
        {"id": 2, "type": "sub", "title": "Hindi", "lang": "hi",
         "codec": "subrip", "selected": True},
        {"id": 3, "type": "sub", "external": True,
         "external-filename": "/tmp/nowplaying.ass", "selected": False},
    ]

    def test_payload_lists_all_tracks_with_language_labels_and_filters_internal(self):
        with mock.patch.object(receiverd, "_mpv_get",
                               side_effect=lambda k: self.TRACKS
                               if k == "track-list" else None):
            tr = receiverd._media_track_payload()
        self.assertEqual(tr["sid"], 2)
        self.assertEqual(tr["aid"], 1)
        self.assertEqual([t["id"] for t in tr["subtitles"]], [1, 2])
        self.assertEqual([t["id"] for t in tr["audio"]], [1, 2])
        self.assertEqual(tr["audio"][0]["label"], "Original (Hindi)")
        self.assertEqual(tr["audio"][1]["label"], "English")
        self.assertEqual(tr["subtitles"][0]["label"], "English")

    def test_default_english_audio_selects_english_track(self):
        tr = {"sid": None, "aid": 1, "subtitles": [],
              "audio": [{"id": 1, "lang": "hi", "title": ""},
                        {"id": 2, "lang": "en", "title": "English"}]}
        with mock.patch.object(receiverd, "_media_track_payload", return_value=tr), \
                mock.patch.object(receiverd, "_mpv_cmd") as mpv:
            pick = receiverd._apply_default_english_audio()
        self.assertEqual(pick, 2)
        mpv.assert_called_once_with("set_property", "aid", 2)

    def test_default_english_audio_keeps_existing_choice_if_already_english(self):
        tr = {"sid": None, "aid": 2, "subtitles": [],
              "audio": [{"id": 1, "lang": "hi", "title": ""},
                        {"id": 2, "lang": "en", "title": ""}]}
        with mock.patch.object(receiverd, "_media_track_payload", return_value=tr), \
                mock.patch.object(receiverd, "_mpv_cmd") as mpv:
            pick = receiverd._apply_default_english_audio()
        self.assertEqual(pick, 2)
        mpv.assert_not_called()

    def test_stats_overlay_command_is_gated_by_owner_preference(self):
        st = SimpleNamespace(video_stats=False)
        with mock.patch.object(receiverd, "STATE", st), \
                mock.patch.object(receiverd, "_mpv_cmd") as mpv:
            receiverd._stats_cmd(True)
            st.video_stats = True
            receiverd._stats_cmd(True)
            receiverd._stats_cmd(False)
        self.assertEqual(
            [c.args for c in mpv.call_args_list],
            [("script-binding", "castpanel-stats-off"),
             ("script-binding", "castpanel-stats-on"),
             ("script-binding", "castpanel-stats-off")],
        )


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
