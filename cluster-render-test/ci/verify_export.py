"""Pull the report the emulator test exported to Download, and check it against the run's result.

Only the emulator's public export is transferred. The checks repeat the test's claims on the
host: the result line, the timeline, the session files, the inventory, the summary and the
manifest must all agree. Nothing here says what a real cluster showed.
"""
import hashlib
import json
from pathlib import Path
import re
import stat
import struct
import subprocess
import sys
import zipfile

MANIFEST = "SHA256-MANIFEST.txt"
CHECKS = ("ack,nodisplay,noack,render,stop,background,timeout,duplicate,removal,no-reacquire,repeat,"
          "ambiguous,explicit,unavailable,destroy,pack,progress,export,retry,corruption,newreport,"
          "archive,storage")
MARKS = ("nodisplay", "add1", "baseline", "render", "stopped", "background", "remove", "readd",
         "multi", "explicit", "single")
UUID = r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
RESULT = re.compile(
    r"(?:INSTRUMENTATION_RESULT: stream=)?RENDER_PASS API=(17|25) background=(hidden|independent) "
    r"window=(SERVICE|ACTIVITY) checks=(\S+) outcomes=([A-Z_:0-9,]+) sha256=([0-9a-f]{64}) "
    r"bytes=([1-9][0-9]*) path=("
    r"/(?:sdcard|mnt/sdcard|storage/(?:sdcard0|self/primary|emulated/(?:0|legacy)))"
    r"/Download/ClusterRender-R01-report-[0-9]+(?:-" + UUID + r")?\.zip)"
)
PIXELS = re.compile(r"PIXELS_PASS API=(17|25) size=[0-9]+x[0-9]+ mode=(hidden|independent) window=[0-9]+x[0-9]+ ")
# The test runs twelve sessions in a fixed order. Each one's outcome and display choice are known,
# except for the removal, which depends on which signal the platform delivers first.
SEQUENCE = ("NO_PRESENTATION_DISPLAY", "USER_STOP", "background", "TIMEOUT", "removal", "USER_STOP",
            "USER_STOP", "USER_STOP", "AMBIGUOUS_DISPLAY", "USER_STOP", "SELECTED_DISPLAY_UNAVAILABLE",
            "SERVICE_DESTROYED")
SELECTION = ("NO_PRESENTATION_DISPLAY", "auto", "auto", "auto", "auto", "auto", "auto", "auto",
             "AMBIGUOUS_DISPLAY", "explicit", "SELECTED_DISPLAY_UNAVAILABLE", "auto")
CANDIDATES = (0, 1, 1, 1, 1, 1, 1, 1, 2, 2, 2, 1)
DRAWN = {2, 3, 4, 5, 6, 7, 8, 10, 12}
LIMITS = {4: 15, 5: 120, 12: 120}
TOP_LEVEL = {"README.txt", "hardware.txt", "display-inventory.txt", "timeline.txt",
             "report-summary.txt", "report-complete.txt", "test-payload.bin"}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def export_result(raw, api):
    """The one successful result line, after its handshakes in order."""
    lines = raw.replace(b"\r", b"").decode("utf-8", "replace").splitlines()
    matches = [match for line in lines if (match := RESULT.fullmatch(line))]
    require(len(matches) == 1, f"Expected one RENDER_PASS line, found {len(matches)}. See smoke-result.txt.")
    match = matches[0]
    require(match[1] == api, f"Result is for API {match[1]}, not {api}")
    require([line for line in lines if line.startswith("INSTRUMENTATION_CODE:")] == ["INSTRUMENTATION_CODE: -1"]
            and sum("RENDER_PASS" in line for line in lines) == 1
            and lines.index(match[0]) < lines.index("INSTRUMENTATION_CODE: -1")
            and not any("RENDER_FAIL" in line or "INSTRUMENTATION_FAILED" in line
                        or "INSTRUMENTATION_ABORTED" in line for line in lines),
            "The run did not finish with RESULT_OK. See smoke-result.txt.")
    _, background, window, checks, outcomes, digest, size, remote = match.groups()
    require(checks == CHECKS, f"Unexpected check list {checks}")
    marks = [line[5:] for line in lines if line.startswith("MARK ")]
    require(marks == list(MARKS) and lines.index("MARK " + MARKS[-1]) < lines.index(match[0]),
            f"Handshake order {marks}")
    return dict(api=api, background=background, window=window, outcomes=outcomes,
                sha256=digest, bytes=int(size), path=remote)


