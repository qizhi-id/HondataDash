"""Capture the emulator's own display from the host, through the emulator console.

Usage: python3 host_shot.py <adb serial> <output.png>
On this emulator the Android 4.2 guest fills its screencap buffer with zeros while its GPU is
emulated, even of the console before any window exists, so the measured screenshots come from
the emulator that shows the display. The console announces where its token lies; the token is
read, never printed. Nothing in the guest is changed.
"""
import os
import shutil
import socket
import sys
import tempfile
import time
from pathlib import Path

END = b"IEND\xaeB`\x82"
REQUIRED = b"Android Console: Authentication required"


def reply(console, step):
    """The lines up to the console's answer, which starts with OK or KO."""
    lines, pending = [], b""
    while True:
        data = console.recv(4096)
        if not data:
            raise SystemExit(f"Console closed during {step}")
        pending += data
        while b"\n" in pending:
            line, pending = pending.split(b"\n", 1)
            lines.append(line.strip())
            if lines[-1].startswith((b"OK", b"KO")):
                return lines


def ask(console, command, step):
    """One console command and its answer lines."""
    console.sendall(command + b"\n")
    return reply(console, step)


def main():
    serial, out = sys.argv[1], Path(sys.argv[2])
    port = int(serial.split("-")[1])        # emulator-5554: the console is the port below adb
    # The emulator chooses the filename. Never consume stale evidence from a prior attempt.
    room = Path(tempfile.mkdtemp(prefix=".capture-", dir=str(out.parent)))
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=15) as console:
            console.settimeout(15)
            greeting = reply(console, "the greeting")
            if greeting[0] == REQUIRED:
                # The line before OK quotes the token file.
                source = Path(os.fsdecode(greeting[-2].strip(b"'")))
                if source != Path.home() / ".emulator_console_auth_token":
                    raise SystemExit("Unexpected emulator console authentication path")
                token = source.read_bytes().strip()
                if ask(console, b"auth " + token, "authentication")[-1].startswith(b"KO"):
                    raise SystemExit("Console refused authentication")
            answer = ask(console, b"screenrecord screenshot " + os.fsencode(str(room.resolve())),
                         "the screenshot")
            if not answer[-1].startswith(b"OK"):
                raise SystemExit(f"Console refused the screenshot: {answer[-1]!r}")
        waited = 0
        files = []
        while not files and waited < 30:
            # The emulator writes the PNG in pieces; a complete one ends with IEND.
            files = [path for path in room.glob("*.png")
                     if path.stat().st_size > 100 and path.read_bytes().endswith(END)]
            if not files:
                time.sleep(0.5)
                waited += 0.5
        if len(files) != 1 or files[0].is_symlink():
            raise SystemExit("Expected exactly one new screenshot")
        out.write_bytes(files[0].read_bytes())
        print(f"{out.name}: {answer[-1].decode('ascii', 'replace')}, {out.stat().st_size} bytes")
    except OSError as failure:
        raise SystemExit(f"Console on port {port}: {failure}")
    finally:
        shutil.rmtree(room, ignore_errors=True)


main()
