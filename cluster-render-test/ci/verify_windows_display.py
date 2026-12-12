"""Cross-check the emulator's WindowManager against the verified public report.

Run after verify_export.py. The console and Android's overlay hosts belong on display 0.
Only a separate, visible app window on the requested display counts as a Presentation.
"""
from pathlib import Path
import re
import sys
import zipfile

PACKAGE = "io.github.qizhi.clusterrendertest.r01"
WINDOWS = "WINDOW MANAGER WINDOWS (dumpsys window windows)"


def require(ok, message):
    if not ok:
        raise ValueError(message)


def session(events, api, number):
    """Bind the requested, selected, rendered and final display to overlay #1."""
    def one(rows, event):
        matches = [fields for name, fields in rows if name == event]
        require(len(matches) == 1, f"Session {number}: expected one {event}")
        return matches[0]

    starts = [i for i, (event, fields) in enumerate(events)
              if event == "session_begin" and fields["n"] == str(number)]
    require(len(starts) == 1, f"Expected session {number}")
    rows = []
    for row in events[starts[0]:]:
        rows.append(row)
        if row[0] == "session_end":
            break
    begin = one(rows, "session_begin")
    ended = one(rows, "session_end")
    chosen = one(rows, "select_display")
    target = int(chosen["display"])
    explicit = number == 10
    require(begin["sdk"] == api and int(begin["select"]) == (target if explicit else -1)
            and chosen["result"] == ("explicit" if explicit else "auto") and target > 0,
            f"Session {number}: incorrect request or selection")
    overlays = [f for event, f in rows if event == "display" and f["usable"] == "true"]
    # The test selects row 1 of the live picker. Display names are private, so match the
    # first eligible ID in the recorded inventory and verify actual placement in the PNG.
    require(len(overlays) == (2 if explicit else 1) and int(overlays[0]["id"]) == target,
            f"Session {number}: display {target} is not the first eligible display")
    shown = one([row for row in rows if row[1].get("result") == "ok"], "presentation_show")
    for fields in (shown, one(rows, "presentation_first_draw"), one(rows, "session_rendering"), ended):
        require(int(fields["display"]) == target, f"Session {number}: inconsistent display IDs")
    require(int(ended["n"]) == number and
            (ended["outcome"] == "USER_STOP" or (number == 3 and ended["outcome"] == "WINDOW_HIDDEN")),
            f"Session {number}: unexpected outcome")
    return target, ended["outcome"]


def check_windows(step, target, visible):
    # Parse only current windows. Animator, tokens and activity history repeat titles.
    text = Path(f"evidence/window-{step}.txt").read_bytes().replace(b"\r", b"").decode("utf-8")
    _, header, windows = text.partition(WINDOWS)
    require(header and "\n  mCurrentFocus=" in windows, f"{step}: missing or incomplete window dump")
    displays = {int(n) for n in re.findall(r"^ +Display: mDisplayId=(\d+)\b", text, re.M)}
    require({0, target} <= displays, f"{step}: missing display {target}")
    sections = re.split(r"^  Window #\d+ Window\{([^\n]+)\}:\n", windows, flags=re.M)
    require(len(sections) >= 3 and "Overlay #1:" in windows, f"{step}: no simulated overlay")
    external = []
    for title, body in zip(sections[1::2], sections[2::2]):
        display = re.match(r" +mDisplayId=(\d+)\b", body)
        require(display, f"{step}: missing window display ID")
        display_id = int(display[1])
        if display_id == 0:
            continue
        # In the isolated AOSP fixture, additional windows could obscure the pattern.
        require(PACKAGE + "/" in title or f"package={PACKAGE} " in body,
                f"{step}: unexpected owner on display {display_id}")
        require("mHasSurface=true" in body and "isReadyForDisplay()=true" in body
                and "Surface: shown=true" in body, f"{step}: app window is not shown")
        external.append(display_id)
    expected = [target] if visible else []
    require(external == expected, f"{step}: expected external windows {expected}, found {external}")


def main(api):
    require(api in ("17", "25"), "Expected API 17 or 25")
    with zipfile.ZipFile("transfer/report.zip") as report:
        lines = report.read("timeline.txt").decode("utf-8").splitlines()
    events = []
    for line in lines:
        _, _, event, *parts = line.split()
        events.append((event, dict(part.split("=", 1) for part in parts)))
    render, _ = session(events, api, 2)
    background, outcome = session(events, api, 3)
    explicit, _ = session(events, api, 10)
    require(render == background, "Background test switched displays")
    check_windows("render", render, True)
    check_windows("explicit", explicit, True)
    check_windows("stopped", render, False)
    check_windows("background", background, outcome == "USER_STOP")
    print(f"DISPLAY_WINDOWS_PASS API={api} render={render} explicit={explicit} "
          f"stopped=clear background={background if outcome == 'USER_STOP' else 'clear'}")


if __name__ == "__main__":
    try:
        main(sys.argv[1])
    except (OSError, IndexError, KeyError, ValueError, zipfile.BadZipFile) as error:
        print("DISPLAY_WINDOWS_FAIL", error)
        sys.exit(1)
