"""Optional receive-only ALSA capture. Read timestamps describe host observation, not wire timing."""
from __future__ import annotations

import re
import shutil
import subprocess
import threading
import time


class CaptureError(RuntimeError):
    pass


CAPTURE_EVIDENCE = (
    "Ordered MIDI channel messages independently received through the selected ALSA input; "
    "host read timestamps are not wire timestamps. Physical piano acoustic response remains unverified."
)

_SOURCE = re.compile(r"^\s*(\d+):\s*(\d+)\s+(.*?)\s*$")
_NUMBER = r"(-?(?:0x[0-9a-fA-F]+|[0-9]+))"
_SYSTEM_NAMES = (
    "clock", "timing clock", "tick", "active sensing", "start", "continue", "stop", "reset",
    "tune request", "system exclusive", "sysex", "song position pointer", "song select",
    "mtc quarter frame", "midi time code",
)
_META_NAMES = ("client start", "client exit", "client changed", "port start", "port exit",
               "port changed", "port subscribed", "port unsubscribed")


def _number(text: str) -> int:
    return int(text, 16 if text.lstrip("-").startswith("0x") else 10)


def parse_line(line: str, host_time_ns: int | None = None) -> dict:
    """Decode aseqdump's explicit legacy/raw mode, whose channel numbers are zero based."""
    result = {"hostReadMonotonicNs": host_time_ns if host_time_ns is not None else time.monotonic_ns(),
              "raw": line.rstrip("\r\n"), "data": None, "excluded": None, "error": None}
    source = _SOURCE.fullmatch(result["raw"])
    if source is None:
        result["excluded"] = "aseqdump header or diagnostic"
        return result
    result["source"] = f"{int(source[1])}:{int(source[2])}"
    body = source[3]
    matchers = (
        (rf"Note on\s+{_NUMBER}, note {_NUMBER}, velocity {_NUMBER}", 0x90),
        (rf"Note off\s+{_NUMBER}, note {_NUMBER}(?:, velocity {_NUMBER})?", 0x80),
        (rf"(?:Polyphonic aftertouch|Poly pressure)\s+{_NUMBER}, note {_NUMBER}, value {_NUMBER}", 0xA0),
        (rf"Control change\s+{_NUMBER}, controller {_NUMBER}, value {_NUMBER}", 0xB0),
        (rf"Program change\s+{_NUMBER}, program {_NUMBER}", 0xC0),
        (rf"(?:Channel aftertouch|Channel pressure)\s+{_NUMBER}, value {_NUMBER}", 0xD0),
        (rf"(?:Pitch bend|Pitchbend)\s+{_NUMBER}, value {_NUMBER}", 0xE0),
    )
    for expression, kind in matchers:
        matched = re.fullmatch(expression, body, re.IGNORECASE)
        if not matched:
            continue
        values = [_number(value) if value is not None else 0 for value in matched.groups()]
        channel, payload = values[0], values[1:]
        if not 0 <= channel <= 15:
            result["error"] = f"ALSA channel outside legacy/raw range: {channel}"
            return result
        if kind == 0xE0:
            if not -8192 <= payload[0] <= 8191:
                result["error"] = f"Unsupported pitch bend value: {payload[0]}"
                return result
            bend = payload[0] + 8192
            payload = [bend & 127, bend >> 7]
        if any(not 0 <= value <= 127 for value in payload):
            result["error"] = f"Unsupported MIDI 1.0 data value: {payload}"
            return result
        result["data"] = [kind | channel, *payload]
        return result
    lowered = body.lower()
    if any(lowered == name or lowered.startswith(name + " ") for name in _SYSTEM_NAMES):
        result["excluded"] = "system/realtime event (channel-message comparison only)"
    elif any(lowered == name or lowered.startswith(name + " ") for name in _META_NAMES):
        result["excluded"] = "ALSA subscription metadata"
    else:
        result["error"] = "Unsupported ALSA event: " + body
    return result


def normalize_message(data: list[int]) -> tuple[int, ...] | None:
    if not data or data[0] >= 0xF0:
        return None
    if not 0x80 <= data[0] <= 0xEF:
        raise CaptureError(f"Invalid MIDI status in output evidence: {data}")
    expected_size = 2 if data[0] & 0xF0 in (0xC0, 0xD0) else 3
    if len(data) != expected_size or any(not 0 <= value <= 127 for value in data[1:]):
        raise CaptureError(f"Invalid MIDI channel message in output evidence: {data}")
    if data[0] & 0xF0 == 0x90 and data[2] == 0:
        return (0x80 | (data[0] & 15), data[1], 0)
    return tuple(data)