def sha256(stream):
    h = hashlib.sha256()
    for block in iter(lambda: stream.read(128 * 1024), b""):
        h.update(block)
    return h.hexdigest()


def classic(path, count):
    """One disk, no ZIP64 record, no comment: the limits of a FAT volume and of the app's reader."""
    size = path.stat().st_size
    with path.open("rb") as stream:
        stream.seek(max(0, size - 22 - 0xFFFF))
        tail = stream.read()
        eocd = tail[-22:]
        # An archive comment would move the record away from the end.
        require(len(eocd) == 22 and eocd[:4] == b"PK\x05\x06",
                "Missing end of central directory" if b"PK\x05\x06" not in tail[:-22]
                else "Not a single-volume classic ZIP without comment")
        disk, cd_disk, here, total, length, start, comment = struct.unpack("<HHHHIIH", eocd[4:])
        require(disk == 0 and cd_disk == 0 and here == count and total == count and comment == 0
                and start + length == size - 22, "Not a single-volume classic ZIP without comment")
        offset = 0
        while offset < length:
            stream.seek(start + offset)
            header = stream.read(46)
            require(len(header) == 46 and header[:4] == b"PK\x01\x02", "Bad central directory record")
            needed, flags = struct.unpack("<HH", header[6:10])
            name_len, extra_len, entry_comment, part = struct.unpack("<HHHH", header[28:36])
            require(needed <= 20 and not flags & ~0x808 and part == 0 and entry_comment == 0,
                    "ZIP64, multi-volume or unexpected ZIP feature")
            stream.seek(start + offset + 46 + name_len)
            extra = stream.read(extra_len)
            while extra:
                field, field_length = struct.unpack("<HH", extra[:4])
                require(field != 0x0001, "ZIP64 extra field")
                extra = extra[4 + field_length:]
            offset += 46 + name_len + extra_len + entry_comment
        require(offset == length, "Central directory length mismatch")


def fields(line):
    """Timeline lines are "wall elapsed event key=value ..." with single-token values."""
    return dict(token.split("=", 1) for token in line.split(" ")[3:] if "=" in token)


def counts(outcomes):
    return ",".join(f"{name}:{number}" for name, number in sorted(outcomes.items()))


