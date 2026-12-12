package io.github.qizhi.clusterrendertest;

import java.io.*;
import java.util.*;

import static io.github.qizhi.clusterrendertest.MainActivity.*;

/** Deterministic faults on an isolated small report. No physical USB device is assumed. */
final class StorageCases {
    private enum Fault { SPACE, INTERRUPT, UNPLUG, FILE_SYNC, TEMP_HASH, RENAME, DIRECTORY_SYNC, FINAL_HASH }

    private static final class FaultStorage extends Storage {
        final Fault fault;
        boolean reached;
        FaultStorage(Fault fault) { this.fault = fault; }

        @Override long usableSpace(File folder) {
            if (fault == Fault.SPACE) { reached = true; return 1; }
            return super.usableSpace(folder);
        }

        @Override void write(InputStream in, FileOutputStream out, long size, File folder) throws IOException {
            if (fault == Fault.INTERRUPT || fault == Fault.UNPLUG) {
                out.write(in.read());
                reached = true;
                if (fault == Fault.INTERRUPT) throw new InterruptedIOException("interrupted transfer");
                throw new IOException("simulated USB disconnect during write");
            }
            super.write(in, out, size, folder);
        }

        @Override void flushFile(FileOutputStream out) throws IOException {
            if (fault == Fault.FILE_SYNC) { reached = true; throw new SyncFailedException("file sync"); }
            super.flushFile(out);
        }

        @Override void publish(File tmp, File dst) throws IOException {
            if (fault == Fault.RENAME) { reached = true; throw new IOException("rename"); }
            super.publish(tmp, dst);
        }

        @Override void flushFolder(File folder) throws Exception {
            if (fault == Fault.DIRECTORY_SYNC) { reached = true; throw new SyncFailedException("directory sync"); }
            super.flushFolder(folder);
        }

        @Override void validate(File file, long size, String expected, boolean published) throws Exception {
            if (fault == (published ? Fault.FINAL_HASH : Fault.TEMP_HASH)) {
                try (RandomAccessFile data = new RandomAccessFile(file, "rw")) {
                    int original = data.read();
                    data.seek(0);
                    data.write(original ^ 1);
                }
                reached = true;
            }
            super.validate(file, size, expected, published);
        }
    }

    private static void require(boolean ok, String detail) throws IOException {
        if (!ok) throw new IOException("Storage test: " + detail);
    }

    private static void checkMounts() throws Exception {
        String table = "66 23 8:1 / /mnt/usbdrive1 rw,relatime - vfat /dev/block/vold/8:1 rw\n"
            + "67 23 8:2 / /mnt/usbdrive2 ro,relatime - vfat /dev/block/vold/8:2 rw\n"
            + "68 23 8:3 / /storage/usbdisk rw - fuse /dev/fuse ro\n";
        Map<String, String> mounts = Storage.readMounts(new BufferedReader(new StringReader(table)), true);
        require(mounts.size() == 1 && mounts.containsKey("/mnt/usbdrive1"), "mountinfo rw checks");
        String legacy = "/dev/block/sda1 /storage/udisk vfat rw,dirsync 0 0\n/dev/block/sda2 /mnt/usbdrive1 vfat ro 0 0\n";
        mounts = Storage.readMounts(new BufferedReader(new StringReader(legacy)), false);
        require(mounts.size() == 1 && mounts.containsKey("/storage/udisk"), "legacy rw checks");
        require(Storage.usbName("/mnt/usbdrive1") && Storage.usbName("/storage/usb_storage")
            && !Storage.usbName("/storage/emulated/0") && !Storage.usbName("/storage/1234-ABCD"), "USB classification");
    }

