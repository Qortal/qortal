package org.qortal.test.arbitrary;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.qortal.arbitrary.stream.MediaFormat;
import org.qortal.arbitrary.stream.MediaFormat.Needed;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class MediaFormatTests {

    private static final int MIB = 1024 * 1024;
    /** Of the video after its boxes. More than the tests read. */
    private static final long SIZE = 100L * MIB;

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void testMedia() {
        for (String type : new String[] {"ftyp", "moov", "mdat", "wide", "free"}) {
            assertTrue(type, MediaFormat.isMedia(box(type, 32)));
        }
        assertTrue("WebM", MediaFormat.isMedia(bytes(0x1A45DFA3_01000000L)));
        assertTrue("MP3", MediaFormat.isMedia(bytes(0xFFFB9064_00000000L)));
        assertTrue("AAC", MediaFormat.isMedia(bytes(0xFFF15080_00000000L)));
        for (String start : new String[] {"ID3\3....", "OggS\0...", "fLaC....", "RIFF....WAVE", "FLV\1...."}) {
            assertTrue(start, MediaFormat.isMedia(bytes(start)));
        }
        assertTrue("With a 64-bit length", MediaFormat.isMedia(bytes(0x00000001_66726565L)));
        assertTrue("3 GB", MediaFormat.isMedia(bytes(0xB2D05E00_6D646174L)));
    }

    @Test
    public void testOtherData() {
        assertFalse("PNG", MediaFormat.isMedia(bytes(0x89504E47_0D0A1A0AL)));
        assertFalse("JPEG", MediaFormat.isMedia(bytes(0xFFD8FFE0_00104A46L)));
        for (String start : new String[] {"", "OggS", "qortalEncryptedData", "<!DOCTYPE html>", "{\"title\":\"ftyp\"}",
                "The free encyclopedia", "The wide world", "100 free fonts", "ID3 tags explained", "FLV is an old format", "OggS pages"}) {
            assertFalse(start, MediaFormat.isMedia(bytes(start)));
        }
    }

    @Test
    public void testCompressedMedia() {
        for (byte[] start : new byte[][] {box("ftyp", 32), bytes(0x1A45DFA3_01000000L), bytes(0xFFFB9064_00000000L), bytes(0xFFF15080_00000000L),
                bytes("ID3\4...."), bytes("OggS\0..."), bytes("fLaC...."), bytes("FLV\1....")}) {
            assertTrue(new String(start, StandardCharsets.ISO_8859_1), MediaFormat.isCompressedMedia(start));
        }
        assertFalse("WAV", MediaFormat.isCompressedMedia(bytes("RIFF....WAVE")));
        assertFalse("AVI", MediaFormat.isCompressedMedia(bytes("RIFF....AVI ")));
        assertFalse("UTF-16", MediaFormat.isCompressedMedia(bytes(0xFFFE3100_0D000A00L)));
        assertFalse("Text", MediaFormat.isCompressedMedia(bytes("<!DOCTYPE html>")));
        assertFalse("Too short", MediaFormat.isCompressedMedia(bytes("OggS")));
    }

    @Test
    public void testIndexInFront() throws IOException {
        byte[] start = join(box("ftyp", 32), box("uuid", 40), box("moov", 3 * MIB), box("mdat", 100));
        long indexEnd = 32 + 40 + 3 * MIB;

        assertEquals(indexEnd + MIB, neededToStart(start, start.length, SIZE));
        // The file ends soon after the index
        assertEquals(indexEnd + 1000, neededToStart(start, start.length, indexEnd + 1000));
    }

    @Test
    public void testFirstSecondsAreWaitedFor() throws IOException {
        // 100 MiB in 1000 s, so 1 MiB in 10 s, and twice as much in 500 s
        assertFirstSeconds(MIB, 0, 1000, 1000 * 1000);
        assertFirstSeconds(2 * MIB, 0, 1000, 500 * 1000);
        assertFirstSeconds(2 * MIB, 1, 90000, 500 * 90000);

        assertFirstSeconds("Limits", 8 * MIB, 0, 1000, 3000);
        assertFirstSeconds("Limits", MIB / 8, 0, 1, 0xFFFFFFFFL);
        assertFirstSeconds("Limits", MIB / 8, 1, 1, Long.MAX_VALUE);

        assertFirstSeconds("Unknown", MIB, 0, 1000, 0);
        assertFirstSeconds("Unknown", MIB, 0, 0, 1000);
        assertFirstSeconds("Unknown", MIB, 1, 1000, -1);

        byte[] index = index(8, 0, 1000, 500 * 1000);
        index[12] = 'f'; // Another box comes first
        assertEquals(2000 + MIB, neededToStart(index, index.length, SIZE));
    }

    @Test
    public void testIndexAtTheEnd() throws IOException {
        byte[] start = join(box("ftyp", 32), box("wide", 8), box("mdat", 100));
        assertEquals(SIZE, neededToStart(start, start.length, SIZE));

        // The index is behind the first 32 MiB, or there is none
        start = join(box("ftyp", 32), Arrays.copyOf(box("free", 0, 33 * MIB), 100));
        assertEquals(SIZE, neededToStart(start, start.length, SIZE));
        start = box("ftyp", 32);
        assertEquals(start.length, neededToStart(start, start.length, start.length));
    }

    @Test
    public void testFragments() throws IOException {
        // Chrome wants to know all fragments before it plays the first one
        byte[] index = join(box("ftyp", 32), box("moov", 2000));
        for (String next : new String[] {"moof", "sidx"}) {
            byte[] start = join(index, box(next, 100));
            assertEquals(next, SIZE, neededToStart(start, start.length, SIZE));
            start = join(index, box("free", 40), box(next, 100));
            assertEquals(next, SIZE, neededToStart(start, start.length, SIZE));
            assertEquals("Not known yet", 2032 + MIB, neededToStart(start, 2032 + 40 + 15, SIZE));
        }

        byte[] start = join(index, box("free", 40), box("mdat", 100));
        assertEquals(2032 + MIB, neededToStart(start, start.length, SIZE));
        assertEquals("The index is the last box", 2032, neededToStart(index, 2032, 2032));
    }

    @Test
    public void testOnlyAvailableBytesAreRead() throws IOException {
        byte[] start = join(box("ftyp", 32), index(8, 0, 1000, 500 * 1000), box("mdat", 100));
        // What isn't written yet may be anything
        for (int available : new int[] {0, 15}) {
            assertEquals(16, neededToStart(new byte[0], available, SIZE));
        }
        for (int available : new int[] {16, 32, 47}) {
            assertEquals(32 + 16, neededToStart(Arrays.copyOf(start, available), available, SIZE));
        }
        for (int available : new int[] {48, 87}) {
            assertEquals(32 + 56, neededToStart(Arrays.copyOf(start, available), available, SIZE));
        }
        assertEquals(32 + 2000 + 2 * MIB, neededToStart(Arrays.copyOf(start, 88), 88, SIZE));
    }

    @Test
    public void testLongBox() throws IOException {
        // The real length follows the type
        byte[] index = Arrays.copyOf(box("moov", 1, 4000), 100);
        assertEquals(32 + 4000 + MIB, neededToStart(join(box("ftyp", 32), index), 100, SIZE));
        byte[] tooLong = box("moov", 1, 33L * MIB);
        assertEquals(SIZE, neededToStart(join(box("ftyp", 32), tooLong), 100, SIZE));
    }

    @Test
    public void testDamagedBoxes() throws IOException {
        assertEquals(SIZE, neededToStart(join(box("ftyp", 32), box("free", 0, 0)), 48, SIZE));
        assertEquals(SIZE, neededToStart(join(box("ftyp", 32), box("free", 1, -1000)), 48, SIZE));
        assertEquals("Too short", 32 + 55 + MIB, neededToStart(join(box("ftyp", 32), box("moov", 55)), 87, SIZE));
        assertEquals("Longer than the file", 60, neededToStart(join(box("ftyp", 32), box("moov", 4000)), 48, 60));

        // This would take very long to look through
        byte[][] boxes = new byte[1000][];
        Arrays.fill(boxes, box("free", 8));
        boxes[999] = box("moov", 100);
        byte[] start = join(boxes);
        assertEquals(SIZE, neededToStart(start, start.length, SIZE));
    }

    @Test
    public void testOtherFormats() throws IOException {
        byte[] start = new byte[100];
        new Random(1).nextBytes(start);
        start[4] = 0;
        assertEquals(MIB, neededToStart(start, start.length, SIZE));
        assertEquals(5000, neededToStart(start, start.length, 5000));
    }

    @Test
    public void testNeededEnd() throws IOException {
        // 10 of 20 s
        byte[] index = index(8, 0, 1000, 20 * 1000);
        for (int headerLength : new int[] {8, 16}) {
            byte[] media = headerLength == 8 ? box("mdat", 4 * MIB) : Arrays.copyOf(box("mdat", 1, 4 * MIB), 4 * MIB);
            byte[] video = join(box("ftyp", 32), box("wide", 8), media, index, box("free", 40));
            int mediaEnd = 40 + 4 * MIB;
            // A browser asks for the whole block that the index starts in
            int end = 4 * MIB;
            for (int available : new int[] {56, 100_000, mediaEnd, mediaEnd + 55}) {
                assertNeeded(40 + MIB, end, needed(video, available, video.length));
            }
            for (int available : new int[] {56, 100_000, mediaEnd, video.length}) {
                assertNeeded(40 + video.length / 2, end, needed(video, available, end));
            }
            assertNeeded(40 + video.length / 2, end, needed(video, video.length, video.length));
        }
    }

    @Test
    public void testLongVideoWithoutItsIndex() throws IOException {
        // Not the 10 seconds of a clip: they would be there long before the player can start
        for (int[] sizes : new int[][] {{200, 1}, {900, 3}, {4000, 8}}) {
            long size = (long) sizes[0] * MIB;
            long mediaEnd = size - 1000;
            byte[] video = join(box("ftyp", 32), box("mdat", 1, mediaEnd - 32));
            assertNeeded(32 + sizes[1] * MIB, size - 32 * 1024, needed(video, 48, size, size));
        }
    }

    @Test
    public void testNoIndexAtTheEnd() throws IOException {
        byte[] start = join(box("ftyp", 32), box("mdat", MIB));
        for (byte[] end : new byte[][] {new byte[0], new byte[8], new byte[4000], box("free", 4000), box("moof", 4000), Arrays.copyOf(box("moov", 5000), 4000),
                join(index(8, 0, 1000, 1000), box("moof", 100))}) {
            byte[] video = Arrays.copyOf(join(start, end), start.length + end.length);
            assertNeeded(video.length, video.length, needed(video, 32 + 16, 32 + MIB));
        }
        // It is behind the end of the file, or too long
        byte[] video = join(box("ftyp", 32), box("mdat", 1, Long.MAX_VALUE));
        assertNeeded(SIZE, SIZE, needed(video, video.length, SIZE, SIZE));
        video = join(box("ftyp", 32), box("mdat", 0, 0));
        assertNeeded(SIZE, SIZE, needed(video, 48, SIZE, SIZE));
        video = Arrays.copyOf(join(box("ftyp", 32), box("mdat", 100)), 48);
        assertNeeded(SIZE, SIZE, needed(video, 48, SIZE, SIZE));
        assertNeeded(32 + MIB, 0, needed(video, 48, 32 * MIB + 132, 32 * MIB + 132));
        assertNeeded(32 * MIB + 133, 32 * MIB + 133, needed(video, 48, 32 * MIB + 133, 32 * MIB + 133));
    }

    private static void assertNeeded(long start, long end, Needed needed) {
        assertEquals("From the start", start, needed.start);
        assertEquals("At the end", end, needed.end);
    }

    private Needed needed(byte[] video, long available, long availableEnd) throws IOException {
        return needed(video, available, availableEnd, video.length);
    }

    private Needed needed(byte[] video, long available, long availableEnd, long size) throws IOException {
        Path file = folder.getRoot().toPath().resolve("video");
        Files.write(file, video);
        try (SeekableByteChannel channel = Files.newByteChannel(file)) {
            return MediaFormat.neededToStart(channel, available, availableEnd, size);
        }
    }

    private void assertFirstSeconds(long length, int version, int unitsPerSecond, long duration) throws IOException {
        this.assertFirstSeconds("", length, version, unitsPerSecond, duration);
    }

    private void assertFirstSeconds(String message, long length, int version, int unitsPerSecond, long duration) throws IOException {
        for (int headerLength : new int[] {8, 16}) {
            byte[] start = join(box("ftyp", 32), index(headerLength, version, unitsPerSecond, duration));
            assertEquals(message, 32 + 2000 + length, neededToStart(start, start.length, SIZE));
        }
    }

    private long neededToStart(byte[] start, long available, long size) throws IOException {
        Needed needed = needed(start, available, size, size);
        assertEquals(size, needed.end);
        return needed.start;
    }

    private static byte[] box(String type, int length) {
        return Arrays.copyOf(box(type, length, 0), length);
    }

    private static byte[] box(String type, int length, long longLength) {
        return ByteBuffer.allocate(16).putInt(length).put(bytes(type)).putLong(longLength).array();
    }

    /** An index of 2000 bytes, with the duration in its first box. */
    private static byte[] index(int headerLength, int version, int unitsPerSecond, long duration) {
        ByteBuffer index = ByteBuffer.allocate(2000);
        if (headerLength == 16) {
            index.putInt(1).put(bytes("moov")).putLong(2000);
        } else {
            index.putInt(2000).put(bytes("moov"));
        }
        index.putInt(108).put(bytes("mvhd")).putInt(version << 24);
        index.position(index.position() + (version == 1 ? 16 : 8));
        index.putInt(unitsPerSecond);
        if (version == 1) {
            index.putLong(duration);
        } else {
            index.putInt((int) duration);
        }
        return index.array();
    }

    private static byte[] join(byte[]... parts) {
        ByteBuffer joined = ByteBuffer.allocate(Arrays.stream(parts).mapToInt(part -> part.length).sum());
        Arrays.stream(parts).forEach(joined::put);
        return joined.array();
    }

    private static byte[] bytes(long number) {
        return ByteBuffer.allocate(Long.BYTES).putLong(number).array();
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

}
