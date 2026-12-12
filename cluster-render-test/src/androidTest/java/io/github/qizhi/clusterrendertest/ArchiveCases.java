package io.github.qizhi.clusterrendertest;

import java.io.*;
import java.security.MessageDigest;
import java.util.zip.*;

/** Small, isolated fixtures. No large payload or real user data is copied by these tests. */
final class ArchiveCases {
    private static final String MANIFEST = "SHA256-MANIFEST.txt", TIMELINE = "timeline.txt",
            SUMMARY = "report-summary.txt", FINISHED = "report-complete.txt";
    private static final String START = "1 2 session_begin n=1 duration=60\n";
    private static final String END = "3 4 session_end n=1 outcome=USER_STOP mode=ACTIVITY display=1 frames=1 total_ms=2 render_ms=1\n";
    private static final String RECORD = "index=1\noutcome=USER_STOP\nmode=ACTIVITY\ndisplay=1\n"
            + "frames=1\ntotal_ms=2\nrender_ms=1\nlimit_s=60\n";
    private static final String SESSION = "sessions/001-123.txt";
    private static String validSummary;

    static void run(File sandbox) throws Exception {
        File root = new File(sandbox, "archive-cases-" + System.nanoTime());
        require(root.mkdirs(), "cannot create archive sandbox");
        File sample = new File(root, "fixture.zip");
        require(sample.createNewFile(), "empty fixture");
        rejected(sample, "zero length");
        File normal = new File(root, "normal");
        MainActivity.writeFile(new File(normal, TIMELINE), START + END);
        MainActivity.writeFile(new File(normal, SESSION), RECORD);
        try (ZipFile zip = new ZipFile(MainActivity.pack(normal))) {
            validSummary = text(zip, SUMMARY);
            require(summaryIs(zip, "status=COMPLETE", "sessions=1"), "valid session marked incomplete");
        }
        fixture(sample, "");
        MainActivity.verifyZip(sample, false, 0, 99);
        try (RandomAccessFile raf = new RandomAccessFile(sample, "rw")) {
            raf.setLength(raf.length() - 1);
        }
        rejected(sample, "truncated EOCD");
        for (String fault : new String[] {"directory", "count", "local-name", "crc", "manifest-crc"}) {
            fixture(sample, "");
            try (RandomAccessFile raf = new RandomAccessFile(sample, "rw")) {
                long end = raf.length() - 22;
                long central = read32(raf, end + 16);
                if ("directory".equals(fault)) flip(raf, central);
                else if ("count".equals(fault)) {
                    flip(raf, end + 8);
                    flip(raf, end + 10);
                } else if ("local-name".equals(fault)) {
                    flip(raf, 30);
                } else {
                    // Keep directory and descriptor consistent so only reading the bytes exposes the CRC error.
                    // Four records precede the manifest: timeline, session, summary and completion marker.
                    long last = central;
                    for (int i = 0; i < 4; i++) last += 46 + read16(raf, last + 28)
                            + read16(raf, last + 30) + read16(raf, last + 32);
                    boolean manifest = "manifest-crc".equals(fault);
                    long header = manifest ? last : central;
                    long local = read32(raf, header + 42);
                    flip(raf, header + 16);
                    if ((read16(raf, local + 6) & 8) != 0) {
                        long data = local + 30 + read16(raf, local + 26) + read16(raf, local + 28);
                        flip(raf, data + read32(raf, header + 20) + 4);
                    } else flip(raf, local + 14);
                }
            }
            rejected(sample, fault);
        }
        for (String fault : new String[] {"hash", "no-manifest", "no-summary", "no-complete", "duplicate-row",
                "missing-row", "invalid-status", "double-status", "bad-sessions", "traversal",
                "windows-name", "case-collision", "false-count", "false-status", "bad-marker", "bad-record"}) {
            fixture(sample, fault);
            rejected(sample, fault);
        }

        // A pack always rewrites the summary from the timeline. Interrupted sessions stay visible.
        File partial = new File(root, "partial");
        MainActivity.writeFile(new File(partial, TIMELINE), START + END + "5 6 session_begin n=2 duration=60\n");
        MainActivity.writeFile(new File(partial, SESSION), RECORD);
        for (int pass = 0; pass < 2; pass++) {
            File packed = MainActivity.pack(partial);
            MainActivity.verifyZip(packed, false, 0, 99);
            require(packed.getName().equals("ClusterRender-R01-partial.zip"), "unexpected report name " + packed);
            require(!MainActivity.pendingPack(partial).exists(), "packing marker left behind");
            try (ZipFile zip = new ZipFile(packed)) {
                require(summaryIs(zip, "status=PARTIAL", "sessions=2", "interrupted_sessions=1",
                        "reached_rendering=0", "outcomes=USER_STOP:1"), "partial report mislabeled");
                require(zip.getEntry(FINISHED) != null, "missing completion marker");
                require(text(zip, TIMELINE).contains("session_begin n=2"), "partial data lost");
            }
        }
        // Simulate process death, I/O failure, a torn final line and conflicting records.
        // The timeline must remain available in a verified partial ZIP in every case.
        for (String fault : new String[]{"missing", "write-error", "no-session", "torn", "wrong-id", "wrong-file"}) {
            File interrupted = new File(root, fault);
            String timeline = START + END;
            if ("write-error".equals(fault)) timeline += "4 5 session_file_error error=java.io.IOException\n";
            if ("no-session".equals(fault)) timeline = "1 2 report_open name=report-1\n";
            if ("torn".equals(fault)) timeline = START + "3 4 session_end n=1";
            if ("wrong-id".equals(fault)) timeline = START + END.replace("n=1 ", "n=2 ");
            MainActivity.writeFile(new File(interrupted, TIMELINE), timeline);
            if (!"missing".equals(fault) && !"no-session".equals(fault))
                MainActivity.writeFile(new File(interrupted, SESSION),
                        "wrong-file".equals(fault) ? RECORD.replace("frames=1", "frames=4") : RECORD);
            File recovered = MainActivity.pack(interrupted);
            MainActivity.verifyZip(recovered, false, 0, 99);
            try (ZipFile zip = new ZipFile(recovered)) {
                require(summaryIs(zip, "status=PARTIAL", "session_records=incomplete"), "accepted " + fault);
                require(text(zip, TIMELINE).equals(timeline), "lost evidence " + fault);
            }
        }
        File complete = new File(root, "complete");
        MainActivity.writeFile(new File(complete, TIMELINE),
                START + "2 3 presentation_show mode=SERVICE result=rejected\n"
                + "3 4 presentation_show mode=ACTIVITY result=ok\n4 5 session_rendering n=1\n"
                + END.replace("3 4 ", "6 7 ").replace("USER_STOP", "TIMEOUT")
                + "7 8 session_begin n=2 duration=60\n"
                + END.replace("3 4 ", "9 10 ").replace("n=1 ", "n=2 ").replace("USER_STOP", "DISPLAY_REMOVED"));
        MainActivity.writeFile(new File(complete, SESSION), RECORD.replace("USER_STOP", "TIMEOUT"));
        MainActivity.writeFile(new File(complete, "sessions/002-456.txt"),
                RECORD.replace("index=1", "index=2").replace("USER_STOP", "DISPLAY_REMOVED"));
        File whole = MainActivity.pack(complete);
        try (ZipFile zip = new ZipFile(whole)) {
            require(summaryIs(zip, "status=COMPLETE", "sessions=2", "interrupted_sessions=0", "reached_rendering=1",
                    "outcomes=DISPLAY_REMOVED:1,TIMEOUT:1", "independent_window=rejected:1", "activity_window=ok:1"),
                    "complete report mislabeled");
        }
        File empty = new File(root, "empty");
        require(empty.mkdirs(), "cannot create empty report");
        try {
            ReportZip.pack(empty);
            throw new AssertionError("Accepted a report without a timeline");
        } catch (IOException expected) {
            // The raw directory is left untouched for a later pack.
        }
        require(empty.isDirectory() && !MainActivity.report(empty).exists(), "empty report published");
        android.util.Log.i("ClusterRender", "ARCHIVE_PASS 23 rejected archives, partial and complete summaries, "
            + "6 incomplete session cases, missing timeline");
    }

