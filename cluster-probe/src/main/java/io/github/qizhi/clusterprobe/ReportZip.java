package io.github.qizhi.clusterprobe;

import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.*;

import static io.github.qizhi.clusterprobe.MainActivity.*;

/** The probe's own classic, single-disk ZIP format. Never extracts an archive. */
final class ReportZip {
    private static final String MANIFEST = "SHA256-MANIFEST.txt";
    private static final String HEADER = "SHA256  BYTES  PATH";
    private static final String COVERAGE = "coverage.txt";
    private static final String FINISHED = "capture-complete.txt";
    private static final String RECOVERED = "RECOVERED_PARTIAL.txt";
    private static final long MAX_MANIFEST = 4 * MIB;
    private static final Pattern DOS_DEVICE = Pattern.compile(
            "(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?");
    private static final Pattern COMPONENT = Pattern.compile("[A-Za-z0-9_.-]+");
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern SIZE = Pattern.compile("0|[1-9][0-9]{0,9}");

    private static void check(boolean ok, String problem) throws IOException {
        if (!ok) throw new IOException(problem);
    }

    private static void checkName(String path) throws IOException {
        check(!path.isEmpty() && path.length() <= 255, "Invalid report path length");
        for (String part : path.split("/", -1)) {
            check(COMPONENT.matcher(part).matches() && !part.endsWith(".")
                    && !DOS_DEVICE.matcher(part).matches(), "Unsafe Windows path: " + path);
        }
    }

    private static final class Source {
        final File file;
        final String path;
        final long size, modified;

        Source(File file, String path) {
            this.file = file;
            this.path = path;
            size = file.length();
            modified = file.lastModified();
        }

        void checkStable() throws IOException {
            check(file.isFile() && file.length() == size && file.lastModified() == modified,
                    "Source file changed: " + path);
        }
    }

    private static void collect(File folder, String prefix, List<Source> files) throws IOException {
        File[] children = folder.listFiles();
        check(children != null, "Cannot enumerate " + folder);
        Arrays.sort(children);
        for (File child : children) {
            String path = prefix + child.getName();
            checkName(path);
            check(child.equals(child.getCanonicalFile()), "Unexpected link in session: " + path);
            if (child.isDirectory()) {
                collect(child, path + "/", files);
            } else {
                check(child.isFile() && !path.equalsIgnoreCase(MANIFEST), "Invalid source: " + path);
                files.add(new Source(child, path));
            }
        }
    }

