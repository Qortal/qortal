package org.qortal.test.arbitrary;

import org.apache.commons.io.FileUtils;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.qortal.arbitrary.stream.NotStreamableException;
import org.qortal.arbitrary.stream.ZipDirectory;
import org.qortal.arbitrary.stream.ZipMediaDecoder;
import org.qortal.utils.ZipUtils;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/**
 * Compares ZipDirectory and ZipMediaDecoder with ZipUtils.unzipFromStream(), which the build uses: they give the
 * same file, or refuse it.
 */
public class ZipMediaDecoderTests {

    private static final SecretKey KEY = new SecretKeySpec(new byte[32], "AES");
    private static final int CHUNK_SIZE = 512;
    private static final String NAME = "data/video.mp4";
    /** Of the folder's entry, and of the header of the file. */
    private static final int HEADERS_LENGTH = 53 + 30 + NAME.length();
    /** Offsets of the size fields in the directory's entry for the file, and in the data descriptor. */
    private static final int CRC = 0, PACKED_SIZE = 4, SIZE = 8;

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final Random random = new Random(1);

    @Test
    public void testFileNames() throws Exception {
        for (String name : List.of("video.mp4", "a | b.mp4", " a .mp4 ", "what?.mp4", "a:b<c>\"d\"*.mp4", "..\\..\\a.mp4", "|?", ".mp4", "video",
                "x".repeat(200))) {
            assertSameFile(name);
        }
    }

    @Test
    public void testUtf8FileName() throws Exception {
        assumeTrue("UTF-8".equals(System.getProperty("sun.jnu.encoding")));
        assertSameFile("caf\u00e9 \u65e5\u672c \ud83d\ude00.mp4");
    }

    private void assertSameFile(String name) throws Exception {
        byte[] video = randomBytes(3000);
        for (byte[] zip : List.of(zip("data/" + name, video), zipStored("data/" + name, video))) {
            Decoded decoded = compareWithUnzip(zip);
            assertNull(name, decoded.problem);
            assertArrayEquals(name, video, decoded.bytes);
        }
    }

    @Test
    public void testOtherZips() throws Exception {
        byte[] video = randomBytes(3000);
        byte[] zip = zip(NAME, video);
        assertNull(compareWithUnzip(zip).problem);

        // Other names
        for (String name : List.of("video.mp4", "date/video.mp4", "data/2026/video.mp4", "data/video.mp4/", "/data/video.mp4")) {
            assertRefused(zip(name, video));
        }
        assertRefused(replace(zip("datb/", video), "datb/", "data/"));
        assertRefused(replace(zip, NAME, "data/vid\u00e9o.mp4"));

        // Other contents
        assertRefused(zip(NAME, new byte[0]));
        assertRefused(randomBytes(3000));
        assertRefused(join(zip, new byte[10]));
        assertRefused(join(new byte[10], zip));
        assertRefused(Arrays.copyOf(zip, 1500));
        assertRefused(zip(out -> add(out, "data/", new byte[0])));
        assertRefused(zip(out -> add(out, NAME, video)));
        assertRefused(zip(out -> {
            add(out, "data/", new byte[0]);
            add(out, "data/a.mp4", video);
            add(out, "data/b.mp4", video);
        }));
        assertRefused(zip(out -> {
            add(out, "data/", new byte[10]);
            add(out, NAME, video);
        }));
        assertRefused(zip(out -> {
            add(out, "data/", new byte[0]);
            ZipEntry entry = new ZipEntry(NAME);
            entry.setExtra(new byte[] {1, 2, 0, 0});
            out.putNextEntry(entry);
            out.write(video);
        }));
        assertRefused(zip(out -> {
            add(out, "data/", new byte[0]);
            add(out, NAME, video);
            out.setComment("comment");
        }));
        assertRefused(zip(out -> {
            add(out, "data/", new byte[0]);
            ZipEntry entry = new ZipEntry(NAME);
            entry.setComment("comment");
            out.putNextEntry(entry);
            out.write(video);
        }));
    }

