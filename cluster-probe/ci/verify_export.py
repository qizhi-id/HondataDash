"""Pull only the public Download export from the instrumented emulator."""
import hashlib
import json
from pathlib import Path
import re
import stat
import subprocess
import sys
import zipfile

MANIFEST = "SHA256-MANIFEST.txt"
STAGES = ("原厂导航", "达芬奇动态仪表", "CarPlay＋达芬奇", "CarPlay＋原厂仪表")
RESULT = re.compile(
    r"(?:INSTRUMENTATION_RESULT: stream=)?SMOKE_PASS API=(17|25) checks=\S+ "
    r"sha256=([0-9a-f]{64}) bytes=([1-9][0-9]*) path=("
    r"/(?:sdcard|mnt/sdcard|storage/(?:sdcard0|self/primary|emulated/(?:0|legacy)))"
    r"/Download/ClusterProbe-R04-[A-Za-z0-9_-]+\.zip)"
)


def export_result(raw, api):
    lines = raw.replace(b"\r", b"").decode("utf-8").splitlines()
    matches = [match for line in lines if (match := RESULT.fullmatch(line))]
    if (len(matches) != 1 or matches[0][1] != api
            or lines.count("INSTRUMENTATION_CODE: -1") != 1
            or any("SMOKE_FAIL" in line or "INSTRUMENTATION_FAILED" in line for line in lines)):
        raise ValueError("No unique successful public Download export. See smoke-result.txt.")
    _, digest, size, remote = matches[0].groups()
    return digest, int(size), remote


def sha256(stream):
    h = hashlib.sha256()
    for block in iter(lambda: stream.read(128 * 1024), b""):
        h.update(block)
    return h.hexdigest()


def verify_zip(path, api):
    with zipfile.ZipFile(path) as archive:
        names = archive.namelist()
        if len(set(name.casefold() for name in names)) != len(names):
            raise ValueError("Duplicate or case-colliding names")
        for info in archive.infolist():
            parts = info.filename.split("/")
            if (stat.S_ISLNK(info.external_attr >> 16)
                    or any(not part or part.endswith((".", " ")) or re.search(r'[<>:"\\|?*\x00-\x1f]', part)
                           for part in parts)
                    or parts[0].lower() == "apks" or info.filename.lower().endswith(".apk")):
                raise ValueError("Unsafe or unexpected APK entry")

        if archive.getinfo(MANIFEST).file_size > 4 * 1024**2:
            raise ValueError("Oversized manifest")
        manifest = archive.read(MANIFEST)
        header, *rows = manifest.decode("utf-8").splitlines()
        if header != "SHA256  BYTES  PATH":
            raise ValueError("Unexpected manifest header")
        remaining = set(names) - {MANIFEST}
        for line in rows:
            match = re.fullmatch(r"([0-9a-f]{64})  ([0-9]+)  (.+)", line)
            if not match or match[3] not in remaining:
                raise ValueError("Invalid, duplicate or unexpected manifest row")
            digest, size, name = match.groups()
            remaining.remove(name)
            with archive.open(name) as stream:  # Read through EOF, including zipfile's CRC check.
                if archive.getinfo(name).file_size != int(size) or sha256(stream) != digest:
                    raise ValueError(f"Size or SHA-256 mismatch for {name!r}")
        if remaining:
            raise ValueError("Unlisted ZIP entries")

        coverage = archive.read("coverage.txt").decode("utf-8").splitlines()
        timeline = archive.read("timeline.txt").decode("utf-8")
        if (f"SDK={api}" not in archive.read("hardware.txt").decode("utf-8").splitlines()
                or "static-success=true" not in coverage or "APK export requested=false" not in coverage
                or b"not requested" not in archive.read("root-status.txt")
                or "capture-complete.txt" not in names or "RECOVERED_PARTIAL.txt" in names
                or not archive.getinfo("packages_inventory.txt").file_size
                or any(f"marker {stage}" not in timeline for stage in STAGES)
                or archive.getinfo("test-large-payload.bin").file_size < 32 * 1024**2):
            raise ValueError("Missing expected SDK, stage, inventory, static pass or large fixture; "
                             "only the APK-off, non-Root emulator session may be transferred")
        return len(names), hashlib.sha256(manifest).hexdigest()


def main(api):
    digest, size, remote = export_result(Path("evidence/smoke-result.txt").read_bytes(), api)
    path = Path("transfer/report.zip")
    path.parent.mkdir()
    subprocess.run(["adb", "pull", remote, str(path)], check=True, timeout=180)
    with path.open("rb") as stream:
        if path.stat().st_size != size or sha256(stream) != digest:
            raise ValueError("adb pull differs from Android's verified public file")
    files, manifest_hash = verify_zip(path, api)
    with Path("delivery/HondataDash-ClusterProbe-R04.apk").open("rb") as stream:
        apk_hash = sha256(stream)
    summary = dict(api=api, apk_sha256=apk_hash, path=remote, bytes=size, sha256=digest,
                   files=files, manifest_sha256=manifest_hash)
    path.with_name("verified.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")
    print("PYTHON_PASS", json.dumps(summary))


if __name__ == "__main__":
    main(sys.argv[1])
