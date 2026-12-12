#!/usr/bin/env bash
# Host-only round trip from the emulator's already verified public export.
# Only the fresh regular image in RUNNER_TEMP is ever mounted.
set -euo pipefail
root=$(mktemp -d "$RUNNER_TEMP/render-volume-XXXXXXXX")
img="$root/test.img"
volume="$root/volume"
mkdir "$volume"
"$ANDROID_HOME/emulator/mksdcard" 320M "$img"
test -f "$img"
# mksdcard's FAT32 boot record, then kernel filesystem detection.
test "$(dd if="$img" bs=1 skip=82 count=5 status=none)" = FAT32
test "$(blkid -p -o value -s TYPE "$img")" = vfat
cleanup() {
    if mountpoint -q "$volume"; then sudo umount "$volume"; fi
}
trap cleanup EXIT
sudo mount -t vfat -o "loop,rw,nosuid,nodev,noexec,uid=$(id -u),gid=$(id -g)" "$img" "$volume"
mountpoint -q "$volume"
file="$volume/ClusterRender-R01-report.zip"
cp transfer/report.zip "$file.part"
sync "$file.part"
cmp transfer/report.zip "$file.part"
mv "$file.part" "$file"
sync -f "$volume"
sudo umount "$volume"
sudo mount -t vfat -o loop,ro,nosuid,nodev,noexec "$img" "$volume"
mountpoint -q "$volume"
cmp transfer/report.zip "$file"
unzip -tq "$file"
echo "FAT32_PASS host loopback, unmounted and remounted read-only $(sha256sum "$file" | cut -d' ' -f1)"
sudo umount "$volume"
