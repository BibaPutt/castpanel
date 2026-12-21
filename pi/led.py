"""Isolated LED (3-channel RGB backlight) driver for CastPanel receiver.

Owns GPIO/PWM for the low-side transistor switches. receiverd.py imports
this module and serves /led on the existing HTTP port. One controller
instance serialises all output writes.
"""
import json
import math
import os
import threading
import time

DEFAULT_PINS = {"red": 17, "green": 27, "blue": 22}
VALID_CHANNELS = ("red", "green", "blue")
VALID_MODES = ("manual", "ambient", "sound")
PWM_FREQ = 1000
PERSIST_DIR = "/var/lib/castpanel"
PERSIST_FILE = os.path.join(PERSIST_DIR, "led.json")
FALLBACK_DIR = os.path.expanduser("~/castpanel")
FALLBACK_FILE = os.path.join(FALLBACK_DIR, "led.json")


def _persist_path():
    try:
        os.makedirs(PERSIST_DIR, exist_ok=True)
        test = os.path.join(PERSIST_DIR, ".w")
        with open(test, "w") as f:
            f.write("x")
        os.unlink(test)
        return PERSIST_FILE
    except Exception:
        os.makedirs(FALLBACK_DIR, exist_ok=True)
        return FALLBACK_FILE


class _Backend:
    driver_ok = False
    def setup(self, pins): raise NotImplementedError
    def set_duty(self, pin, duty): raise NotImplementedError
    def cleanup(self): pass


class _RPiGPIOBackend(_Backend):
    def setup(self, pins):
        import RPi.GPIO as GPIO
        self.GPIO = GPIO
        GPIO.setmode(GPIO.BCM)
        try:
            GPIO.setwarnings(False)
        except Exception:
            pass
        for p in pins.values():
            GPIO.setup(p, GPIO.OUT, initial=GPIO.LOW)
        self.pwms = {}
        for ch, p in pins.items():
            pwm = GPIO.PWM(p, PWM_FREQ)
            pwm.start(0)
            self.pwms[p] = pwm
        self.driver_ok = True

    def set_duty(self, pin, duty):
        if pin in self.pwms:
            self.pwms[pin].ChangeDutyCycle(max(0.0, min(100.0, float(duty))))

    def cleanup(self):
        try:
            for pwm in self.pwms.values():
                pwm.stop()
        except Exception:
            pass
        try:
            self.GPIO.cleanup()
        except Exception:
            pass


class _LgpioBackend(_Backend):
    def setup(self, pins):
        import lgpio
        self.lgpio = lgpio
        # try common chips
        chip = None
        for c in (0, 4):
            try:
                chip = lgpio.gpiochip_open(c)
                break
            except Exception:
                chip = None
        if chip is None:
            raise RuntimeError("no gpiochip")
        self.chip = chip
        for p in pins.values():
            lgpio.gpio_claim_output(chip, p, 0)
        self.pins = dict(pins)
        self.driver_ok = True

    def set_duty(self, pin, duty):
        try:
            self.lgpio.tx_pwm(self.chip, pin, PWM_FREQ, float(duty))
        except Exception:
            pass

    def cleanup(self):
        try:
            self.lgpio.gpiochip_close(self.chip)
        except Exception:
            pass


def _make_backend():
    for cls in (_RPiGPIOBackend, _LgpioBackend):
        try:
            b = cls()
            return b
        except Exception:
            continue
    return None


