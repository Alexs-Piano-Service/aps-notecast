"""The debug provider's versioned JSON protocol, transported without UI actions."""
from __future__ import annotations

import base64
import json
import re
import subprocess


class BridgeError(RuntimeError):
    pass


def decode_response(output: str) -> dict:
    match = re.search(r"\bresult=([A-Za-z0-9+/=_-]+)", output)
    if not match:
        raise BridgeError("Debug provider did not return a result: " + output.strip()[:800])
    try:
        response = json.loads(base64.b64decode(match.group(1), validate=True))
    except (ValueError, UnicodeError) as error:
        raise BridgeError("Malformed debug provider response") from error
    if not isinstance(response, dict) or response.get("ok") is not True:
        raise BridgeError(str(response.get("error", "Invalid response envelope"))
                          if isinstance(response, dict) else "Invalid response envelope")
    result = response.get("result")
    if not isinstance(result, dict):
        raise BridgeError("Debug provider result must be a JSON object")
    return result


def choose_serial(output: str, requested: str | None) -> str:
    devices = {}
    for line in output.splitlines():
        fields = line.split()
        if len(fields) >= 2 and not line.startswith(("List of devices", "*")):
            devices[fields[0]] = fields[1]
    if requested:
        if devices.get(requested) != "device":
            raise BridgeError(f"ADB device {requested!r} is not ready (state: {devices.get(requested, 'absent')})")
        return requested
    ready = [serial for serial, state in devices.items() if state == "device"]
    if len(ready) != 1:
        raise BridgeError(f"Expected exactly one ready ADB device; found {len(ready)}. Use --serial.")
    return ready[0]


class AdbBridge:
    DEFAULT_PACKAGE = "com.alexanderpeppe.notecast.hardware"

    def __init__(self, adb: str = "adb", serial: str | None = None, timeout: float = 20,
                 package: str = DEFAULT_PACKAGE):
        if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+", package):
            raise BridgeError("Invalid Android package name")
        self.adb = adb
        self.package = package
        self.timeout = timeout
        self.uri = f"content://{package}.hardwaretest"
        self.token = None
        self.serial = choose_serial(self._process([adb, "devices"]), serial)

    def _process(self, args: list[str], timeout: float | None = None) -> str:
        try:
            completed = subprocess.run(args, text=True, capture_output=True,
                                       timeout=timeout or self.timeout, check=False)
        except FileNotFoundError as error:
            raise BridgeError(f"ADB executable not found: {self.adb}") from error
        except subprocess.TimeoutExpired as error:
            raise BridgeError(f"ADB command timed out after {timeout or self.timeout:g}s") from error
        if completed.returncode:
            raise BridgeError((completed.stderr or completed.stdout).strip()[:1000])
        # `adb shell content` sometimes reports provider errors on stderr while exiting zero.
        return completed.stdout + ("\n" + completed.stderr if completed.stderr else "")

    def install(self, apk: str) -> None:
        self._process([self.adb, "-s", self.serial, "install", "-r", apk], timeout=120)

    def screen_awake(self) -> bool:
        state = self._process([self.adb, "-s", self.serial, "shell", "dumpsys", "power"])
        match = re.search(r"\bmWakefulness=(Awake|Asleep|Dozing|Dreaming)\b", state)
        if not match:
            raise BridgeError("Could not determine the device's display state")
        return match[1] in ("Awake", "Dreaming")

    def set_screen_awake(self, awake: bool) -> None:
        self._process([self.adb, "-s", self.serial, "shell", "input", "keyevent", "224" if awake else "223"])
        if self.screen_awake() != awake:
            raise BridgeError("The requested display state was not confirmed")

    def foreground(self) -> None:
        # A content-provider call is not a user interaction granting Android's
        # foreground-service start exemption. Bring the UI forward for each start.
        self._process([self.adb, "-s", self.serial, "shell", "input", "keyevent", "224"])
        self._process([self.adb, "-s", self.serial, "shell", "wm", "dismiss-keyguard"])
        policy = self._process([self.adb, "-s", self.serial, "shell", "dumpsys", "window", "policy"])
        if re.search(r"\binputRestricted=true\b", policy):
            raise BridgeError("Unlock the connected test device before starting playback or recording; Android's keyguard is still locked")
        output = self._process([self.adb, "-s", self.serial, "shell", "am", "start", "-W",
                                "--activity-single-top", "--activity-clear-top", "-n",
                                self.package + "/com.alexanderpeppe.pianobeam.MainActivity"])
        if "Error:" in output or "Exception" in output:
            raise BridgeError("Could not bring the test app to foreground: " + output.strip()[:500])

    def command(self, command: str, **fields) -> dict:
        if command in ("play", "record-start"):
            self.foreground()
        request = {"command": command, **fields}
        if self.token:
            request["token"] = self.token
        encoded = base64.b64encode(json.dumps(request, separators=(",", ":")).encode()).decode()
        # Base64 has no shell metacharacters; no user data enters Android's shell unencoded.
        output = self._process([self.adb, "-s", self.serial, "shell", "content", "call",
                                "--uri", self.uri, "--method", "command", "--arg", encoded])
        return decode_response(output)

    def begin(self) -> dict:
        self.foreground()
        result = self.command("begin")
        self.token = result["token"]
        return result

    def end(self) -> dict:
        result = self.command("end")
        self.token = None
        return result
