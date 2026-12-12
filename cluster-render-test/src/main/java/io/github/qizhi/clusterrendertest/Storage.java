package io.github.qizhi.clusterrendertest;

import android.os.Build;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;

import static io.github.qizhi.clusterrendertest.MainActivity.*;

/** Direct file exports. The caller owns the internal report throughout the operation. */
class Storage {
    static String saveVerified(File src, File folder) throws Exception {
        verifyZip(src, true, 0, 10);
        return saveVerified(src, folder, hash(src, 10, 15, "校验源报告"));
    }

    static String saveVerified(File src, File folder, String expectedHash) throws Exception {
        return new Storage().save(src, folder, expectedHash, null);
    }

    static String saveUsb(File src) throws Exception {
        verifyZip(src, true, 0, 10);
        return saveUsb(src, hash(src, 10, 15, "校验源报告"));
    }

    static String saveUsb(File src, String expectedHash) throws Exception {
        progress("查找已挂载的可写 U 盘", -1);
        Map<String, String> volumes = mounts();
        Set<String> paths = new LinkedHashSet<>();
        paths.add("/mnt/usbdrive1");
        paths.add("/mnt/usbdrive2");
        paths.add("/mnt/usbdrive3");
        paths.add("/mnt/usb_storage");
        paths.add("/mnt/udisk");
        paths.add("/storage/udisk");
        for (String path : volumes.keySet()) {
            if (usbName(path) || usbBlockDevice(path, volumes)) paths.add(path);
        }
        for (String path : paths) {
            File folder = new File(path);
            if (!folder.isDirectory() || !folder.canWrite()) continue;
            String id = volumes.get(folder.getCanonicalPath());
            if (id != null) return new Storage().save(src, folder, expectedHash, id);
        }
        throw new IOException("未找到可确认挂载且可写的 U 盘，请检查设备或另选保存位置");
    }

    private static final Pattern USB_PATH = Pattern.compile(
        "^/(?:mnt|storage)/(?:usb(?:drive|disk|_storage|storage|_disk|_otg|host|_host)?|udisk|otg)[-_]?[0-9]*(?:/[a-z][a-z0-9_-]*)?$",
        Pattern.CASE_INSENSITIVE);

    static boolean usbName(String path) {
        return USB_PATH.matcher(path).matches();
    }

    // A FAT UUID alone cannot distinguish USB from a removable SD card.
    private static boolean usbBlockDevice(String path, Map<String, String> volumes) {
        if (!path.matches("/storage/[a-fA-F0-9]{4}-[a-fA-F0-9]{4}")) return false;
        String backing = volumes.get("/mnt/media_rw/" + new File(path).getName());
        String source = backing == null ? volumes.get(path) : backing;
        String dev = source.substring(source.lastIndexOf(' ') + 1);
        if (!dev.matches("/dev/block/vold/(public:)?[0-9]+[:,][0-9]+")) return false;
        String number = dev.substring(dev.lastIndexOf('/') + 1).replace("public:", "").replace(',', ':');
        try {
            return new File("/sys/dev/block/" + number).getCanonicalPath().matches(".*/usb[0-9]+/.*");
        } catch (IOException | SecurityException inaccessible) {
            return false;
        }
    }

    // Retain the mount ID as well as its source to detect unplug/remount at the same path.
    private static Map<String, String> mounts() throws IOException {
        try (InputStream in = new FileInputStream("/proc/self/mountinfo")) {
            return readMounts(new BufferedReader(new InputStreamReader(in, UTF8)), true);
        } catch (IOException inaccessible) {
            try (InputStream in = new FileInputStream("/proc/mounts")) {
                return readMounts(new BufferedReader(new InputStreamReader(in, UTF8)), false);
            }
        }
    }

    static Map<String, String> readMounts(BufferedReader reader, boolean detailed) throws IOException {
        Map<String, String> result = new LinkedHashMap<>();
        String line;
        while ((line = reader.readLine()) != null) {
            String[] fields = line.split(" +");
            int pathIndex = detailed ? 4 : 1, optionIndex = detailed ? 5 : 3;
            int separator = detailed ? Arrays.asList(fields).indexOf("-") : -1;
            if (fields.length <= optionIndex || (detailed && (separator < 6 || separator + 3 >= fields.length))) continue;
            String path = fields[pathIndex].replace("\\040", " ").replace("\\134", "\\");
            result.remove(path);
            if (!Arrays.asList(fields[optionIndex].split(",")).contains("rw")) continue;
            if (detailed && !Arrays.asList(fields[separator + 3].split(",")).contains("rw")) continue;
            String id = detailed ? fields[0] + " " + fields[2] + " " + fields[separator + 2] : fields[0];
            result.put(path, id);
        }
        return result;
    }

    void requireMount(File folder, String id) throws IOException {
        if (id != null && !id.equals(mounts().get(folder.getCanonicalPath()))) {
            throw new IOException("U 盘已移除、重新挂载或转为只读：" + folder);
        }
    }

    long usableSpace(File folder) { return folder.getUsableSpace(); }

    void write(InputStream in, FileOutputStream out, long size, File folder) throws IOException {
        copyProgress(in, out, size, 15, 47, "写入 " + folder);
    }

    void flushFile(FileOutputStream out) throws IOException {
        out.flush();
        out.getFD().sync();
    }

    void publish(File tmp, File dst) throws IOException {
        if (dst.exists() || !tmp.renameTo(dst)) throw new IOException("发布失败或目标重名：" + dst);
    }

    void flushFolder(File folder) throws Exception { syncDirectory(folder); }