def compare_channel_messages(sent: list[dict], received: list[dict]) -> dict:
    expected = []
    for record in sent:
        if record.get("error"):
            raise CaptureError(f"Cannot compare a failed Android MIDI send: {record['error']}")
        if (message := normalize_message(record["data"])) is not None:
            expected.append(message)
    actual = []
    for record in received:
        if record.get("error"):
            raise CaptureError(record["error"])
        if record.get("data") is not None:
            message = normalize_message(record["data"])
            if message is not None:
                actual.append(message)
    common = min(len(expected), len(actual))
    mismatch = next((index for index in range(common) if expected[index] != actual[index]), None)
    if mismatch is None and len(expected) != len(actual):
        mismatch = common
    if mismatch is not None:
        expected_here = expected[mismatch] if mismatch < len(expected) else "<end>"
        received_here = actual[mismatch] if mismatch < len(actual) else "<end>"
        raise CaptureError(f"ALSA receipt mismatch at channel message {mismatch + 1}: "
                           f"sent {expected_here}, received {received_here}; "
                           f"sent count {len(expected)}, received count {len(actual)}. "
                           "Inspect capture JSON/raw log for loss, extra traffic or reordering.")
    if not expected:
        raise CaptureError("No channel messages available for independent receipt comparison")
    return {"matchedChannelMessages": len(expected), "excludedReceivedRecords": len(received) - len(actual),
            "normalization": "Note-on velocity 0 is equivalent to note-off velocity 0; all other channel bytes and order are exact.",
            "evidence": CAPTURE_EVIDENCE}


def received_note_timing(sent: list[dict], received: list[dict]) -> dict:
    """Relative note-on timing after exact comparison; never estimates one-way latency.

    Cleanup bursts are deliberately excluded. General live/playlist transitions are
    diagnostic; deterministic static cases also validate note-on/off times against
    their independently specified fixtures in the runner.
    """
    compare_channel_messages(sent, received)
    sent_notes = [record for record in sent if len(data := record["data"]) == 3
                  and data[0] & 0xF0 == 0x90 and data[2] > 0 and data[1] != 18]
    received_notes = [record for record in received if (data := record.get("data"))
                      and len(data) == 3 and data[0] & 0xF0 == 0x90 and data[2] > 0 and data[1] != 18]
    result = {"basis": "Note-on elapsed times relative to the first note on each unsynchronized clock; includes host buffering.",
              "noteCount": len(sent_notes), "status": "insufficient_notes"}
    if len(sent_notes) < 2:
        return result
    if any(not record.get("timestampNs") for record in sent_notes):
        return {**result, "status": "missing_sender_timestamps"}
    sender = [record["timestampNs"] for record in sent_notes]
    receiver = [record["hostReadMonotonicNs"] for record in received_notes]
    errors = [(observed - receiver[0] - scheduled + sender[0]) / 1_000_000
              for scheduled, observed in zip(sender, receiver)]
    absolute = sorted(abs(error) for error in errors)
    return {**result, "status": "measured", "maxAbsoluteDeviationMs": max(absolute),
            "p95AbsoluteDeviationMs": absolute[min(len(absolute) - 1, int((len(absolute) - 1) * 0.95))],
            "lastNoteDeviationMs": errors[-1]}


class AlsaCapture:
    def __init__(self, port: str):
        if not re.fullmatch(r"\d+:\d+", port):
            raise CaptureError("--capture-port must be an ALSA client:port pair, for example 28:2")
        self.port = port
        self.records = []
        self.lock = threading.Lock()
        self.ready = threading.Event()
        self.process = None
        self.thread = None
        self.last_activity_ns = 0

    def start(self) -> None:
        aseqdump, stdbuf = shutil.which("aseqdump"), shutil.which("stdbuf")
        if not aseqdump or not stdbuf:
            raise CaptureError("ALSA capture requires aseqdump (alsa-utils) and stdbuf (coreutils)")
        self.process = subprocess.Popen([stdbuf, "-oL", aseqdump, "-u", "0", "-R", "-p", self.port],
                                        stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                        text=True, encoding="utf-8", errors="replace", bufsize=1)
        self.thread = threading.Thread(target=self._read, name="notecast-alsa-receive", daemon=True)
        self.thread.start()
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            self.check_health()
            if self.ready.wait(0.05):
                return
        self.close()
        raise CaptureError("ALSA capture did not become ready within 5 seconds")

    def _read(self) -> None:
        for line in self.process.stdout:
            record = parse_line(line)
            with self.lock:
                self.records.append(record)
                if record["data"] is not None or record["error"]:
                    self.last_activity_ns = record["hostReadMonotonicNs"]
            if line.lstrip().startswith("Source ") or record.get("source"):
                self.ready.set()

    def check_health(self) -> None:
        if self.process is None or self.process.poll() is not None:
            with self.lock:
                detail = "\n".join(record["raw"] for record in self.records[-8:])
            raise CaptureError("ALSA receive process is not running: " + detail)

    def mark(self) -> int:
        self.check_health()
        with self.lock:
            return len(self.records)

    def snapshot(self, start: int = 0) -> list[dict]:
        with self.lock:
            return list(self.records[start:])

    def wait_quiet(self, seconds: float = 0.5) -> None:
        """Allow transport backlog to arrive without treating continuous MIDI clock as activity."""
        started = time.monotonic_ns()
        deadline = time.monotonic() + max(5, seconds * 3)
        while time.monotonic() < deadline:
            self.check_health()
            with self.lock:
                last_activity = max(started, self.last_activity_ns)
            if time.monotonic_ns() - last_activity >= seconds * 1_000_000_000:
                return
            time.sleep(0.02)
        raise CaptureError("ALSA channel traffic did not become quiet; another MIDI sender may be active")

    def close(self) -> None:
        if self.process is not None:
            if self.process.poll() is None:
                self.process.terminate()
                try:
                    self.process.wait(timeout=2)
                except subprocess.TimeoutExpired:
                    self.process.kill()
                    self.process.wait(timeout=2)
            if self.thread:
                self.thread.join(timeout=2)
            if self.process.stdout:
                self.process.stdout.close()