def check_report(archive, result):
    """The packed report says exactly what the live run reported."""
    names = archive.namelist()

    def text(name):
        return archive.read(name).decode("utf-8")

    def lines(name):
        return [line for line in text(name).split("\n") if line]

    api, background, window = result["api"], result["background"], result["window"]
    require(text("hardware.txt").split("\n")[:2] == ["version=R01", f"SDK={api}"],
            "hardware.txt does not name this API level")
    require(text("report-complete.txt") == "version=R01\n" and text("README.txt").strip(),
            "Missing completion marker or README")

    timeline = lines("timeline.txt")
    records = [line.split(" ") for line in timeline]
    require(all(len(record) >= 3 and record[0].isdigit() and record[1].isdigit() for record in records),
            "Malformed timeline line")
    events = [record[2] for record in records]

    def event(name):
        return [line for line in timeline if line.split(" ")[2] == name]

    numbers = [str(number) for number in range(1, 13)]
    begun, ended, rendering = event("session_begin"), event("session_end"), event("session_rendering")
    require([fields(line).get("n") for line in begun] == numbers
            and [fields(line).get("n") for line in ended] == numbers,
            "The report must hold sessions 1 to 12 in order")
    # Each session is the timeline from its session_begin up to its session_end.
    starts, stops = [timeline.index(line) for line in begun], [timeline.index(line) for line in ended]
    require(all(start < stop for start, stop in zip(starts, stops))
            and all(before < after for before, after in zip(stops, starts[1:])),
            "Sessions overlap in the timeline")

    seen, removal = {}, None
    for index, (start, stop) in enumerate(zip(starts, stops), 1):
        # A session is the timeline from its own begin line up to its own end line.
        segment = timeline[start:stop + 1]
        inside = [line for line in segment[1:] if line != ended[index - 1]]
        begin, end = fields(begun[index - 1]), fields(ended[index - 1])
        require(begin["sdk"] == api and int(begin["duration"]) == LIMITS.get(index, 60),
                f"Session {index} SDK or duration mismatch")
        outcome = end["outcome"]
        expected = SEQUENCE[index - 1]
        if expected == "background":
            expected = "WINDOW_HIDDEN" if background == "hidden" else "USER_STOP"
        elif expected == "removal":
            require(outcome in ("DISPLAY_REMOVED", "DETACHED"), f"Session {index} ended {outcome}")
            removal, expected = outcome, outcome
        require(outcome == expected, f"Session {index} ended {outcome}, expected {expected}")
        seen[outcome] = seen.get(outcome, 0) + 1

        select = [fields(line) for line in inside if line.split(" ")[2] == "select_display"]
        require(len(select) == 1 and select[0]["result"] == SELECTION[index - 1],
                f"Session {index} display choice {select}")
        displays = [fields(line) for line in inside if line.split(" ")[2] == "display"]
        usable = sorted(int(line["id"]) for line in displays if line["usable"] == "true")
        require(len(usable) == CANDIDATES[index - 1] == int(select[0]["candidates"])
                and len({line["id"] for line in displays}) == len(displays)
                and all(line["n"] == str(index) for line in displays)
                and all(int(line["id"]) > 0 and line["category"] == "true" and line["valid"] == "true"
                        for line in displays if line["usable"] == "true")
                and all(line["excluded"] == "DEFAULT_DISPLAY"
                        for line in displays if line["id"] == "0")
                and any(line["id"] == "0" for line in displays),
                f"Session {index} lists {len(usable)} usable displays: {displays}")
        show = [fields(line) for line in inside if line.split(" ")[2] == "presentation_show"]
        drawn = [fields(line) for line in inside if line.split(" ")[2] == "session_rendering"]
        first_draw = [fields(line) for line in inside if line.split(" ")[2] == "presentation_first_draw"]
        samples = [fields(line) for line in inside if line.split(" ")[2] == "render_sample"]
        requested = int(begin["select"])
        if index in DRAWN:
            # The service window is tried first; it is either used or refused before the console's.
            require(len(show) == (1 if window == "SERVICE" else 2) and show[-1]["result"] == "ok",
                    f"Session {index} window results {show}")
            require(all(line["mode"] == window and line["result"] == "ok" for line in show[1:])
                    and (show[0]["result"] == "rejected" and show[0]["mode"] == "SERVICE"
                         or show[0]["mode"] == window and show[0]["result"] == "ok"),
                    f"Session {index} window results {show}")
            require(len(drawn) == 1 and int(drawn[0]["display"]) in usable,
                    f"Session {index} rendered on {drawn}")
            selected = int(select[0]["display"])
            require(selected in usable and (requested == selected if index == 10 else requested == -1)
                    and all(int(line["display"]) == selected for line in show + drawn + [end]),
                    f"Session {index} target differs from selection")
            require(len(first_draw) == 1 and first_draw[0]["display"] == str(selected)
                    and first_draw[0]["size"] == drawn[0]["size"]
                    and all(line["mode"] == window for line in first_draw + drawn + samples + [end])
                    and drawn[0]["n"] == str(index) and int(end["frames"]) > 0,
                    f"Missing first draws or inconsistent render evidence for session {index}")
            # Short sessions can end before the first 1 s sample. The long runs must show
            # advancing frames on an attached, visible window with a valid token.
            require(all(sample["n"] == str(index) for sample in samples),
                    f"Session {index} contains another session's samples")
            if index in (2, 4):
                frames = [int(s["frames"]) for s in samples if s["attached"] == s["token"] == "true"
                          and s["visibility"] == "0" and s["step"] == "RENDERING"]
                require(len(frames) >= 2 and 0 < frames[0] < frames[-1] <= int(end["frames"]),
                        f"Missing first draws or render samples for session {index}")
        else:
            require(not show and not drawn and not first_draw and not samples,
                    f"Session {index} was refused but opened a window")
            require(int(select[0]["requested"]) == requested and requested not in usable,
                    f"Session {index} refusal disagrees with requested display")

    require(removal is not None, "No display removal recorded")
    want = {"AMBIGUOUS_DISPLAY": 1, removal: 1, "NO_PRESENTATION_DISPLAY": 1,
            "SELECTED_DISPLAY_UNAVAILABLE": 1, "SERVICE_DESTROYED": 1, "TIMEOUT": 1,
            "USER_STOP": 6 if background == "independent" else 5}
    if background == "hidden":
        want["WINDOW_HIDDEN"] = 1
    require(seen == want, f"Timeline outcomes {seen} differ from {want}")
    require(result["outcomes"] == counts(want), "Result line outcomes differ from the timeline")

    # Nine sessions drew a window that the window manager accepted and kept drawing.
    require(len(event("presentation_first_draw")) == 9 and len(event("render_sample")) >= 9,
            "Missing first draws or render samples")
    on_display = [int(fields(line)["display"]) for line in rendering]
    # The first four rendering sessions share one display. When the listener saw its removal, the
    # removal is on record. No session may render on the main display.
    first = on_display[:4]
    require(0 not in on_display and first == first[:1] * 4, f"Displays of the rendering sessions {on_display}")
    removed = [fields(line)["id"] for line in event("display_removed")]
    # A window that came detached first ended its session and unregistered the listener, so its
    # display may have no event of its own. The DETACHED outcome is the record then.
    if removal == "DISPLAY_REMOVED":
        require(str(first[0]) in removed, f"No removal of display {first[0]} on record: {removed}")
    for name, value in (("start_ignored", "session_active"), ("start_refused", "no_parked_ack")):
        require(any(fields(line).get("reason") == value for line in event(name)), f"No {name} {value}")
    require(event("activity_start") and event("activity_stop"), "Console lifecycle missing")
    for name in ("presentation_release_error", "start_error", "session_file_error"):
        require(name not in events, f"Unexpected {name}")
    timeouts = [fields(line) for line in ended if fields(line)["outcome"] == "TIMEOUT"]
    require(len(timeouts) == 1 and 15000 <= int(timeouts[0]["total_ms"]) <= 19000,
            "The timeout session did not end at its 15 s limit")
    # The re-added display has another id, and the three sessions after it share that id.
    # The next Start came at least 3 s after the re-added display appeared on record.
    again = on_display[4:7]
    require(len(on_display) == 9 and again == again[:1] * 3 and again[0] != first[0],
            f"Displays of the rendering sessions {on_display}")
    require(int(records[starts[5]][1]) - int(records[stops[4]][1]) >= 3000,
            "A session began within 3 s of the re-added display")

    # One file per session, in agreement with the timeline.
    files = sorted(name for name in names if name.startswith("sessions/"))
    require(len(files) == 12, f"{len(files)} session files")
    for index, name in enumerate(files, 1):
        require(re.fullmatch(rf"sessions/{index:03d}-[0-9]+\.txt", name), f"Unexpected session file {name}")
        session = dict(line.split("=", 1) for line in text(name).split("\n") if line)
        end = fields(ended[index - 1])
        # Before the first window a session has no mode, so the timeline holds no mode field.
        require(int(session["index"]) == index
                and all(session[key] == end.get(key, "") for key in
                        ("outcome", "mode", "display", "frames", "total_ms", "render_ms")),
                f"{name} disagrees with the timeline")
        require(int(session["limit_s"]) == LIMITS.get(index, 60), f"{name} has another limit than its step")

    # Every session listed the displays it saw, including the excluded main display.
    inventory = lines("display-inventory.txt")
    blocks = [number for number, line in enumerate(inventory) if line.startswith("session=")]
    require(len(blocks) == 12, "Inventory must hold 12 blocks")
    for index, start in enumerate(blocks, 1):
        stop = blocks[index] if index < 12 else len(inventory)
        block = inventory[start:stop]
        require(block[0].split(" ")[0] == f"session={index}", f"Inventory block {index} out of order")
        listed = [displays_of(dict(token.split("=", 1) for token in line.split(" "))) for line in block[1:]]
        segment = timeline[starts[index - 1]:stops[index - 1]]
        logged = [displays_of(fields(line)) for line in segment if line.split(" ")[2] == "display"]
        require(listed == logged, f"Inventory block {index} differs from the timeline")

    summary = {}
    for line in text("report-summary.txt").split("\n"):
        if "=" in line:
            key, value = line.split("=", 1)
            require(key not in summary, f"Duplicate summary field {key}")
            summary[key] = value
    activity = window == "ACTIVITY"
    expect = {"version": "R01", "status": "COMPLETE", "sessions": "12", "interrupted_sessions": "0",
              "reached_rendering": "9", "outcomes": counts(want),
              "independent_window": "rejected:9" if activity else "ok:9",
              "activity_window": "ok:9" if activity else ""}
    require(all(summary.get(key) == value for key, value in expect.items())
            and "unclassified_window" not in summary,
            f"report-summary.txt {summary} differs from {expect}")

    require(archive.getinfo("test-payload.bin").file_size == 16 * 1024**2, "The 16 MiB payload is missing")
    require({name for name in names if name.startswith("many/")}
            == {f"many/part-{number}.txt" for number in range(300)}, "The 300 small files are missing")
    require(all(text(f"many/part-{number}.txt") == f"test {number}\n" for number in range(300)),
            "A small file changed")


