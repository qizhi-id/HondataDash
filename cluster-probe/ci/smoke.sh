#!/usr/bin/env bash
# Run the whole test in one shell. The emulator action runs script lines separately.
set -euo pipefail
mkdir -p evidence
if [[ $1 == configure ]]; then
  config="${ANDROID_AVD_HOME:?}/probe.avd/config.ini"
  sed -i -E '/^hw\.lcd\.(width|height|density)[[:space:]]*=/d' "$config"
  printf '\nhw.lcd.width=800\nhw.lcd.height=480\nhw.lcd.density=160\n' >> "$config"
  exit 0
fi

[[ $1 == run && ${ANDROID_SERIAL:?} =~ ^emulator-[0-9]+$ ]]
[[ ${PROBE_API:?} == 17 || $PROBE_API == 25 ]]
collect_logs() {
  timeout 20s adb logcat -d -s ClusterProbe:V AndroidRuntime:E '*:S' > evidence/smoke-logcat.txt || true
  timeout 10s adb shell df > evidence/storage-after.txt || true
}
trap collect_logs EXIT
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = "$PROBE_API"
adb shell df > evidence/storage-before.txt
if (( PROBE_API >= 23 )); then
  # Legacy Android needs the full storage group at process start for a writable mount.
  adb install -r -g delivery/HondataDash-ClusterProbe-R04.apk
else
  adb install -r delivery/HondataDash-ClusterProbe-R04.apk
fi
adb install -r delivery/ClusterProbe-SmokeTest.apk
adb shell dumpsys package io.github.qizhi.clusterprobe.r04 | grep -E 'permission\.(WRITE|READ)_EXTERNAL_STORAGE' > evidence/storage-grants.txt || true

# Never interpret device output as runner commands, shell input or environment.
timeout 25m adb shell am instrument -w -r \
  io.github.qizhi.clusterprobe.r04.test/io.github.qizhi.clusterprobe.ProbeSmoke \
  > evidence/smoke-result.txt 2>&1
python3 cluster-probe/ci/verify_export.py "$PROBE_API"
for name in home packing saved; do
  adb pull "/sdcard/Android/data/io.github.qizhi.clusterprobe.r04/files/$name.png" "evidence/$name.png"
done
python3 -m zipfile -t transfer/report.zip > evidence/python-zipfile.txt
unzip -t transfer/report.zip > evidence/unzip-test.txt
cp transfer/verified.json evidence/