    private static void fixture(File sample, String fault) throws Exception {
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(sample))) {
            StringBuilder rows = new StringBuilder("SHA256  BYTES  PATH\n");
            rows.append(add(zip, TIMELINE, START + END));
            rows.append(add(zip, SESSION, "bad-record".equals(fault) ? RECORD.replace("frames=1", "frames=4") : RECORD));
            String summary = validSummary;
            if ("invalid-status".equals(fault)) summary = summary.replace("status=COMPLETE", "status=UNKNOWN");
            else if ("double-status".equals(fault)) summary += "status=PARTIAL\n";
            else if ("bad-sessions".equals(fault)) summary = summary.replace("sessions=1", "sessions=01");
            else if ("false-count".equals(fault)) summary = summary.replace("sessions=1", "sessions=2");
            else if ("false-status".equals(fault)) summary = summary.replace("status=COMPLETE", "status=PARTIAL");
            String row = add(zip, "no-summary".equals(fault) ? "misc.txt" : SUMMARY, summary);
            if ("hash".equals(fault)) row = (row.charAt(0) == '0' ? '1' : '0') + row.substring(1);
            if (!"missing-row".equals(fault)) rows.append(row);
            if (!"no-complete".equals(fault)) rows.append(add(zip, FINISHED,
                    "bad-marker".equals(fault) ? "" : "version=R01\n"));
            if ("traversal".equals(fault)) rows.append(add(zip, "../unsafe.txt", "unsafe\n"));
            if ("windows-name".equals(fault)) rows.append(add(zip, "NUL.txt", "unsafe\n"));
            if ("case-collision".equals(fault)) rows.append(add(zip, "TIMELINE.TXT", "duplicate\n"));
            if ("duplicate-row".equals(fault)) rows.append(row);
            if (!"no-manifest".equals(fault)) add(zip, MANIFEST, rows.toString());
        }
    }

    private static boolean summaryIs(ZipFile zip, String... expected) throws Exception {
        String summary = new String(bytes(zip, SUMMARY), MainActivity.UTF8);
        for (String line : expected) if (!summary.contains("\n" + line + "\n")) return false;
        return summary.startsWith("version=R01\n");
    }

    private static byte[] bytes(ZipFile zip, String name) throws Exception {
        ZipEntry entry = zip.getEntry(name);
        require(entry != null, "missing " + name);
        try (InputStream in = zip.getInputStream(entry); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            MainActivity.copy(in, out, Long.MAX_VALUE);
            return out.toByteArray();
        }
    }

    private static String text(ZipFile zip, String name) throws Exception {
        return new String(bytes(zip, name), MainActivity.UTF8);
    }

    private static String add(ZipOutputStream zip, String name, String text) throws Exception {
        byte[] bytes = text.getBytes(MainActivity.UTF8);
        zip.putNextEntry(new ZipEntry(name));
        zip.write(bytes);
        zip.closeEntry();
        return MainActivity.hex(MessageDigest.getInstance("SHA-256").digest(bytes))
                + "  " + bytes.length + "  " + name + "\n";
    }

    private static int read16(RandomAccessFile raf, long offset) throws IOException {
        raf.seek(offset);
        return raf.readUnsignedByte() | (raf.readUnsignedByte() << 8);
    }

    private static long read32(RandomAccessFile raf, long offset) throws IOException {
        return read16(raf, offset) | ((long) read16(raf, offset + 2) << 16);
    }

    private static void flip(RandomAccessFile raf, long offset) throws IOException {
        raf.seek(offset);
        int value = raf.readUnsignedByte();
        raf.seek(offset);
        raf.write(value ^ 1);
    }

    private static void rejected(File file, String fault) throws Exception {
        try {
            MainActivity.verifyZip(file, false, 0, 99);
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Accepted broken report: " + fault);
    }

    private static void require(boolean value, String description) {
        if (!value) throw new AssertionError(description);
    }
}