def displays_of(line):
    """A display entry as the inventory and the timeline both record it."""
    shared = ("id", "name", "flags", "valid", "category", "size", "dpi", "hz", "state", "mode", "usable")
    return tuple(line[key] for key in shared) + (None if line["usable"] == "true" else line["excluded"],)


def verify_zip(path, result):
    with zipfile.ZipFile(path) as archive:
        names = archive.namelist()
        classic(path, len(names))
        require(len(set(name.casefold() for name in names)) == len(names),
                "Duplicate or case-colliding names")
        for info in archive.infolist():
            parts = info.filename.split("/")
            require(not stat.S_ISLNK(info.external_attr >> 16) and not info.is_dir()
                    and all(part and not part.endswith((".", " "))
                            and not re.search(r'[<>:"\\|?*\x00-\x1f]', part) for part in parts)
                    and not info.filename.lower().endswith(".apk"),
                    f"Unsafe or unexpected entry {info.filename}")
        require({name for name in names if "/" not in name} == TOP_LEVEL | {MANIFEST}
                and all(name.startswith(("many/", "sessions/")) for name in names if "/" in name),
                f"Unexpected report contents: {sorted(names)[:12]}")
        require(archive.getinfo(MANIFEST).file_size <= 4 * 1024**2, "Oversized manifest")
        manifest = archive.read(MANIFEST)
        header, *rows = manifest.decode("utf-8").splitlines()
        require(header == "SHA256  BYTES  PATH", "Unexpected manifest header")
        remaining = set(names) - {MANIFEST}
        for line in rows:
            match = re.fullmatch(r"([0-9a-f]{64})  ([0-9]+)  (.+)", line)
            require(match and match[3] in remaining, f"Invalid, duplicate or unexpected manifest row {line!r}")
            digest, size, name = match.groups()
            remaining.remove(name)
            with archive.open(name) as stream:  # Read through EOF, including zipfile's CRC check.
                require(archive.getinfo(name).file_size == int(size) and sha256(stream) == digest,
                        f"Size or SHA-256 mismatch for {name!r}")
        require(not remaining, "Unlisted ZIP entries")

        check_report(archive, result)
        return dict(files=len(names), manifest_sha256=hashlib.sha256(manifest).hexdigest())