class LedController:
    def __init__(self):
        self._lock = threading.RLock()
        self.pins = dict(DEFAULT_PINS)
        self.enabled = False
        self.mode = "manual"
        self.channels = ["red", "green", "blue"]
        self.brightness = 30
        self.speed = 50
        self.sensitivity = 50
        self.colorR = 100
        self.colorG = 100
        self.colorB = 100
        self.driver_ok = False
        self.sound_active = False
        self.running = False
        self.last_error = None
        self.last_audio_ts = 0.0
        self.last_audio_level = 0.0
        self._backend = None
        self._ambient_thread = None
        self._stop = threading.Event()
        self._load()
        self._init_driver()

    def _init_driver(self):
        with self._lock:
            # fail closed first
            self._all_off_hw()
            backend = _make_backend()
            if backend is None:
                self.driver_ok = False
                self.last_error = "no GPIO backend available"
                self._backend = None
                return
            try:
                backend.setup(self.pins)
                self._backend = backend
                self.driver_ok = bool(getattr(backend, "driver_ok", True))
            except Exception as e:
                self.driver_ok = False
                self.last_error = "gpio init failed: %s" % e
                self._backend = None
            # apply current state (safe off)
            self._apply_outputs()

    def _all_off_hw(self):
        # best effort
        pass

    def _load(self):
        path = _persist_path()
        try:
            with open(path) as f:
                d = json.load(f)
        except Exception:
            return
        self.pins = {k: int(d.get("pins", {}).get(k, DEFAULT_PINS[k])) for k in DEFAULT_PINS}
        self.enabled = bool(d.get("enabled", False))
        self.mode = d.get("mode", "manual") if d.get("mode") in VALID_MODES else "manual"
        ch = d.get("channels", ["red", "green", "blue"])
        self.channels = [c for c in ch if c in VALID_CHANNELS] or ["red", "green", "blue"]
        self.brightness = int(d.get("brightness", 30))
        self.speed = int(d.get("speed", 50))
        self.sensitivity = int(d.get("sensitivity", 50))
        self.colorR = int(d.get("colorR", 100))
        self.colorG = int(d.get("colorG", 100))
        self.colorB = int(d.get("colorB", 100))
        self._clamp()

    def _save(self):
        path = _persist_path()
        d = {
            "pins": self.pins,
            "enabled": self.enabled,
            "mode": self.mode,
            "channels": self.channels,
            "brightness": self.brightness,
            "speed": self.speed,
            "sensitivity": self.sensitivity,
            "colorR": self.colorR,
            "colorG": self.colorG,
            "colorB": self.colorB,
        }
        tmp = path + ".tmp"
        with open(tmp, "w") as f:
            json.dump(d, f)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, path)

    def _clamp(self):
        self.brightness = max(0, min(100, int(self.brightness)))
        self.speed = max(1, min(100, int(self.speed)))
        self.sensitivity = max(1, min(100, int(self.sensitivity)))
        self.colorR = max(0, min(100, int(self.colorR)))
        self.colorG = max(0, min(100, int(self.colorG)))
        self.colorB = max(0, min(100, int(self.colorB)))
        self.channels = [c for c in self.channels if c in VALID_CHANNELS]
        if not self.channels:
            self.channels = ["red", "green", "blue"]

    def _channel_pin(self, ch):
        return self.pins.get(ch)

    def _set_hw_channel(self, ch, duty):
        if not self.driver_ok or self._backend is None:
            return
        pin = self._channel_pin(ch)
        if pin is None:
            return
        try:
            self._backend.set_duty(pin, duty)
        except Exception as e:
            self.driver_ok = False
            self.last_error = "pwm write failed: %s" % e

    def _apply_outputs(self):
        # compute duty per channel based on mode
        if not self.enabled or not self.driver_ok:
            for ch in VALID_CHANNELS:
                self._set_hw_channel(ch, 0)
            self.running = False
            return
        if self.mode == "manual":
            for ch in VALID_CHANNELS:
                if ch not in self.channels:
                    self._set_hw_channel(ch, 0)
                    continue
                val = {"red": self.colorR, "green": self.colorG, "blue": self.colorB}[ch]
                self._set_hw_channel(ch, int(val * self.brightness / 100.0))
            self.running = True
        # ambient/sound handled by threads/frames

    def status(self):
        with self._lock:
            self._update_sound_active()
            return {
                "enabled": self.enabled,
                "mode": self.mode,
                "channels": list(self.channels),
                "brightness": self.brightness,
                "speed": self.speed,
                "sensitivity": self.sensitivity,
                "colorR": self.colorR,
                "colorG": self.colorG,
                "colorB": self.colorB,
            "colorR": self.colorR,
            "colorG": self.colorG,
            "colorB": self.colorB,
                "driverOK": self.driver_ok,
                "soundActive": self.sound_active,
                "running": self.running or self.enabled,
                "lastError": self.last_error,
                "pins": dict(self.pins),
                "updatedAt": time.time(),
            }

    def _update_sound_active(self):
        if self.mode == "sound":
            if time.time() - self.last_audio_ts > 1.0:
                self.sound_active = False
                # fade off
                if self.driver_ok and self._backend:
                    for ch in VALID_CHANNELS:
                        self._set_hw_channel(ch, 0)
            else:
                self.sound_active = True
        else:
            self.sound_active = False

    def shutdown(self):
        self._stop_ambient()
        with self._lock:
            for ch in VALID_CHANNELS:
                self._set_hw_channel(ch, 0)
            try:
                if self._backend:
                    self._backend.cleanup()
            except Exception:
                pass


_CONTROLLER = None
def get_controller():
    global _CONTROLLER
    if _CONTROLLER is None:
        _CONTROLLER = LedController()
    return _CONTROLLER

def init():
    return get_controller()

def status():
    return get_controller().status()

def post_action(data):
    c = get_controller()
    action = data.get("action")
    try:
        if action == "set_enabled":
            return c.set_enabled(bool(data.get("enabled", False)))
        if action == "set_mode":
            return c.set_mode(str(data.get("mode", "")))
        if action == "set_channels":
            ch = data.get("channels")
            if not isinstance(ch, list):
                raise ValueError("channels must be list")
            return c.set_channels(ch)
        if action == "set_brightness":
            return c.set_brightness(data.get("brightness"))
        if action == "set_speed":
            return c.set_speed(data.get("speed"))
        if action == "set_sensitivity":
            return c.set_sensitivity(data.get("sensitivity"))
        if action == "set_pins":
            return c.set_pins(data.get("pins"))
        if action == "set_color":
            return c.set_color(data.get("r", 100), data.get("g", 100), data.get("b", 100))
        if action == "audio_frame":
            return c.audio_frame(data.get("level", 0.0), data.get("bands"))
        raise ValueError("unknown action")
    except Exception as e:
        c.last_error = str(e)
        return c.status()
