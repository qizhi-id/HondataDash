"""Check of cluster-render-test/ci/verify_export.py against a synthetic report.

Usage: python -I selftest_export.py <path to verify_export.py>
Simulates the twelve test sessions in the app's report format, packs them like the app does,
and runs the verifier's main() with a fake adb. Every broken piece of evidence must be refused.
Prints one PASS/FAIL line per case and ALL_PASS or SOME_FAILED.
Nothing here is evidence about a device.
"""
import contextlib
import hashlib
import importlib.util
import io
import json
import os
import random
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

SPEC = importlib.util.spec_from_file_location("ve", sys.argv[1])
ve = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(ve)

PAYLOAD = bytes(range(256)) * (16 * 1024 ** 2 // 256)
BAD_TOKEN = ("android.view.WindowManager$BadTokenException",
             "Unable_to_add_window_--_token_null_is_not_valid;_is_your_activity_running?")
README = b"Cluster Render Test R01 report. Public DisplayManager and Presentation API only.\n"
REMOTE = {17: "/sdcard/Download/ClusterRender-R01-report-1765500123456.zip",
          25: "/storage/emulated/0/Download/ClusterRender-R01-report-1765500123456.zip"}


def tok(value):
    """Timeline.token: null, or whitespace and control characters replaced."""
    if value is None:
        return "null"
    return "".join(c if ord(c) > 32 and ord(c) != 127 else "_" for c in str(value))


def sha(data):
    return hashlib.sha256(data).hexdigest()


def bump(counts, key):
    counts[key] = counts.get(key, 0) + 1


class Sim:
    """The twelve sessions of ClusterRenderSmoke as the app would log them."""

    def __init__(self, api, background, window, removal, seed=1):
        self.rng = random.Random(seed)
        self.api, self.background, self.window, self.removal = api, background, window, removal
        self.wall, self.elapsed = 1765500000000, 120000
        self.lines, self.blocks, self.sessions, self.outcomes = [], [], {}, {}
        # What the service keeps from the previous session when the next one is refused.
        self.mode, self.display, self.limit = "", -1, 60
        self.begin_at = self.render_at = 0

    def tick(self, ms=None):
        step = self.rng.randint(3, 40) if ms is None else ms
        self.wall += step
        self.elapsed += step
        return step

    def t(self, event, **pairs):
        self.lines.append(f"{self.wall} {self.elapsed} {event}"
                          + "".join(f" {key}={tok(value)}" for key, value in pairs.items()))
        self.tick()

    def device(self, did, number=1):
        common = dict(size="800x480", dpi=160, hz=60.0, rotation=0,
                      state="on" if self.api >= 20 else "n/a",
                      mode="800x480@60" if self.api >= 23 else "n/a")
        if did == 0:
            return dict(id=0, name="Built-in Screen", flags=0, valid="true", category="false",
                        usable="false", excluded="DEFAULT_DISPLAY", **common)
        return dict(id=did, name=f"Overlay Display #{number}", flags=2 if self.api >= 25 else 0,
                    valid="true", category="true", usable="true", excluded=None, **common)

    def begin(self, index, requested, ids, limit, numbers=None):
        """session_begin, the display inventory and the choice: the chosen display, or None."""
        self.t("session_begin", n=index, duration=limit, select=requested, sdk=self.api,
               activity_started="true")
        self.begin_at, self.render_at, self.limit = self.elapsed, 0, limit
        self.blocks.append([f"session={index} wall={self.wall}"])
        numbers = numbers or [1] * len(ids)
        for did, number in [(0, 0)] + list(zip(ids, numbers)):
            info = self.device(did, number)
            self.blocks[-1].append(" ".join(f"{key}={tok(info[key])}" for key in
                                            ("id", "name", "flags", "valid", "category", "size",
                                             "dpi", "hz", "rotation", "state", "mode"))
                                   + (" usable=true" if info["excluded"] is None
                                      else " usable=false excluded=" + info["excluded"]))
            self.t("display", n=index, **{key: info[key] for key in
                                          ("id", "name", "flags", "valid", "category", "size", "dpi",
                                           "hz", "state", "mode", "usable", "excluded")})
        if requested in ids:
            self.t("select_display", result="explicit", display=requested, candidates=len(ids))
            return requested
        if len(ids) == 1:
            self.t("select_display", result="auto", display=ids[0], candidates=1)
            return ids[0]
        if requested >= 0:
            refusal, detail = "SELECTED_DISPLAY_UNAVAILABLE", f"requested {requested} candidates {len(ids)}"
        elif not ids:
            refusal, detail = "NO_PRESENTATION_DISPLAY", "presentation displays 0"
        else:
            refusal, detail = "AMBIGUOUS_DISPLAY", f"presentation displays {len(ids)}"
        self.t("select_display", result=refusal, candidates=len(ids), requested=requested)
        self.end(index, refusal, detail, 0)
        return None

    def show(self, did):
        self.t("owner_state", activity_started="true", sdk=self.api)
        self.t("presentation_onstart", mode="SERVICE", display=did)
        if self.window == "SERVICE":
            self.t("presentation_show", mode="SERVICE", display=did, result="ok")
        else:
            self.t("presentation_show", mode="SERVICE", display=did, result="rejected",
                   exception=BAD_TOKEN[0], message=BAD_TOKEN[1])
            self.t("presentation_onstop", mode="SERVICE", display=did)
            self.t("presentation_onstart", mode="ACTIVITY", display=did)
            self.t("presentation_show", mode="ACTIVITY", display=did, result="ok")
        self.mode, self.display = self.window, did

    def start(self, index, did):
        window = self.window
        self.t("presentation_attach", mode=window, display=did, draws=0)
        self.t("presentation_first_draw", mode=window, display=did, size="800x480")
        self.sample(index, did, 1)
        self.render_at = self.elapsed
        wait = self.tick(700)
        self.t("session_rendering", n=index, mode=window, display=did, wait_ms=wait,
               size="800x480", visibility=0, activity_started="true")

    def sample(self, index, did, frames, visibility=0, started="true"):
        self.t("render_sample", n=index, step="RENDERING", frames=frames, attached="true",
               token="true", visibility=visibility, mode=self.window, activity_started=started)

    def seconds(self, index, did, frames, count, started="true"):
        for _ in range(count):
            self.tick(1000)
            frames += 1
            self.sample(index, did, frames, started=started)
        return frames

    def end(self, index, outcome, detail, frames, started="true", detach=True):
        total, rendered = self.elapsed - self.begin_at, self.elapsed - self.render_at
        self.t("session_end", n=index, outcome=outcome, detail=detail, frames=frames,
               mode=self.mode, display=self.display, total_ms=total, render_ms=rendered,
               activity_started=started)
        self.outcomes[outcome] = self.outcomes.get(outcome, 0) + 1
        self.sessions[index] = (
            f"index={index}\noutcome={outcome}\ndetail={detail}\nmode={self.mode}\ndisplay={self.display}"
            f"\nframes={frames}\nlimit_s={self.limit}\ntotal_ms={total}\nrender_ms={rendered}\n", self.wall)
        if detach and self.display >= 0:
            self.t("presentation_detach", mode=self.mode, display=self.display, draws=frames)
            self.t("presentation_onstop", mode=self.mode, display=self.display)
        self.t("service_destroy")

    def run(self):
        t = self.t
        t("report_open", name="ClusterRender-R01-20261212-000000")
        t("activity_resume")
        t("service_create")
        # 1. No presentation display, then a direct Start without the acknowledgement.
        self.begin(1, -1, [], 60)
        self.tick(1500)
        t("start_refused", reason="no_parked_ack")
        t("display_added", id=1)
        # 2. Render, duplicate Start ignored, Stop.
        self.show(self.begin(2, -1, [1], 60))
        self.start(2, 1)
        self.tick(1200)
        t("start_ignored", reason="session_active")
        self.end(2, "USER_STOP", "stop request", self.seconds(2, 1, 1, 3))
        # 3. Console to the back.
        self.show(self.begin(3, -1, [1], 60))
        self.start(3, 1)
        t("activity_stop")
        if self.background == "hidden":
            self.tick(800)
            t("presentation_visibility", mode=self.window, display=1, visibility=8, attached="true")
            self.sample(3, 1, 2, visibility=8, started="false")
            self.end(3, "WINDOW_HIDDEN", f"visibility 8 mode {self.window} activity_started false", 2,
                     "false")
            t("activity_start", sdk=self.api)
        else:
            frames = self.seconds(3, 1, 1, 3, started="false")
            t("activity_start", sdk=self.api)
            self.tick(300)
            self.end(3, "USER_STOP", "stop request", frames)
        # 4. Hard timeout, duplicate Start ignored.
        self.show(self.begin(4, -1, [1], 15))
        self.start(4, 1)
        self.seconds(4, 1, 1, 2)
        t("start_ignored", reason="session_active")
        self.tick(800)
        self.end(4, "TIMEOUT", "limit 15 s", self.seconds(4, 1, 3, 12))
        # 5. Removal, then the re-added display, which nothing uses by itself.
        self.show(self.begin(5, -1, [1], 120))
        self.start(5, 1)
        frames = self.seconds(5, 1, 1, 1)
        if self.removal == "DISPLAY_REMOVED":
            t("display_removed", id=1, selected="true")
            t("presentation_display_removed", mode=self.window, display=1)
            self.end(5, "DISPLAY_REMOVED", "display listener", frames)
        else:
            # The window came detached first; the listener was gone before the display event.
            t("presentation_detach", mode=self.window, display=1, draws=frames)
            self.end(5, "DETACHED",
                     "attached=false token=false showing=true visibility=0 draws=%d size=800x480" % frames,
                     frames, detach=False)
            t("presentation_onstop", mode=self.window, display=1)
        t("display_added", id=2)
        self.tick(3200)
        # 6 to 8. Repeated Start and Stop.
        for index in (6, 7, 8):
            self.show(self.begin(index, -1, [2], 60))
            self.start(index, 2)
            self.tick(700)
            self.sample(index, 2, 2)
            self.end(index, "USER_STOP", "stop request", 2)
        # Two displays: ambiguous, then the chosen one, then an id that is not there.
        t("display_removed", id=2, selected="false")
        t("display_added", id=3)
        t("display_added", id=4)
        self.begin(9, -1, [3, 4], 60, numbers=[1, 2])
        self.show(self.begin(10, 3, [3, 4], 60, numbers=[1, 2]))
        self.start(10, 3)
        self.tick(1500)
        self.sample(10, 3, 2)
        self.end(10, "USER_STOP", "stop request", 2)
        self.begin(11, 999, [3, 4], 60, numbers=[1, 2])
        t("display_removed", id=3, selected="false")
        t("display_removed", id=4, selected="false")
        t("display_added", id=5)
        # 12. The service is destroyed while rendering.
        self.show(self.begin(12, -1, [5], 120))
        self.start(12, 5)
        self.tick(600)
        self.end(12, "SERVICE_DESTROYED", "service destroyed", 1)
        t("report_pack", name="ClusterRender-R01-report-1765500123456.zip")
        t("activity_pause")

    def summary(self):
        """The app's writeSummary, counted from the timeline."""
        begun = ended = rendering = 0
        outcomes, independent, activity, other = {}, {}, {}, {}
        for line in self.lines:
            name = line.split(" ")[2]
            if name == "session_begin":
                begun += 1
            elif name == "session_rendering":
                rendering += 1
            elif name == "session_end":
                ended += 1
                bump(outcomes, ve.fields(line)["outcome"])
            elif name == "presentation_show":
                info = ve.fields(line)
                if info.get("result") in ("ok", "rejected"):
                    bump({"SERVICE": independent, "ACTIVITY": activity}.get(info.get("mode"), other),
                         info["result"])
        text = (f"version=R01\nstatus={'COMPLETE' if begun == ended else 'PARTIAL'}\nsessions={begun}"
                f"\ninterrupted_sessions={begun - ended}\nreached_rendering={rendering}"
                f"\noutcomes={ve.counts(outcomes)}\nindependent_window={ve.counts(independent)}"
                f"\nactivity_window={ve.counts(activity)}")
        if other:
            text += f"\nunclassified_window={ve.counts(other)}"
        return text + (
            f"\nsummary=会话 {begun} 个 · 中断 {begun - ended} 个 · 进入渲染 {rendering} 个 · 服务独立窗口 "
            f"{ve.counts(independent)} · 前台界面窗口 {ve.counts(activity)}"
            "\nRENDERING proves surface attachment and drawing only. It does not prove what the "
            "physical cluster showed, window order or ownership.\n")


def files_of(sim, api):
    files = {
        "README.txt": README,
        "hardware.txt": (f"version=R01\nSDK={api}\nrelease=4.2.2\nmanufacturer=unknown\nmodel=sdk"
                         "\nABIs=armeabi-v7a,armeabi\nboard=goldfish\nhardware=goldfish\n").encode(),
        "display-inventory.txt": ("\n".join(line for block in sim.blocks for line in block) + "\n").encode(),
        "timeline.txt": ("\n".join(sim.lines) + "\n").encode(),
        "report-summary.txt": sim.summary().encode(),
        "report-complete.txt": b"version=R01\n",
        "test-payload.bin": PAYLOAD,
    }
    for number in range(300):
        files[f"many/part-{number}.txt"] = f"test {number}\n".encode()
    for index, (text, wall) in sim.sessions.items():
        files[f"sessions/{index:03d}-{wall}.txt"] = text.encode()
    return files


def pack(files, lies=None, unlisted=None, comment=b"", zip64=False, manifest_edit=None):
    """A ZIP in the app's order and manifest format. `lies` are written but not what the
    manifest hashed; `unlisted` entries are not in the manifest at all."""
    lies, unlisted = lies or {}, unlisted or {}
    order = []

    def walk(prefix):
        for name in sorted({name[len(prefix):].split("/")[0] for name in files if name.startswith(prefix)}):
            path = prefix + name
            if path in files:
                order.append(path)
            else:
                walk(path + "/")

    walk("")
    manifest = "SHA256  BYTES  PATH\n" + "".join(
        f"{sha(files[path])}  {len(files[path])}  {path}\n" for path in order)
    if manifest_edit:
        manifest = manifest_edit(manifest)
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as archive:
        for path in order + [ve.MANIFEST]:
            data = manifest.encode() if path == ve.MANIFEST else lies.get(path, files[path])
            info = zipfile.ZipInfo(path, (2026, 12, 12, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            if zip64:
                with archive.open(info, "w", force_zip64=True) as stream:
                    stream.write(data)
            else:
                archive.writestr(info, data)
        for path, data in unlisted.items():
            archive.writestr(zipfile.ZipInfo(path, (2026, 12, 12, 0, 0, 0)), data)
    if comment:
        with zipfile.ZipFile(buffer, "a") as archive:
            archive.comment = comment
    return buffer.getvalue()


def event(sim, name, n=None, has=""):
    """First line of an event with n=<n> and the given part."""
    for line in sim.lines:
        token = line.split(" ")
        if token[2] == name and has in line and (n is None or f" n={n} " in " " + " ".join(token[3:]) + " "):
            return line
    raise AssertionError(f"no {name} for session {n}")


def change(sim, line, new):
    sim.lines[sim.lines.index(line)] = new


def drop_event(sim, name, n=None, all_lines=False, has=""):
    line = event(sim, name, n, has)
    if all_lines:
        sim.lines[:] = [other for other in sim.lines if other.split(" ")[2] != name]
    else:
        sim.lines.remove(line)


def attempt(root, api, background="hidden", window="ACTIVITY", removal="DISPLAY_REMOVED",
            logged=None, mutate=None, edit_files=None, zipopts=None, result_edit=None,
            pixels_edit=None, pulled=None, seed=1):
    """Build one case in a fresh directory and run the verifier's main(). -> (failure, output)."""
    folder = Path(tempfile.mkdtemp(dir=root))
    try:
        sim = Sim(api, logged or background, window, removal, seed)
        sim.run()
        if mutate:
            mutate(sim)
        files = files_of(sim, api)
        if edit_files:
            edit_files(files)
        data = pack(files, **(zipopts or {}))
        result = (f"RENDER_PASS API={api} background={background} window={window} checks={ve.CHECKS}"
                  f" outcomes={ve.counts(sim.outcomes)} sha256={sha(data)} bytes={len(data)}"
                  f" path={REMOTE[api]}")
        text = []
        for mark in ve.MARKS:
            text += ["INSTRUMENTATION_STATUS: stream=", f"MARK {mark}", "", "INSTRUMENTATION_STATUS_CODE: 1"]
        text += ["INSTRUMENTATION_RESULT: stream=", result, "", "INSTRUMENTATION_CODE: -1"]
        if result_edit:
            text = result_edit(text)
        pixels = (f"PIXELS_PASS API={api} size=800x480 mode={background} window=400x240"
                  " baseline=red:0,green:0,blue:0,yellow:0 render=red:769,green:771,blue:768,yellow:770"
                  " stopped=red:0,green:0,blue:0,yellow:0 background=red:0,green:0,blue:0,yellow:0"
                  " explicit=left:red:769,green:771,blue:768,yellow:770")
        (folder / "evidence").mkdir()
        (folder / "evidence" / "smoke-result.txt").write_text("\n".join(text) + "\n", encoding="utf-8")
        (folder / "evidence" / "pixels.txt").write_text(pixels_edit(pixels) if pixels_edit else pixels,
                                                         encoding="utf-8")
        (folder / "delivery").mkdir()
        for name in ("HondataDash-ClusterRender-R01.apk", "ClusterRender-SmokeTest.apk"):
            (folder / "delivery" / name).write_bytes(name.encode())
        saved, before = ve.subprocess.run, os.getcwd()

        def fake_adb(argv, **options):
            assert argv[:2] == ["adb", "pull"] and argv[2] == REMOTE[api], argv
            Path(argv[-1]).write_bytes(pulled(data) if pulled else data)
            return subprocess.CompletedProcess(argv, 0)

        os.chdir(folder)
        output = io.StringIO()
        try:
            with contextlib.redirect_stdout(output):
                ve.subprocess.run = fake_adb
                ve.main(str(api))
            failure = None
        except Exception as error:  # The verifier reports every problem as an exception.
            failure = error
        finally:
            ve.subprocess.run = saved
            os.chdir(before)
        return failure, output.getvalue()
    finally:
        shutil.rmtree(folder, ignore_errors=True)


def swap_marks(text, first, second):
    a, b = text.index(f"MARK {first}"), text.index(f"MARK {second}")
    text[a], text[b] = text[b], text[a]
    return text


def session_file(sim, index, old, new):
    text, wall = sim.sessions[index]
    sim.sessions[index] = (re.sub(old, new, text), wall)


def early_restart(sim):
    """Every line from session 6 on moves 5 s closer to the end of session 5."""
    first = sim.lines.index(event(sim, "session_begin", 6))
    for number in range(first, len(sim.lines)):
        wall, elapsed, rest = sim.lines[number].split(" ", 2)
        sim.lines[number] = f"{int(wall) - 5000} {int(elapsed) - 5000} {rest}"


def retext(name, old, new):
    """Replace bytes in one report file, manifest included."""
    def edit(files):
        files[name] = files[name].replace(old, new)
    return edit


def change_event(name, old, new, n=None, has=""):
    def mutate(sim):
        line = event(sim, name, n, has)
        assert old in line, line
        change(sim, line, line.replace(old, new))
    return mutate


def first_draw_before_session(sim):
    line = event(sim, "presentation_first_draw")
    sim.lines.remove(line)
    sim.lines.insert(0, line)


def without_second_row(manifest):
    """The manifest without its first file row."""
    rows = manifest.splitlines(True)
    return "".join(rows[:1] + rows[2:])


BROKEN = [
    ("result outcomes", dict(result_edit=lambda t: [line.replace("TIMEOUT:1", "TIMEOUT:2") if line.startswith("RENDER_PASS") else line for line in t]),
     "Result line outcomes differ"),
    ("two results", dict(result_edit=lambda t: t + [next(line for line in t if line.startswith("RENDER_PASS"))]), "found 2"),
    ("failed run", dict(result_edit=lambda t: [line.replace("CODE: -1", "CODE: 0") for line in t]),
     "did not finish with RESULT_OK"),
    ("failed stream", dict(result_edit=lambda t: t[:-1] + ["RENDER_FAIL java.lang.Exception: timeout", t[-1]]),
     "did not finish with RESULT_OK"),
    ("handshake order", dict(result_edit=lambda t: swap_marks(t, "render", "stopped")), "Handshake order"),
    ("result of another api", dict(result_edit=lambda t: [line.replace("API=17", "API=25") for line in t]),
     "not 17"),
    ("result names the service window", dict(result_edit=lambda t: [line.replace("window=ACTIVITY", "window=SERVICE") for line in t]),
     "window results"),
    ("result says independent", dict(background="independent", logged="hidden"), "expected USER_STOP"),
    ("pixels of another api", dict(pixels_edit=lambda p: p.replace("API=17", "API=25")),
     "does not belong to this run"),
    ("pixels of another mode", dict(pixels_edit=lambda p: p.replace("mode=hidden", "mode=independent")),
     "does not belong to this run"),
    ("pixels refused", dict(pixels_edit=lambda p: "PIXELS_FAIL API=17 render: only 3 red marker pixels"),
     "does not belong to this run"),
    ("transfer differs", dict(pulled=lambda d: d[:-64] + bytes([d[-64] ^ 1]) + d[-63:]), "adb pull differs"),
    ("result size differs", dict(result_edit=lambda t: [re.sub(r" bytes=(\d+)", lambda m: f" bytes={int(m[1]) + 1}", line) for line in t]),
     "adb pull differs"),
    ("changed entry", dict(zipopts=dict(lies={"many/part-5.txt": b"test 5\nx"})), "Size or SHA-256 mismatch"),
    ("manifest row dropped", dict(zipopts=dict(manifest_edit=without_second_row)), "Unlisted ZIP entries"),
    ("manifest row doubled", dict(zipopts=dict(manifest_edit=lambda m: m + m.splitlines(True)[1])),
     "Invalid, duplicate or unexpected manifest row"),
    ("manifest header", dict(zipopts=dict(manifest_edit=lambda m: m.replace("SHA256  BYTES  PATH", "sha256 bytes path"))),
     "Unexpected manifest header"),
    ("unlisted entry", dict(zipopts=dict(unlisted={"many/part-300.txt": b"x"})), "Unlisted ZIP entries"),
    ("archive comment", dict(zipopts=dict(comment=b"note")), "without comment"),
    ("zip64 entry", dict(zipopts=dict(zip64=True)), "ZIP64"),
    ("case collision", dict(zipopts=dict(unlisted={"many/Part-1.txt": b"x"})), "case-colliding"),
    ("apk in report", dict(edit_files=lambda f: f.update({"tools/helper.apk": b"PK"})), "Unsafe or unexpected entry"),
    ("stray file", dict(edit_files=lambda f: f.update({"notes.txt": b"x"})), "Unexpected report contents"),
    ("small file changed", dict(edit_files=lambda f: f.update({"many/part-9.txt": b"test 9\nmore"})),
     "A small file changed"),
    ("small file missing", dict(edit_files=lambda f: f.pop("many/part-7.txt")), "small files are missing"),
    ("payload short", dict(edit_files=lambda f: f.update({"test-payload.bin": PAYLOAD[:1024]})),
     "payload is missing"),
    ("session file missing", dict(edit_files=lambda f: f.pop(next(p for p in f if p.startswith("sessions/009-")))),
     "11 session files"),
    ("hardware of another api", dict(edit_files=retext("hardware.txt", b"SDK=17", b"SDK=25")),
     "does not name this API level"),
    ("completion marker", dict(edit_files=retext("report-complete.txt", b"version=R01\n", b"v=1\n")),
     "Missing completion marker"),
    ("summary rendering", dict(edit_files=retext("report-summary.txt", b"reached_rendering=9",
                                                 b"reached_rendering=8")),
     "differs from"),
    ("summary status", dict(edit_files=retext("report-summary.txt", b"status=COMPLETE", b"status=PARTIAL")),
     "differs from"),
    ("summary unclassified", dict(edit_files=retext("report-summary.txt", b"\nsummary=",
                                                    b"\nunclassified_window=ok:1\nsummary=")),
     "differs from"),
    ("summary outcomes", dict(edit_files=retext("report-summary.txt", b"TIMEOUT:1", b"TIMEOUT:2")),
     "differs from"),
    ("session outcome", dict(mutate=lambda s: change(s, event(s, "session_end", 4),
                                                      event(s, "session_end", 4).replace("outcome=TIMEOUT", "outcome=USER_STOP"))),
     "Session 4 ended USER_STOP"),
    ("rendered on the main display", dict(mutate=lambda s: change(s, event(s, "session_rendering", 2),
                                                                   event(s, "session_rendering", 2).replace("display=1", "display=0"))),
     "Session 2 rendered on"),
    ("timeout too early", dict(mutate=lambda s: change(s, event(s, "session_end", 4),
                                                       re.sub(r"total_ms=\d+", "total_ms=9000", event(s, "session_end", 4)))),
     "did not end at its 15 s limit"),
    ("duplicate start unlogged", dict(mutate=lambda s: drop_event(s, "start_ignored", all_lines=True)),
     "No start_ignored session_active"),
    ("missing acknowledgement check", dict(mutate=lambda s: drop_event(s, "start_refused")),
     "No start_refused no_parked_ack"),
    ("start error", dict(mutate=lambda s: s.lines.insert(0, "1 1 start_error error=java.lang.RuntimeException message=x")),
     "Unexpected start_error"),
    ("session file error", dict(mutate=lambda s: s.lines.insert(0, "1 1 session_file_error error=java.io.IOException")),
     "Unexpected session_file_error"),
    ("release error", dict(mutate=lambda s: s.lines.insert(0, "1 1 presentation_release_error mode=ACTIVITY display=1")),
     "Unexpected presentation_release_error"),
    ("session file frames", dict(mutate=lambda s: session_file(s, 6, r"frames=\d+", "frames=9")),
     "disagrees with the timeline"),
    ("session file limit", dict(mutate=lambda s: session_file(s, 4, r"limit_s=\d+", "limit_s=60")),
     "another limit"),
    ("inventory block", dict(mutate=lambda s: s.blocks[2].__setitem__(2, s.blocks[2][2].replace(" usable=true", " usable=false excluded=FLAG_PRIVATE"))),
     "Inventory block 3 differs"),
    ("first draw missing", dict(mutate=lambda s: drop_event(s, "presentation_first_draw")),
     "Missing first draws"),
    ("removal unrecorded", dict(mutate=lambda s: drop_event(s, "display_removed")), "No removal of display 1"),
    ("early restart", dict(mutate=early_restart), "within 3 s"),
    ("session end missing", dict(mutate=lambda s: drop_event(s, "session_end", 12)), "sessions 1 to 12"),
    ("explicit choice logged as auto", dict(mutate=lambda s: change(s, event(s, "select_display", has="result=explicit"),
                                                                    event(s, "select_display", has="result=explicit").replace("result=explicit", "result=auto"))),
     "Session 10 display choice"),
    ("refused session drew", dict(mutate=lambda s: s.lines.insert(s.lines.index(event(s, "session_end", 1)),
                                                                   "5 5 session_rendering n=1 mode=ACTIVITY display=1")),
     "refused but opened a window"),
    ("console lifecycle missing", dict(mutate=lambda s: drop_event(s, "activity_stop", all_lines=True)),
     "Console lifecycle missing"),
    ("re-added display reused", dict(mutate=lambda s: [change(s, event(s, "session_rendering", n),
                                                             event(s, "session_rendering", n).replace("display=2", "display=1")) for n in (6, 7, 8)]),
     "Session 6 rendered on"),
    ("render samples missing", dict(mutate=lambda s: drop_event(s, "render_sample", all_lines=True)),
     "Missing first draws or render samples"),
    ("second failure code", dict(result_edit=lambda t: t + ["INSTRUMENTATION_CODE: 0"]),
     "did not finish with RESULT_OK"),
    ("wrong usable display", dict(mutate=change_event("session_rendering", "display=3", "display=4", n=10)),
     "target differs from selection"),
    ("wrong explicit request", dict(mutate=change_event("session_begin", "select=3", "select=4", n=10)),
     "target differs from selection"),
    ("selected primary", dict(mutate=change_event("select_display", "display=3", "display=0", has="result=explicit")),
     "target differs from selection"),
    ("first draw on primary", dict(mutate=change_event("presentation_first_draw", "display=1", "display=0")),
     "inconsistent render evidence"),
    ("first draw outside session", dict(mutate=first_draw_before_session), "Missing first draws"),
    ("all samples detached", dict(edit_files=retext("timeline.txt", b"attached=true", b"attached=false")),
     "Missing first draws or render samples"),
    ("sample from another session", dict(mutate=change_event("render_sample", "n=2 ", "n=7 ", n=2)),
     "another session's samples"),
    ("inventory size", dict(edit_files=retext("display-inventory.txt", b"size=800x480", b"size=10x10")),
     "Inventory block 1 differs"),
    ("conflicting status", dict(edit_files=retext("report-summary.txt", b"status=COMPLETE",
                                                 b"status=COMPLETE\nstatus=PARTIAL")),
     "Duplicate summary field status"),
]


def main():
    ok = True
    root = Path(tempfile.mkdtemp(prefix="export-"))
    try:
        # (api, background, window, removal): the combinations the emulator may report.
        for api, background, window, removal in (
                (17, "hidden", "ACTIVITY", "DISPLAY_REMOVED"), (25, "hidden", "ACTIVITY", "DETACHED"),
                (17, "independent", "SERVICE", "DISPLAY_REMOVED"),
                (25, "independent", "ACTIVITY", "DETACHED"),
                (25, "hidden", "SERVICE", "DETACHED")):
            failure, output = attempt(root, api, background, window, removal)
            summary = json.loads(output[len("PYTHON_PASS "):]) if output.startswith("PYTHON_PASS ") else {}
            passed = (failure is None and summary.get("files") == 320 and summary.get("api") == str(api)
                      and summary.get("background") == background and summary.get("window") == window
                      and summary.get("outcomes") and len(summary.get("sha256", "")) == 64)
            ok &= passed
            print(("PASS" if passed else "FAIL"), "accept", api, background, window, removal,
                  output.strip()[:230] if passed else f"{type(failure).__name__}: {failure}")
        for name, kwargs, refusal in BROKEN:
            failure, output = attempt(root, 17, **kwargs)
            passed = failure is not None and refusal in str(failure)
            ok &= passed
            print(("PASS" if passed else "FAIL"), "refuse", name,
                  f"{type(failure).__name__}: {failure}"[:230] if failure else "ACCEPTED: " + output.strip()[:120])
    finally:
        shutil.rmtree(root, ignore_errors=True)
    print("ALL_PASS" if ok else "SOME_FAILED")
    sys.exit(0 if ok else 1)


main()