    // A different volume appears at the same path, with its own file of the same name.
    // Replace a sandbox directory only; no real mount or USB setting is touched.
    private static void replacedVolume(File root, File src, String hash, boolean afterPublish) throws Exception {
        File mount = new File(root, "mount-" + afterPublish);
        File old = new File(root, "removed-" + afterPublish);
        require(mount.mkdir(), "sandbox volume");
        String name = src.getName() + (afterPublish ? "" : ".part");
        File replacement = new File(mount, name);
        Storage storage = new Storage() {
            @Override void requireMount(File folder, String id) throws IOException {
                if (!"original".equals(id) || old.isDirectory()) throw new IOException("volume changed");
            }

            @Override void validate(File file, long size, String expected, boolean published) throws Exception {
                super.validate(file, size, expected, published);
                if (published != afterPublish) return;
                require(mount.renameTo(old) && mount.mkdir(), "swap volume");
                writeFile(replacement, "replacement media");
            }
        };
        try {
            storage.save(src, mount, hash, "original");
            throw new AssertionError("replaced volume accepted");
        } catch (IOException expected) {
            require(expected.toString().contains("volume changed"), "unrelated mount failure");
        }
        require(replacement.isFile() && replacement.length() == 17, "deleted replacement file");
        require(digest(new File(old, name)).equals(hash) && digest(src).equals(hash), "old volume or source altered");
    }

    static void run(File sandbox) throws Exception {
        checkMounts();
        File root = new File(sandbox, "storage-" + UUID.randomUUID());
        File raw = new File(root, "session-1");
        writeFile(new File(raw, "timeline.txt"), "1 2 session_begin n=1 duration=60\n"
                + "3 4 session_end n=1 outcome=USER_STOP mode=ACTIVITY display=1 frames=1 total_ms=2 render_ms=1\n");
        writeFile(new File(raw, "sessions/001-3.txt"), "index=1\noutcome=USER_STOP\nmode=ACTIVITY\n"
                + "display=1\nframes=1\ntotal_ms=2\nrender_ms=1\nlimit_s=60\n");
        writeFile(new File(raw, "payload.txt"), "small test payload\n");
        File src = ReportZip.pack(raw);
        String sourceHash = digest(src);
        replacedVolume(root, src, sourceHash, false);
        replacedVolume(root, src, sourceHash, true);
        File missing = new File(root, "no-mount");
        try {
            new Storage().save(src, missing, sourceHash, "not-mounted");
            throw new AssertionError("absent mount accepted");
        } catch (IOException expected) {
            require(!missing.exists(), "created fake mount");
        }
        File badFolder = new File(root, "regular-file");
        writeFile(badFolder, "keep");
        try {
            Storage.saveVerified(src, badFolder, sourceHash);
            throw new AssertionError("non-directory accepted");
        } catch (IOException expected) {
            require(badFolder.length() == 4, "invalid directory overwritten");
        }

        // An unrelated writer can finish a file while our temporary file is still being checked.
        File raceFolder = new File(root, "race");
        Storage concurrent = new Storage() {
            @Override void publish(File tmp, File dst) throws IOException {
                writeFile(dst, "other");
                super.publish(tmp, dst);
            }
        };
        try {
            concurrent.save(src, raceFolder, sourceHash, null);
            throw new AssertionError("overwrote a new file at publish");
        } catch (IOException expected) {
            require(new File(raceFolder, src.getName()).length() == 5 && raceFolder.list().length == 1,
                    "late conflict or cleanup");
        }

        File folder = new File(root, "target");
        File priorPart = new File(folder, src.getName() + ".part");
        writeFile(priorPart, "do not touch");
        String partHash = digest(priorPart);
        File previous = new File(Storage.saveVerified(src, folder, sourceHash));
        require(!previous.getName().equals(src.getName()), "reused a reserved name");
        File again = new File(Storage.saveVerified(src, folder, sourceHash));
        require(!previous.equals(again) && previous.isFile(), "name collision");
        Set<String> before = new HashSet<>(Arrays.asList(folder.list()));
        require(before.size() == 3, "unexpected files after repeat save");
        for (Fault fault : Fault.values()) {
            FaultStorage storage = new FaultStorage(fault);
            try {
                storage.save(src, folder, sourceHash, null);
                throw new AssertionError("accepted " + fault);
            } catch (IOException expected) {
                require(storage.reached, "failed before fault " + fault + " " + expected);
            }
            require(before.equals(new HashSet<>(Arrays.asList(folder.list()))), "leftovers " + fault);
            require(sourceHash.equals(digest(src)) && sourceHash.equals(digest(previous))
                && sourceHash.equals(digest(again)) && partHash.equals(digest(priorPart)), "changed previous files " + fault);
        }
        android.util.Log.i("ClusterRender", "STORAGE_PASS simulated " + Arrays.toString(Fault.values())
            + ", mount selection, absent volume, replacement before/after publish, non-directory, repeated export, original files intact");
    }
}