    void validate(File file, long size, String expected, boolean published) throws Exception {
        String phase = published ? "校验最终文件" : "校验临时文件";
        if (file.length() != size || !expected.equals(hash(file, published ? 73 : 47, published ? 85 : 59, phase))) {
            throw new IOException(phase + "失败，文件大小或 SHA256 不符");
        }
        verifyZip(file, true, published ? 85 : 59, published ? 99 : 73);
    }

    String save(File src, File folder, String expected, String mount) throws Exception {
        long size = src.length();
        if (!src.isFile() || size <= 0 || !src.getName().endsWith(".zip")) throw new IOException("源报告无效");
        progress("检查目标位置 " + folder, -1);
        requireMount(folder, mount);
        if (mount == null && !folder.isDirectory() && !folder.mkdirs() && !folder.isDirectory()) {
            throw new IOException("无法创建保存目录：" + folder);
        }
        if (!folder.isDirectory() || !folder.canWrite()) throw new IOException("目录不可写：" + folder);
        long available = usableSpace(folder);
        if (available < size) throw new IOException("空间不足，可用 " + amount(available) + "，需要 " + amount(size));

        // Reserve the name exclusively with .part. A prior export or stale .part belongs to another save.
        String name = src.getName();
        File dst = new File(folder, name);
        File tmp = new File(folder, name + ".part");
        for (int attempt = 0; ; attempt++) {
            if (attempt >= 16) throw new IOException("无法分配新文件名：" + folder);
            requireMount(folder, mount);
            if (!dst.exists() && tmp.createNewFile()) break;
            dst = new File(folder, name.substring(0, name.length() - 4) + "-" + UUID.randomUUID() + ".zip");
            tmp = new File(folder, dst.getName() + ".part");
        }
        boolean published = false;
        try {
            try (InputStream in = new FileInputStream(src); FileOutputStream out = new FileOutputStream(tmp)) {
                write(in, out, size, folder);
                syncProgress("同步文件，请勿拔出 U 盘", -1);
                flushFile(out);
            }
            requireMount(folder, mount);
            validate(tmp, size, expected, false);
            progress("发布已校验的 ZIP 文件", -1);
            requireMount(folder, mount);
            publish(tmp, dst);
            published = true;
            syncProgress("同步目录，请勿拔出 U 盘", -1);
            flushFolder(folder);
            requireMount(folder, mount);
            validate(dst, size, expected, true);
            requireMount(folder, mount);
            return dst.getAbsolutePath();
        } catch (Exception failure) {
            File owned = published ? dst : tmp;
            try {
                // Never remove a file on a different volume now occupying this mount point.
                requireMount(folder, mount);
                if (!owned.delete() && owned.exists()) throw new IOException("删除失败");
                if (published) syncDirectory(folder);
            } catch (Exception cleanup) {
                throw new IOException(failure + "，无法确认清理，请勿使用 " + owned + "：" + cleanup, failure);
            }
            throw failure;
        }
    }

    static String hash(File file, int from, int to, String label) throws Exception {
        try (InputStream input = new FileInputStream(file)) {
            return hash(input, file.length(), from, to, label);
        }
    }

    static String hash(InputStream input, long size, int from, int to, String label) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[65536];
        long done = 0, last = 0;
        int count;
        checkExportProgress(label, from);
        while ((count = input.read(buffer)) != -1) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("校验中断");
            if ((done += count) > size) throw new IOException(label + "：长度超出预期");
            digest.update(buffer, 0, count);
            long now = SystemClock.elapsedRealtime();
            if (now - last >= 200) {
                checkExportProgress(label + "  " + amount(done) + " / " + amount(size), scaled(done, size, from, to));
                last = now;
            }
        }
        if (done != size) throw new IOException(label + "：读取不完整 " + done + "/" + size);
        checkExportProgress(label, to);
        return hex(digest.digest());
    }

    static void syncDirectory(File folder) throws Exception {
        if (!folder.isDirectory()) throw new IOException("保存目录已不可用：" + folder);
        if (Build.VERSION.SDK_INT >= 21 && Api21.trySync(folder)) return;
        java.lang.Process process = new ProcessBuilder("/system/bin/sh", "-c", "sync").redirectErrorStream(true).start();
        try {
            long end = SystemClock.elapsedRealtime() + 30000;
            while (SystemClock.elapsedRealtime() < end) {
                try {
                    int status = process.exitValue();
                    if (status != 0) throw new IOException("兼容同步失败，sync 退出码 " + status);
                    return;
                } catch (IllegalThreadStateException waiting) {
                    Thread.sleep(100);
                }
            }
            throw new IOException("存储同步超时");
        } finally {
            process.destroy();
        }
    }

    @android.annotation.TargetApi(21)
    private static final class Api21 {
        static boolean trySync(File folder) throws Exception {
            FileDescriptor fd = null;
            try {
                fd = Os.open(folder.getAbsolutePath(), OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW, 0);
                if (!OsConstants.S_ISDIR(Os.fstat(fd).st_mode)) throw new IOException("目标不是目录：" + folder);
                Os.fsync(fd);
                return true;
            } catch (Exception failure) {
                // The API 17 verifier resolves exception table types when loading a class.
                if (!(failure instanceof ErrnoException)) throw failure;
                ErrnoException e = (ErrnoException) failure;
                // Some FUSE/FAT implementations lack directory fsync. Never mask device I/O errors.
                if (e.errno != OsConstants.EINVAL && e.errno != OsConstants.ENOSYS &&
                    e.errno != OsConstants.EOPNOTSUPP && e.errno != OsConstants.EACCES &&
                    e.errno != OsConstants.EPERM) throw e;
                android.util.Log.i("ClusterRender", "Using sync fallback for directory, errno=" + e.errno);
                return false;
            } finally {
                if (fd != null) Os.close(fd);
            }
        }
    }
}