def main(api):
    result = export_result(Path("evidence/smoke-result.txt").read_bytes(), api)
    pixels = [line for line in
              Path("evidence/pixels.txt").read_bytes().replace(b"\r", b"").decode("utf-8", "replace").splitlines()
              if line.startswith("PIXELS_")]
    require(len(pixels) == 1 and (match := PIXELS.match(pixels[0])) is not None
            and match[1] == api and match[2] == result["background"],
            "The screenshot check does not belong to this run")
    path = Path("transfer/report.zip")
    path.parent.mkdir()
    subprocess.run(["adb", "pull", result["path"], str(path)], check=True, timeout=180)
    with path.open("rb") as stream:
        require(path.stat().st_size == result["bytes"] and sha256(stream) == result["sha256"],
                "adb pull differs from Android's verified public file")
    checked = verify_zip(path, result)
    summary = dict(result, pixels=pixels[0], **checked)
    for name, key in (("HondataDash-ClusterRender-R01.apk", "apk_sha256"),
                      ("ClusterRender-SmokeTest.apk", "test_apk_sha256")):
        with (Path("delivery") / name).open("rb") as stream:
            summary[key] = sha256(stream)
    path.with_name("verified.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")
    print("PYTHON_PASS", json.dumps(summary))


if __name__ == "__main__":
    try:
        main(sys.argv[1])
    except Exception as failure:
        print("PYTHON_FAIL", failure)
        sys.exit(1)