    private static void markInterrupted(File dir) throws IOException {
        File coverage = new File(dir, COVERAGE);
        File marker = new File(dir, RECOVERED);
        // Preserve a coverage file that was being written when the service stopped.
        if (!marker.exists() && coverage.exists()) {
            File original = new File(dir, "coverage-before-interruption.txt");
            check(!original.exists() && coverage.renameTo(original), "Cannot preserve interrupted coverage");
        }
        writeFile(marker, "status=PARTIAL\nInterrupted before capture completion. Missing data is inconclusive.\n");
        File snapshots = new File(dir, "snapshots");
        File[] displays = snapshots.listFiles((parent, name) -> name.endsWith("-display.txt"));
        int[] counts = new int[STAGES.length];
        File timeline = new File(dir, "timeline.txt");
        if (timeline.isFile()) {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(timeline), UTF8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.endsWith(" available=true")) continue;
                    for (int i = 0; i < STAGES.length; i++) {
                        String tag = " marker-result " + STAGES[i] + " snapshot=";
                        int start = line.indexOf(tag), end = line.indexOf(" actual=");
                        if (start < 0 || end <= start + tag.length()) continue;
                        String number = line.substring(start + tag.length(), end);
                        if (!number.matches("[0-9]{1,9}")) continue;
                        String name = String.format(Locale.US, "%04d-display.txt", Integer.parseInt(number));
                        if (new File(snapshots, name).length() > 0) counts[i]++;
                    }
                }
            }
        }
        int confirmed = 0;
        StringBuilder stages = new StringBuilder();
        for (int i = 0; i < STAGES.length; i++) {
            if (counts[i] > 0) confirmed++;
            stages.append("stage=").append(STAGES[i]).append(" snapshots=").append(counts[i])
                    .append(counts[i] == 0 ? " reason=unconfirmed at interruption\n" : " reason=recorded before interruption\n");
        }
        writeFile(coverage, "status=PARTIAL\nversion=R04\nreason=interrupted\n"
                + "summary=部分数据 · 采集中断 · 已留存工况快照 " + confirmed + "/" + STAGES.length + "\n"
                + "static-success=" + new File(dir, "static-complete.txt").isFile() + "\n"
                + "snapshots=" + (displays == null ? 0 : displays.length) + "\n"
                + stages
                + "See the retained timeline and available snapshots for actual stage coverage.\n");
    }

    static synchronized File pack(File dir, boolean recovery) throws Exception {
        check(dir != null && dir.isDirectory(), "Missing session directory");
        progress("统计待整理文件", -1);
        if (!new File(dir, FINISHED).isFile()) {
            check(recovery, "Incomplete capture requires recovery");
            markInterrupted(dir);
        }
        check(new File(dir, COVERAGE).isFile(), "Missing coverage.txt");
        File root = dir.getCanonicalFile();
        List<Source> files = new ArrayList<>();
        collect(root, "", files);
        long total = 0;
        for (Source source : files) total += source.size;
        check(total <= Integer.MAX_VALUE && files.size() < 65534, "Report exceeds classic ZIP limits");
        long free = root.getUsableSpace();
        check(free == 0 || free >= total, "Insufficient internal storage for report");

        File dst = report(dir);
        File tmp = File.createTempFile("report-", ".part", dst.getParentFile());
        try {
            compress(tmp, files, total);
            MainActivity.verifying();
            verify(tmp, true, 78, 99, files);
            List<Source> actual = new ArrayList<>();
            collect(root, "", actual);
            check(actual.size() == files.size(), "Session file count changed while packing");
            for (int i = 0; i < files.size(); i++) {
                Source source = files.get(i);
                check(source.path.equals(actual.get(i).path), "Session file list changed while packing");
                source.checkStable();
            }
            // Same-directory rename leaves the old report in place until the replacement is verified.
            progress("发布内部报告并同步目录", -1);
            publish(tmp, dst);
            return dst;
        } finally {
            if (tmp.exists() && !tmp.delete()) System.err.println("Cannot remove temporary report " + tmp);
        }
    }

    private static void publish(File tmp, File dst) throws Exception {
        File folder = dst.getParentFile();
        if (!tmp.renameTo(dst)) {
            // Some filesystems refuse a rename over an existing file. Keep a rollback copy there.
            File previous = new File(folder, tmp.getName() + ".previous");
            check(dst.isFile() && !previous.exists() && dst.renameTo(previous), "Cannot publish internal ZIP");
            if (!tmp.renameTo(dst)) {
                check(previous.renameTo(dst), "Internal ZIP rename failed; previous report kept at " + previous);
                throw new IOException("Cannot replace internal ZIP");
            }
            syncDirectory(folder);
            check(previous.delete(), "Cannot remove previous internal ZIP");
        }
        syncDirectory(folder);
    }

    private static void compress(File tmp, List<Source> files, long total) throws Exception {
        byte[] buffer = new byte[65536];
        long done = 0, last = 0;
        int index = 0;
        ByteArrayOutputStream manifest = new ByteArrayOutputStream();
        manifest.write((HEADER + "\n").getBytes(UTF8));
        progress("压缩 0/" + files.size() + "  " + amount(0) + " / " + amount(total), 0);
        try (FileOutputStream out = new FileOutputStream(tmp);
             ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(out, 65536))) {
            for (Source source : files) {
                source.checkStable();
                index++;
                MessageDigest sha = MessageDigest.getInstance("SHA-256");
                zip.putNextEntry(new ZipEntry(source.path));
                long size = 0;
                try (InputStream in = new FileInputStream(source.file)) {
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                        size += n;
                        check(size <= source.size, "Source grew: " + source.path);
                        zip.write(buffer, 0, n);
                        sha.update(buffer, 0, n);
                        done += n;
                        long now = System.nanoTime();
                        if (now - last >= 200000000L || done == total) {
                            progress("压缩 " + index + "/" + files.size() + "  " + amount(done)
                                    + " / " + amount(total), scaled(done, total, 0, 75));
                            last = now;
                        }
                    }
                }
                check(size == source.size, "Short read: " + source.path);
                source.checkStable();
                zip.closeEntry();
                manifest.write((hex(sha.digest()) + "  " + size + "  " + source.path + "\n").getBytes(UTF8));
                check(manifest.size() <= MAX_MANIFEST, "Manifest too large");
            }
            zip.putNextEntry(new ZipEntry(MANIFEST));
            manifest.writeTo(zip);
            zip.closeEntry();
            progress("写入 ZIP 中央目录", -1);
            zip.finish();
            zip.flush();
            progress("同步内部报告", -1);
            out.getFD().sync();
        }
    }

    private static int u16(byte[] a, int i) {
        return (a[i] & 255) | ((a[i + 1] & 255) << 8);
    }

    private static long u32(byte[] a, int i) {
        return u16(a, i) | ((long) u16(a, i + 2) << 16);
    }

    // ZipFile alone may accept inconsistent record counts, local names, or trailing garbage.
    // Our writer produces no archive comment and puts local records in central-directory order.
    private static int structure(File file) throws IOException {
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            long end = in.length() - 22;
            check(end >= 0 && end < 0xffffffffL, "Invalid ZIP length");
            byte[] eocd = new byte[22];
            in.seek(end);
            in.readFully(eocd);
            int count = u16(eocd, 10);
            long central = u32(eocd, 16);
            check(u32(eocd, 0) == 0x06054b50 && u32(eocd, 4) == 0 && u16(eocd, 20) == 0
                    && count > 1 && count < 65535 && count == u16(eocd, 8)
                    && central + u32(eocd, 12) == end, "Invalid ZIP end or directory bounds");
            byte[] cen = new byte[46], loc = new byte[30], descriptor = new byte[16];
            long next = 0;
            Set<String> names = new HashSet<>();
            in.seek(central);
            for (int i = 0; i < count; i++) {
                in.readFully(cen);
                int flags = u16(cen, 8), method = u16(cen, 10), length = u16(cen, 28);
                long packed = u32(cen, 20), size = u32(cen, 24), crc = u32(cen, 16);
                check(u32(cen, 0) == 0x02014b50 && (flags & ~0x808) == 0 && u16(cen, 34) == 0
                        && (method == ZipEntry.DEFLATED || method == ZipEntry.STORED)
                        && length > 0 && length <= 255 && size <= Integer.MAX_VALUE
                        && u32(cen, 42) == next, "Invalid central record " + i);
                byte[] name = new byte[length];
                in.readFully(name);
                String path = new String(name, UTF8);
                checkName(path);
                check(names.add(path.toLowerCase(Locale.US)), "Duplicate report path: " + path);
                long resume = in.getFilePointer() + u16(cen, 30) + u16(cen, 32);
                check(resume <= end, "Central directory overflow");
                in.seek(next);
                in.readFully(loc);
                check(u32(loc, 0) == 0x04034b50 && flags == u16(loc, 6)
                        && method == u16(loc, 8) && length == u16(loc, 26), "Invalid local header: " + path);
                byte[] localName = new byte[length];
                in.readFully(localName);
                check(Arrays.equals(name, localName), "Local name mismatch: " + path);
                next = in.getFilePointer() + u16(loc, 28) + packed;
                if ((flags & 8) != 0) {
                    in.seek(next);
                    in.readFully(descriptor);
                    check(u32(descriptor, 0) == 0x08074b50 && u32(descriptor, 4) == crc
                            && u32(descriptor, 8) == packed && u32(descriptor, 12) == size,
                            "Data descriptor mismatch: " + path);
                    next += descriptor.length;
                } else {
                    check(u32(loc, 14) == crc && u32(loc, 18) == packed && u32(loc, 22) == size,
                            "Local metadata mismatch: " + path);
                }
                check(next <= central, "Overlapping ZIP records");
                in.seek(resume);
            }
            check(next == central && in.getFilePointer() == end, "ZIP entry count or boundary mismatch");
            return count;
        }
    }

    static void verifyZip(File file, boolean show, int from, int to) throws Exception {
        verify(file, show, from, to, null);
    }

    private static void verify(File file, boolean show, int from, int to, List<Source> originals)
            throws Exception {
        if (show) progress("校验 ZIP 目录和文件清单", from);
        int count = structure(file);
        try (ZipFile zip = new ZipFile(file)) {
            check(zip.size() == count, "ZIP directory count mismatch");
            ZipEntry manifest = zip.getEntry(MANIFEST);
            check(manifest != null && manifest.getSize() > 0 && manifest.getSize() <= MAX_MANIFEST,
                    "Missing or oversized manifest");
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            CRC32 manifestCrc = new CRC32();
            try (InputStream input = new CheckedInputStream(zip.getInputStream(manifest), manifestCrc)) {
                check(copy(input, data, MAX_MANIFEST) == manifest.getSize()
                        && manifestCrc.getValue() == manifest.getCrc(), "Manifest integrity mismatch");
            }
            long total = 0;
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) total += entries.nextElement().getSize();
            total -= manifest.getSize();
            check(total > 0 && total <= Integer.MAX_VALUE, "Invalid expanded report size");
            BufferedReader rows = new BufferedReader(new InputStreamReader(
                    new ByteArrayInputStream(data.toByteArray()), UTF8));
            check(HEADER.equals(rows.readLine()), "Invalid manifest header");
            Set<String> seen = new HashSet<>();
            byte[] buffer = new byte[65536];
            long done = 0, last = 0;
            String line;
            while ((line = rows.readLine()) != null) {
                String[] row = line.split("  ", 3);
                check(row.length == 3 && HASH.matcher(row[0]).matches() && SIZE.matcher(row[1]).matches()
                        && !MANIFEST.equals(row[2]) && seen.add(row[2]), "Invalid or duplicate manifest row");
                String path = row[2];
                ZipEntry entry = zip.getEntry(path);
                check(entry != null && path.equals(entry.getName()) && !entry.isDirectory()
                        && entry.getSize() == Long.parseLong(row[1]), "Entry metadata mismatch: " + path);
                MessageDigest sha = MessageDigest.getInstance("SHA-256");
                CRC32 crc = new CRC32();
                // In the internal pass, stream the original alongside its ZIP entry. This also
                // catches same-size edits on coarse clocks without a second, silent progress phase.
                Source source = originals == null ? null : originals.get(seen.size() - 1);
                MessageDigest originalSha = source == null ? null : MessageDigest.getInstance("SHA-256");
                long size = 0;
                try (InputStream input = zip.getInputStream(entry);
                     DataInputStream raw = source == null ? null : new DataInputStream(new FileInputStream(source.file))) {
                    int n;
                    while ((n = input.read(buffer)) != -1) {
                        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                        size += n;
                        check(size <= entry.getSize(), "Expanded entry too large: " + path);
                        sha.update(buffer, 0, n);
                        crc.update(buffer, 0, n);
                        if (raw != null) {
                            raw.readFully(buffer, 0, n);
                            originalSha.update(buffer, 0, n);
                        }
                        done += n;
                        long now = System.nanoTime();
                        if (show && (now - last >= 200000000L || done == total)) {
                            progress("校验 " + seen.size() + "/" + (count - 1) + "  " + amount(done)
                                    + " / " + amount(total), scaled(done, total, from, to));
                            last = now;
                        }
                    }
                    if (raw != null) {
                        check(raw.read() == -1 && path.equals(source.path) && row[0].equals(hex(originalSha.digest())),
                                "Source changed during compression: " + path);
                    }
                }
                check(size == entry.getSize() && crc.getValue() == entry.getCrc()
                        && hex(sha.digest()).equals(row[0]), "Entry integrity mismatch: " + path);
            }
            check(seen.size() == count - 1 && done == total && seen.contains(COVERAGE),
                    "Manifest does not cover the report");
            checkCoverage(zip, seen);
        }
    }

    private static void checkCoverage(ZipFile zip, Set<String> names) throws IOException {
        ZipEntry entry = zip.getEntry(COVERAGE);
        check(entry.getSize() > 0 && entry.getSize() <= MIB, "Invalid coverage size");
        String status = null;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(zip.getInputStream(entry), UTF8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("status=")) continue;
                check(status == null, "Ambiguous coverage status");
                status = line;
            }
        }
        boolean finished = names.contains(FINISHED);
        check(finished != names.contains(RECOVERED)
                && ("status=PARTIAL".equals(status) || (finished && "status=COMPLETE".equals(status))),
                "Missing or inconsistent coverage status");
    }
}