    @Test
    public void testStoredFile() throws Exception {
        // Also with its end, or the directory, on the border of two chunks
        for (int length = 1; length < 2 * CHUNK_SIZE; length++) {
            byte[] video = randomBytes(length);
            Decoded decoded = compareWithUnzip(zipStored(NAME, video));
            assertNull(length + " bytes", decoded.problem);
            assertArrayEquals(video, decoded.bytes);
        }
    }

    @Test
    public void testStoredFileStartsWithTheFirstChunk() throws Exception {
        byte[] video = randomBytes(3000);
        byte[] encrypted = encrypt(zipStored(NAME, video));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipMediaDecoder decoder = new ZipMediaDecoder(ZipDirectory.parse(encrypted, encrypted.length, KEY), KEY)) {
            decoder.decode(Arrays.copyOf(encrypted, CHUNK_SIZE), out);
            int available = CHUNK_SIZE - 16 - HEADERS_LENGTH;
            assertEquals(available, decoder.getWritten());
            assertEquals(HEADERS_LENGTH, decoder.getFileStart());
            assertArrayEquals(Arrays.copyOf(video, available), out.toByteArray());
        }
    }

    @Test
    public void testOtherZipsWithStoredFiles() throws Exception {
        byte[] video = randomBytes(3000);
        assertRefused(zip(out -> addStored(out, NAME, video, new byte[0])));
        assertRefused(zipStored("video.mp4", video));
        assertRefused(zipStored("data/2026/video.mp4", video));
        assertRefused(zipStored(NAME, new byte[0]));
        assertRefused(zip(out -> {
            addStored(out, "data/", new byte[0], new byte[0]);
            addStored(out, NAME, video, new byte[0]);
        }));
        assertRefused(zip(out -> {
            add(out, "data/", new byte[0]);
            addStored(out, NAME, video, new byte[] {1, 2, 0, 0});
        }));
        byte[] twoFiles = zip(out -> {
            add(out, "data/", new byte[0]);
            addStored(out, NAME, video, new byte[0]);
            addStored(out, "data/other.mp4", video, new byte[0]);
        });
        assertRefused(twoFiles);
        // Unzipping gives both, whichever the directory lists
        int directoryEnd = twoFiles.length - 22;
        assertRefused(remove(twoFiles, directoryEnd - 60, 60));
        assertRefused(remove(twoFiles, directoryEnd - 60 - 60, 60));
    }

    @Test
    public void testNameThatIsNotUtf8() throws Exception {
        // In the directory it is shorter than what it is read as, which is the name before the file. So the file starts and
        // ends later than the directory tells, and its last two bytes are the first two of the directory
        byte[] video = randomBytes(3000);
        video[2998] = 'P';
        video[2999] = 'K';
        byte[] zip = zipStored("data/\ufffd.mp4", video);
        int directory = getDirectory(zip);
        int name = directory + 51 + 46;
        byte[] changed = join(Arrays.copyOf(zip, directory - 2), Arrays.copyOfRange(zip, directory, name + 5),
                new byte[] {(byte) 0xFF}, Arrays.copyOfRange(zip, name + 5 + 3, zip.length));
        littleEndian(changed).putInt(changed.length - 22 + 16, directory - 2);
        changed[directory - 2 + 51 + 28] -= 2;
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(changed))) {
            in.getNextEntry();
            assertEquals("data/\ufffd.mp4", in.getNextEntry().getName());
            assertArrayEquals("The build can read it", video, in.readAllBytes());
        }
        assertRefused(changed);
    }

    @Test
    public void testStoredFileWithDataDescriptor() throws Exception {
        byte[] video = randomBytes(3000);
        byte[] zip = zipStored(NAME, video);
        int directory = getDirectory(zip);
        ByteBuffer descriptor = littleEndian(new byte[16]).putInt((int) ZipEntry.EXTSIG).put(zip, 53 + 14, 12);
        byte[] changed = join(Arrays.copyOf(zip, directory), descriptor.array(), Arrays.copyOfRange(zip, directory, zip.length));
        littleEndian(changed).putInt(changed.length - 22 + 16, directory + 16);
        assertRefused(changed);
        changed[53 + 6] |= 8;
        assertRefused(changed);

        // The build can't read it either
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(changed))) {
            in.getNextEntry();
            in.getNextEntry();
            fail();
        } catch (ZipException e) {
            // Expected
        }
    }

    @Test
    public void testWrongSizesAndChecksumOfStoredFile() throws Exception {
        byte[] video = randomBytes(3000);
        byte[] zip = zipStored(NAME, video);
        for (int difference : new int[] {-1000, -1, 1, 1000}) {
            // The last bytes are only good if all are
            Decoded decoded = compareWithUnzip(lieInHeader(lieInDirectory(zip, CRC, difference), CRC, difference));
            assertEquals("Unusual zip: wrong checksum", decoded.problem);
            assertArrayEquals(video, decoded.bytes);

            for (int field : new int[] {CRC, PACKED_SIZE, SIZE}) {
                assertRefused(lieInHeader(zip, field, difference));
                assertRefused(lieInDirectory(zip, field, difference));
            }
            byte[] otherSize = lieInHeader(lieInDirectory(zip, SIZE, difference), SIZE, difference);
            assertRefused(otherSize);
            assertRefused(lieInHeader(lieInDirectory(otherSize, PACKED_SIZE, difference), PACKED_SIZE, difference));
        }
        // As in the zip of a file over 4 GiB
        byte[] zip64 = lieInHeader(lieInDirectory(zip, SIZE, -1 - 3000), SIZE, -1 - 3000);
        assertRefused(lieInHeader(lieInDirectory(zip64, PACKED_SIZE, -1 - 3000), PACKED_SIZE, -1 - 3000));

        // Other content
        byte[] changed = zip.clone();
        changed[HEADERS_LENGTH + 2000] ^= 1;
        assertEquals("Unusual zip: wrong checksum", compareWithUnzip(changed).problem);
    }

    @Test
    public void testDeflatedFileThatIsCalledStored() throws Exception {
        byte[] video = randomBytes(3000);
        for (byte[] zip : List.of(zip(NAME, video), zipStored(NAME, video))) {
            int inHeader = 53 + 8;
            int inDirectory = getDirectory(zip) + 51 + 10;
            int other = zip[inHeader] ^ 8;
            for (int index : new int[] {inHeader, inDirectory}) {
                byte[] changed = zip.clone();
                changed[index] = (byte) other;
                assertRefused(changed);
            }
        }
    }

    @Test
    public void testWrongSignatures() throws Exception {
        byte[] zip = zip(NAME, randomBytes(3000));
        byte[] changed = zip.clone();
        littleEndian(changed).putInt(zip.length - 22, 0);
        assertRefused(changed);

        // Unzipping would go on here
        changed = zip.clone();
        littleEndian(changed).putInt(getDescriptor(zip) + 16, (int) ZipEntry.LOCSIG);
        assertRefused(changed);
    }

    @Test
    public void testHiddenFile() throws Exception {
        // Unzipping gives the second one, whichever the directory lists
        byte[] zip = zip(out -> {
            add(out, "data/", new byte[0]);
            add(out, NAME, randomBytes(3000));
            add(out, "data/other.mp4", randomBytes(2000));
        });
        byte[] sameNames = replace(zip, "data/other.mp4", NAME);
        int entryLength = 46 + NAME.length();
        int directoryEnd = zip.length - 22;
        assertRefused(remove(sameNames, directoryEnd - entryLength, entryLength));
        assertRefused(remove(sameNames, directoryEnd - 2 * entryLength, entryLength));
    }

    @Test
    public void testEveryByteAroundTheFile() throws Exception {
        byte[] zip = zip(NAME, randomBytes(1000));
        // The others are times, versions, and what neither of the two reads
        assertTrue(countRefusedChanges(zip, getDescriptor(zip)) > 200);
    }

    @Test
    public void testEveryByteAroundAStoredFile() throws Exception {
        byte[] zip = zipStored(NAME, randomBytes(1000));
        assertTrue(countRefusedChanges(zip, getDirectory(zip)) > 200);
    }

    private int countRefusedChanges(byte[] zip, int packedEnd) throws Exception {
        int refused = 0;
        for (int i = 0; i < zip.length; i++) {
            if (i == HEADERS_LENGTH) {
                i = packedEnd;
            }
            for (int change : new int[] {0x01, 0xFF}) {
                byte[] changed = zip.clone();
                changed[i] ^= change;
                Decoded decoded = compareWithUnzip(changed);
                assertTrue("Byte " + i, decoded.problem == null || decoded.bytes.length == 0);
                if (decoded.problem != null) {
                    refused++;
                }
            }
        }
        return refused;
    }

    @Test
    public void testWrongSizesAndChecksum() throws Exception {
        byte[] video = randomBytes(3000);

        // More than the size is never written
        Decoded decoded = compareWithUnzip(lie(zip(NAME, video), SIZE, -1000));
        assertNotNull(decoded.problem);
        assertTrue(decoded.bytes.length <= 2000);
        decoded = compareWithUnzip(lie(zip(NAME, video), SIZE, 1));
        assertNotNull(decoded.problem);
        assertArrayEquals(video, decoded.bytes);
        decoded = compareWithUnzip(lie(zip(NAME, video), CRC, 1));
        assertNotNull(decoded.problem);
        assertArrayEquals(video, decoded.bytes);
        assertRefused(lie(zip(NAME, video), PACKED_SIZE, 1));
    }

    @Test
    public void testDamagedData() throws Exception {
        byte[] video = compressibleBytes(8000);
        byte[] deflated = deflate(video, true);
        assertNull(compareWithUnzip(withData(zip(NAME, video), deflated)).problem);

        // Not finished
        Decoded decoded = compareWithUnzip(withData(zip(NAME, video), deflate(video, false)));
        assertNotNull(decoded.problem);
        assertArrayEquals(video, decoded.bytes);
        // More behind the end
        decoded = compareWithUnzip(withData(zip(NAME, video), join(deflated, new byte[20])));
        assertNotNull(decoded.problem);
        assertArrayEquals(video, decoded.bytes);
    }

    @Test
    public void testWrongKey() throws Exception {
        byte[] encrypted = encrypt(zip(NAME, randomBytes(3000)));
        for (int i = 0; i < 1000; i++) {
            try {
                ZipDirectory.parse(encrypted, encrypted.length, new SecretKeySpec(randomBytes(32), "AES"));
                fail();
            } catch (NotStreamableException e) {
                // Expected
            }
        }
    }

    @Test
    public void testFileMuchLargerThanItsZip() throws Exception {
        assertRefused(zip(NAME, new byte[100_000]));

        assertNull(compareWithUnzip(zip(NAME, compressibleBytes(100_000))).problem);
    }

    @Test
    public void testThousandsOfDamagedZips() throws Exception {
        int complete = 0, partial = 0, refused = 0;
        for (int i = 0; i < 4000; i++) {
            int length = 600 + random.nextInt(3000);
            byte[] zip = zip(NAME, random.nextBoolean() ? randomBytes(length) : compressibleBytes(length));
            if (random.nextInt(4) == 0) {
                zip = lie(zip, random.nextInt(3) * 4, random.nextInt(4000) - 2000);
            }
            for (int edits = random.nextInt(4); edits > 0; edits--) {
                zip = damage(zip);
            }
            Decoded decoded = compareWithUnzip(zip);
            if (decoded.problem == null) {
                complete++;
            } else if (decoded.bytes.length > 0) {
                partial++;
            } else {
                refused++;
            }
        }
        // Otherwise this test shows little
        assertTrue(complete > 300);
        assertTrue(partial > 300);
        assertTrue(refused > 300);
    }

    @Test
    public void testThousandsOfDamagedZipsWithStoredFiles() throws Exception {
        int complete = 0, partial = 0, refused = 0;
        for (int i = 0; i < 4000; i++) {
            byte[] zip = zipStored(NAME, randomBytes(600 + random.nextInt(3000)));
            if (random.nextInt(4) == 0) {
                int field = random.nextInt(3) * 4;
                int difference = random.nextInt(4000) - 2000;
                zip = lieInHeader(random.nextInt(4) == 0 ? zip : lieInDirectory(zip, field, difference), field, difference);
            }
            for (int edits = random.nextInt(4); edits > 0; edits--) {
                zip = damage(zip);
            }
            Decoded decoded = compareWithUnzip(zip);
            if (decoded.problem == null) {
                complete++;
            } else if (decoded.bytes.length > 0) {
                partial++;
            } else {
                refused++;
            }
        }
        // Otherwise this test shows little
        assertTrue(complete > 300);
        assertTrue(partial > 300);
        assertTrue(refused > 300);
    }

    /** Changes, removes or adds a few bytes, mostly in the headers or in the directory. */
    private byte[] damage(byte[] zip) {
        int position = random.nextInt(zip.length);
        int area = random.nextInt(3);
        if (area == 0) {
            position = random.nextInt(HEADERS_LENGTH + 10);
        } else if (area == 1) {
            position = zip.length - 1 - random.nextInt(200);
        }
        byte[] start = Arrays.copyOf(zip, position);
        byte[] rest = Arrays.copyOfRange(zip, position, zip.length);
        switch (random.nextInt(4)) {
            case 0:
                rest[0] ^= 1 << random.nextInt(8);
                return join(start, rest);
            case 1:
                rest[0] = (byte) random.nextInt();
                return join(start, rest);
            case 2:
                return join(start, Arrays.copyOfRange(rest, Math.min(rest.length, 1 + random.nextInt(30)), rest.length));
            default:
                return join(start, randomBytes(1 + random.nextInt(30)), rest);
        }
    }

    private static class Decoded {
        byte[] bytes;
        /** Null if the file is complete. */
        String problem;
    }

    private void assertRefused(byte[] zip) throws Exception {
        Decoded decoded = compareWithUnzip(zip);
        assertNotNull(decoded.problem);
        assertEquals(0, decoded.bytes.length);
    }

    private Decoded compareWithUnzip(byte[] zip) throws Exception {
        File target = folder.getRoot();
        FileUtils.cleanDirectory(target);
        File unzipped = null;
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipUtils.unzipFromStream(in, target.getPath());
            File[] files = new File(target, "data").listFiles();
            if (files != null && files.length == 1 && files[0].isFile()) {
                unzipped = files[0];
            }
        } catch (IOException | IllegalArgumentException e) {
            // The build fails
        }

        Decoded decoded = new Decoded();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] encrypted = encrypt(zip);
        try {
            ZipDirectory directory = ZipDirectory.parse(encrypted, encrypted.length, KEY);
            if (directory == null) {
                throw new NotStreamableException("No directory");
            }
            try (ZipMediaDecoder decoder = new ZipMediaDecoder(directory, KEY)) {
                for (int start = 0; start < encrypted.length; start += CHUNK_SIZE) {
                    decoder.decode(Arrays.copyOfRange(encrypted, start, Math.min(start + CHUNK_SIZE, encrypted.length)), out);
                }
                decoder.finish();
            }
            assertEquals(directory.getSize(), out.size());
            assertEquals("The build gives another file, or none", unzipped, directory.getFile(target));
        } catch (NotStreamableException e) {
            decoded.problem = e.getMessage();
        }
        decoded.bytes = out.toByteArray();

        if (unzipped != null) {
            // A player that got the first bytes goes on with the built file
            byte[] expected = Files.readAllBytes(unzipped.toPath());
            assertTrue(decoded.bytes.length == expected.length || decoded.problem != null && decoded.bytes.length < expected.length);
            assertArrayEquals(Arrays.copyOf(expected, decoded.bytes.length), decoded.bytes);
        }
        return decoded;
    }

    private static byte[] encrypt(byte[] zip) throws Exception {
        byte[] iv = new byte[16];
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.ENCRYPT_MODE, KEY, new IvParameterSpec(iv));
        return join(iv, cipher.doFinal(zip));
    }

    private interface ZipWriter {
        void write(ZipOutputStream out) throws IOException;
    }

    private static byte[] zip(ZipWriter writer) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bytes)) {
            writer.write(out);
        }
        return bytes.toByteArray();
    }

    private static void add(ZipOutputStream out, String name, byte[] content) throws IOException {
        out.putNextEntry(new ZipEntry(name));
        out.write(content);
        out.closeEntry();
    }

    /** Like ZipUtils.zip(), for file names that not every system allows. */
    private static byte[] zip(String name, byte[] content) throws IOException {
        return zip(out -> {
            add(out, "data/", new byte[0]);
            add(out, name, content);
        });
    }

    /** Like ZipUtils.zipStored(), for file names that not every system allows. */
    private static byte[] zipStored(String name, byte[] content) throws IOException {
        return zip(out -> {
            add(out, "data/", new byte[0]);
            addStored(out, name, content, new byte[0]);
        });
    }

    private static void addStored(ZipOutputStream out, String name, byte[] content, byte[] extra) throws IOException {
        ZipEntry entry = new ZipEntry(name);
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(content.length);
        CRC32 crc = new CRC32();
        crc.update(content);
        entry.setCrc(crc.getValue());
        entry.setExtra(extra);
        out.putNextEntry(entry);
        out.write(content);
        out.closeEntry();
    }

    private static int getDirectory(byte[] zip) {
        return littleEndian(zip).getInt(zip.length - 22 + 16);
    }

    /** Where the data descriptor is, right behind the packed file. */
    private static int getDescriptor(byte[] zip) {
        return getDirectory(zip) - 16;
    }

    /** Changes a field in the header before a stored file. */
    private static byte[] lieInHeader(byte[] zip, int field, int difference) {
        return add(zip, 53 + 14 + field, difference);
    }

    private static byte[] lieInDirectory(byte[] zip, int field, int difference) {
        return add(zip, getDirectory(zip) + 51 + 16 + field, difference);
    }

    private static byte[] add(byte[] zip, int index, int difference) {
        byte[] changed = zip.clone();
        ByteBuffer buffer = littleEndian(changed);
        buffer.putInt(index, buffer.getInt(index) + difference);
        return changed;
    }

    /** Changes a field in the data descriptor and in the directory. */
    private static byte[] lie(byte[] zip, int field, int difference) {
        byte[] changed = zip.clone();
        ByteBuffer buffer = littleEndian(changed);
        int inDescriptor = getDescriptor(zip) + 4 + field;
        int inDirectory = getDescriptor(zip) + 16 + 51 + 16 + field;
        buffer.putInt(inDescriptor, buffer.getInt(inDescriptor) + difference);
        buffer.putInt(inDirectory, buffer.getInt(inDirectory) + difference);
        return changed;
    }

    /** Replaces the packed file. */
    private static byte[] withData(byte[] zip, byte[] deflated) {
        int descriptor = getDescriptor(zip);
        int difference = deflated.length - (descriptor - HEADERS_LENGTH);
        byte[] changed = join(Arrays.copyOf(zip, HEADERS_LENGTH), deflated, Arrays.copyOfRange(zip, descriptor, zip.length));
        littleEndian(changed).putInt(changed.length - 22 + 16, descriptor + difference + 16);
        return lie(changed, PACKED_SIZE, difference);
    }

    private static byte[] deflate(byte[] content, boolean isFinished) {
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        deflater.setInput(content);
        if (isFinished) {
            deflater.finish();
        }
        byte[] deflated = new byte[content.length];
        int length = deflater.deflate(deflated, 0, deflated.length, Deflater.SYNC_FLUSH);
        deflater.end();
        return Arrays.copyOf(deflated, length);
    }

    private static byte[] replace(byte[] zip, String text, String replacement) {
        String zipText = new String(zip, StandardCharsets.ISO_8859_1);
        return zipText.replace(text, replacement).getBytes(StandardCharsets.ISO_8859_1);
    }

    private static byte[] remove(byte[] bytes, int start, int length) {
        return join(Arrays.copyOf(bytes, start), Arrays.copyOfRange(bytes, start + length, bytes.length));
    }

    private static byte[] join(byte[]... parts) {
        ByteBuffer joined = ByteBuffer.allocate(Arrays.stream(parts).mapToInt(part -> part.length).sum());
        Arrays.stream(parts).forEach(joined::put);
        return joined.array();
    }

    private static ByteBuffer littleEndian(byte[] bytes) {
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }

    /** To about half of their size. */
    private byte[] compressibleBytes(int length) {
        byte[] bytes = randomBytes(length);
        for (int i = 0; i < length; i++) {
            bytes[i] &= 0x0F;
        }
        return bytes;
    }

    private byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        random.nextBytes(bytes);
        return bytes;
    }

}
