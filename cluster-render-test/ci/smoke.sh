#!/usr/bin/env bash
# Run the whole test in one shell. The emulator action runs script lines separately.
# The test prints "MARK <step>" and waits. Each answer follows the emulator's display change of that step.
set -euo pipefail
mkdir -p evidence
if [[ $1 == configure ]]; then
  config="${ANDROID_AVD_HOME:?}/render.avd/config.ini"
  sed -i -E '/^hw\.lcd\.(width|height|density)[[:space:]]*=/d' "$config"
  # Same panel size as the two head-unit displays.
  printf '\nhw.lcd.width=800\nhw.lcd.height=480\nhw.lcd.density=160\n' >> "$config"
  exit 0
fi

[[ $1 == run && ${ANDROID_SERIAL:?} =~ ^emulator-[0-9]+$ ]]
[[ ${RENDER_API:?} == 17 || $RENDER_API == 25 ]]
PKG=io.github.qizhi.clusterrendertest.r01
SIGNAL=io.github.qizhi.clusterrendertest.SIGNAL
OVERLAY=800x480/160
collect_logs() {
  timeout 20s adb logcat -d -s ClusterRender:V AndroidRuntime:E '*:S' > evidence/smoke-logcat.txt || true
  timeout 20s adb shell dumpsys display > evidence/display-after.txt || true
}
trap collect_logs EXIT
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = "$RENDER_API"
# Which renderer the guest uses, for reading the screenshots.
adb shell getprop | grep -E 'qemu\.gles|ro\.hardware\.(egl|gralloc)' | tr -d '\r' > evidence/gl-props.txt || true

# Emulator-only test environment: keep the screen on and start without a simulated display.
# Android 4.2 has no "settings delete"; an empty value removes every simulated display.
adb shell svc power stayon true
adb shell settings put system screen_off_timeout 2147483647
adb shell "settings put global overlay_display_devices ''"
if (( RENDER_API >= 23 )); then
  # Legacy Android needs the full storage group at process start for a writable mount.
  adb install -r -g delivery/HondataDash-ClusterRender-R01.apk
else
  adb install -r delivery/HondataDash-ClusterRender-R01.apk
fi
adb install -r delivery/ClusterRender-SmokeTest.apk
# pm path names a single, unsplit APK on both test images. Pull it back before instrumentation.
check_install() {
  local path copy
  path=$(adb shell pm path "$1" | tr -d '\r')
  [[ $path =~ ^package:/data/app/[A-Za-z0-9._/-]+\.apk$ ]]
  copy=$(mktemp)
  adb pull "${path#package:}" "$copy" >&2
  cmp "delivery/$2" "$copy"
  printf '%s  %s\n' "$(sha256sum "$copy" | cut -d' ' -f1)" "$2"
  rm -- "$copy"
}
check_install "$PKG" HondataDash-ClusterRender-R01.apk > evidence/installed.txt
check_install "$PKG.test" ClusterRender-SmokeTest.apk >> evidence/installed.txt
(cd delivery && sha256sum -c --strict ../evidence/installed.txt)
adb shell dumpsys package "$PKG" | grep -E 'permission\.(WRITE|READ)_EXTERNAL_STORAGE' > evidence/storage-grants.txt || true

# Never interpret device output as runner commands, shell input or environment.
timeout 25m adb shell am instrument -w -r \
  "$PKG.test/io.github.qizhi.clusterrendertest.ClusterRenderSmoke" \
  > evidence/smoke-result.txt 2>&1 &
instrument=$!
wait_mark() {
  local waited=0
  until tr -d '\r' < evidence/smoke-result.txt | grep -q -x -F -- "MARK $1"; do
    if ! kill -0 "$instrument" 2>/dev/null; then echo "test ended before MARK $1"; exit 1; fi
    (( ++waited < 140 )) || { echo "no MARK $1 within 140 s"; exit 1; }
    sleep 1
  done
}
answer() { adb shell am broadcast -a "$SIGNAL" --es token "$1" > "evidence/answer-$1.txt"; }
shot() {
  # Two captures of the same moment: the guest's own, and the display the emulator shows.
  adb shell screencap -p "/sdcard/$1.png"
  adb pull "/sdcard/$1.png" "evidence/guest-$1.png"
  adb shell rm "/sdcard/$1.png"
  python3 cluster-render-test/ci/host_shot.py "$ANDROID_SERIAL" "evidence/emulator-$1.png" | tee -a evidence/host-console.txt
}

wait_mark nodisplay            # no presentation display: refused, no window
answer nodisplay
wait_mark add1
adb shell settings put global overlay_display_devices "$OVERLAY"
answer add1
wait_mark baseline             # display present, no window yet
sleep 1
shot baseline
adb shell dumpsys display > evidence/display-baseline.txt
answer baseline
wait_mark render               # test pattern on the simulated display
sleep 1
shot render
adb shell dumpsys display > evidence/display-render.txt
adb shell dumpsys window > evidence/window-render.txt
answer render
wait_mark stopped              # explicit Stop cleared the pattern
sleep 1
shot stopped
adb shell dumpsys window > evidence/window-stopped.txt
answer stopped
wait_mark background           # console moved to the back
sleep 1
shot background
adb shell dumpsys window > evidence/window-background.txt
adb shell dumpsys activity > evidence/activity-background.txt
answer background
wait_mark remove               # display removed, then re-added: no automatic restart
adb shell "settings put global overlay_display_devices ''"
answer remove
wait_mark readd
adb shell settings put global overlay_display_devices "$OVERLAY"
answer readd
wait_mark multi                # two displays are ambiguous until one is chosen
adb shell "settings put global overlay_display_devices '$OVERLAY;$OVERLAY'"
answer multi
wait_mark explicit
sleep 1
shot explicit
adb shell dumpsys window > evidence/window-explicit.txt
answer explicit
wait_mark single
adb shell settings put global overlay_display_devices "$OVERLAY"
answer single
wait "$instrument"

# On this emulator the Android 4.2 guest fills its screencap buffer with zeros while its GPU is
# emulated, so its own captures are evidence only. The emulator's display is measured on both.
python3 cluster-render-test/ci/verify_pixels.py "$RENDER_API" emulator | tee evidence/pixels.txt
if (( RENDER_API >= 23 )); then
  python3 cluster-render-test/ci/verify_pixels.py "$RENDER_API" guest | tee evidence/pixels-guest.txt
fi
python3 cluster-render-test/ci/verify_export.py "$RENDER_API"
python3 cluster-render-test/ci/verify_windows_display.py "$RENDER_API" | tee evidence/window-check.txt
for name in console saved; do
  adb pull "/sdcard/Android/data/$PKG/files/$name.png" "evidence/$name.png"
done
python3 -m zipfile -t transfer/report.zip > evidence/python-zipfile.txt
unzip -t transfer/report.zip > evidence/unzip-test.txt
cp transfer/verified.json evidence/
# Launch the test in a fresh process without clearing app storage or starting a new render.
timeout 3m adb shell am instrument -w -r -e phase restart \
  "$PKG.test/io.github.qizhi.clusterrendertest.ClusterRenderSmoke" \
  | tr -d '\r' > evidence/restart.txt
grep -Fx "RESTART_PASS API=$RENDER_API idle stale-refused repacked" evidence/restart.txt
grep -Fx 'INSTRUMENTATION_CODE: -1' evidence/restart.txt
