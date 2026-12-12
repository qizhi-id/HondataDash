package io.github.qizhi.clusterprobe;

import java.io.*;
import java.security.MessageDigest;
import java.util.zip.*;

/** Small, isolated fixtures. No large payload or real user data is copied by these tests. */
final class ArchiveCases {
    private static final String MANIFEST = "SHA256-MANIFEST.txt";

    static void run(File sandbox) throws Exception {
        File root = new File(sandbox, "archive-cases-" + System.nanoTime());
        require(root.mkdirs(), "cannot create archive sandbox");
        File sample = new File(root, "fixture.zip");
        require(sample.createNewFile(), "empty fixture");
        rejected(sample, "zero length");
        fixture(sample, "");
        ReportZip.verifyZip(sample, false, 0, 99);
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
                    long last = central;
                    for (int i = 0; i < 2; i++) last += 46 + read16(raf, last + 28)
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
        for (String fault : new String[] {"hash", "no-manifest", "no-coverage", "duplicate-row",
                "missing-row", "invalid-status", "traversal", "windows-name", "case-collision"}) {
            fixture(sample, fault);
            rejected(sample, fault);
        }

        File dir = new File(root, "interrupted");
        MainActivity.writeFile(new File(dir, "timeline.txt"),
                "1 2 marker-result " + MainActivity.STAGES[0] + " snapshot=1 actual=2 available=true\n"
                + "1 3 marker-result " + MainActivity.STAGES[1] + " snapshot=2 actual=3 available=true\n");
        MainActivity.writeFile(new File(dir, "snapshots/0001-display.txt"), "id=0\n");
        MainActivity.writeFile(new File(dir, "coverage.txt"), "status=COMPLETE\n");
        for (int pass = 0; pass < 2; pass++) {
            File recovered = ReportZip.pack(dir, true);
            ReportZip.verifyZip(recovered, false, 0, 99);
            try (ZipFile zip = new ZipFile(recovered)) {
                require(zip.getEntry("RECOVERED_PARTIAL.txt") != null, "missing recovery marker");
                require(zip.getEntry("coverage-before-interruption.txt") != null, "original coverage lost");
                require(zip.getEntry("timeline.txt") != null, "partial data lost");
                try (InputStream in = zip.getInputStream(zip.getEntry("coverage.txt"))) {
                    ByteArrayOutputStream data = new ByteArrayOutputStream();
                    MainActivity.copy(in, data, 8192);
                    String text = new String(data.toByteArray(), MainActivity.UTF8);
                    require(text.contains("stage=" + MainActivity.STAGES[0] + " snapshots=1"), "stage lost");
                    require(text.contains("stage=" + MainActivity.STAGES[1] + " snapshots=0"), "missing stage counted");
                }
            }
        }
    }

    private static void fixture(File sample, String fault) throws Exception {
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(sample))) {
            StringBuilder rows = new StringBuilder("SHA256  BYTES  PATH\n");
            String path = "coverage.txt";
            if ("no-coverage".equals(fault)) path = "misc.txt";
            String row = add(zip, path, "invalid-status".equals(fault) ? "status=UNKNOWN\n" : "status=COMPLETE\n");
            if ("hash".equals(fault)) row = (row.charAt(0) == '0' ? '1' : '0') + row.substring(1);
            if (!"missing-row".equals(fault)) rows.append(row);
            rows.append(add(zip, "capture-complete.txt", "completed\n"));
            if ("traversal".equals(fault)) rows.append(add(zip, "../unsafe.txt", "unsafe\n"));
            if ("windows-name".equals(fault)) rows.append(add(zip, "NUL.txt", "unsafe\n"));
            if ("case-collision".equals(fault)) rows.append(add(zip, "COVERAGE.TXT", "duplicate\n"));
            if ("duplicate-row".equals(fault)) rows.append(row);
            if (!"no-manifest".equals(fault)) add(zip, MANIFEST, rows.toString());
        }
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
            ReportZip.verifyZip(file, false, 0, 99);
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Accepted broken report: " + fault);
    }

    private static void require(boolean value, String description) {
        if (!value) throw new AssertionError(description);
    }
}
