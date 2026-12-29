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
import static org.junit.Assert.assertTrue;

/** What a player needs of a song before it can play. See MediaFormatTests for videos. */
public class AudioFormatTests {

    private static final int KIB = 1024;
    private static final long MIB = 1024 * 1024;
    /** Of the song. More than the tests read. */
    private static final long SIZE = 20 * MIB;
    private static final long MIN = 256 * KIB;
    /** The start of the block with the last page of 65307 bytes. */
    private static final long OGG_END = SIZE - 64 * KIB;
    private static final int PICTURE_LENGTH = 300_000;

    private static final int MP3_128 = 0xFFFB9064;
    private static final int MP3_320 = 0xFFFBE064;

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void testMp3() throws IOException {
        assertStart(MIN, mp3(MP3_128, 44100, 0));
        assertStart(10 * 40_000, mp3(MP3_320, 44100, 0));
        // The rate of the first frame may be lower than that of the others, but it is no more than that
        assertStart(MIN, mp3(0xFFFB1064, 44100, 0));
        assertStart(MIN, mp3(0xFFF3E064, 22050, 0));
        // A rate that doesn't exist: it can be any
        for (int header : new int[] {0xFFFBF064, 0xFFFB0064, 0xFFFB9C64, 0xFFEB9064, 0xFFFD9064}) {
            assertStart(Integer.toHexString(header), 10 * 40_000, mp3(header, 44100, 0));
        }
    }

    @Test
    public void testMp3WithVariableRate() throws IOException {
        // 200 s
        long frames = 200 * 44100 / 1152;
        for (int[] kind : new int[][] {{MP3_128, 32}, {MP3_128 | 0xC0, 17}}) {
            byte[] song = mp3(kind[0], 44100, kind[1]);
            ByteBuffer.wrap(song).position(4 + kind[1] + 4).putInt(3).putInt((int) frames).putInt(7_000_000);
            assertAbout(350_000, needed(song).start);
            // Without the number of frames
            ByteBuffer.wrap(song).putInt(4 + kind[1] + 4, 2);
            assertStart(10 * 40_000, song);
            ByteBuffer.wrap(song).position(4 + kind[1] + 4).putInt(3).putInt(0);
            assertStart(10 * 40_000, song);
        }
        // Half as many samples in a frame, and at half the rate
        byte[] song = mp3(0xFFF39064, 22050, 17);
        ByteBuffer.wrap(song).position(4 + 17 + 4).putInt(3).putInt(200 * 22050 / 576).putInt(7_000_000);
        assertAbout(350_000, needed(song).start);
    }

    @Test
    public void testMp3WithTag() throws IOException {
        for (int version = 2; version <= 4; version++) {
            byte[] text = frame(version, "TIT2", 50);
            byte[] picture = frame(version, "APIC", PICTURE_LENGTH);

            byte[] plain = tag(version, 0, text, frame(version, "TALB", 20), new byte[500]);
            assertStart("Version " + version, plain.length + MIN, join(plain, mp3(MP3_128, 44100, 0)));
            byte[] full = tag(version, 0, text);
            assertStart("Without empty bytes " + version, full.length + MIN, join(full, mp3(MP3_128, 44100, 0)));

            byte[] tag = tag(version, 0, text, picture, new byte[500]);
            assertStart("Picture " + version, tag.length + 64 * 16_000, join(tag, mp3(MP3_128, 44100, 0)));
            assertStart("Picture " + version, tag.length + 64 * 40_000, join(tag, mp3(MP3_320, 44100, 0)));
        }
    }

    @Test
    public void testUnusualTags() throws IOException {
        byte[] song = mp3(MP3_128, 44100, 0);
        byte[] text = frame(3, "TIT2", 50);
        // An extended header, with its own length or with the length of what follows
        byte[] tag = tag(3, 0x40, number(6), new byte[6], text, new byte[500]);
        assertStart(tag.length + MIN, join(tag, song));
        tag = tag(4, 0x40, number(6), new byte[2], frame(4, "TIT2", 50), new byte[500]);
        assertStart(tag.length + MIN, join(tag, song));
        // A copy of the header at the end
        tag = tag(4, 0x10, frame(4, "TIT2", 50));
        assertStart(tag.length + 10 + MIN, join(tag, new byte[10], song));

        // Two of them, and the picture is in the first one
        tag = join(tag(3, 0, frame(3, "APIC", 2000)), tag(3, 0, text));
        assertStart(tag.length + 64 * 16_000, join(tag, song));
        // Some empty bytes before the first frame: it can have any rate
        tag = join(tag(3, 0, text), new byte[1000]);
        assertStart(tag.length - 1000 + 10 * 40_000, join(tag, song));

        // If it can't be read, there may be a picture
        tag = tag(3, 0, text, "?".repeat(20).getBytes(StandardCharsets.ISO_8859_1));
        assertStart(tag.length + 64 * 16_000, join(tag, song));
        byte[] tooLong = frame(3, "TIT2", 50);
        ByteBuffer.wrap(tooLong).putInt(4, -1);
        tag = tag(3, 0, tooLong);
        assertStart(tag.length + 64 * 16_000, join(tag, song));
        tag = tag(3, 0x40, number(-1), new byte[6], text);
        assertStart(tag.length + 64 * 16_000, join(tag, song));
    }

    @Test
    public void testTagThatIsNotThereYet() throws IOException {
        byte[] tag = tag(3, 0, frame(3, "APIC", 1_000_000));
        byte[] song = join(tag, mp3(MP3_128, 44100, 0));
        assertEquals("Its first 10 seconds at any rate", tag.length + 400_000, needed(song, 100_000, SIZE).start);
        assertEquals(tag.length + 400_000, needed(song, tag.length + 20, SIZE).start);
        assertEquals(tag.length + 64 * 16_000, needed(song, tag.length + 56, SIZE).start);
        // It is longer than the file
        assertAll(needed(song, 100_000, 1_000_000), 1_000_000);
        // Only tags
        byte[] tags = join(tag(3, 0), tag(3, 0), tag(3, 0), tag(3, 0));
        assertTrue(needed(tags, tags.length, tags.length).start <= tags.length);
    }

    @Test
    public void testAac() throws IOException {
        byte[] song = join(number(0xFFF15080), new byte[1000]);
        assertNeeded(10 * 40_000, SIZE - 32 * KIB, needed(song));
        byte[] tag = tag(4, 0, frame(4, "APIC", PICTURE_LENGTH));
        assertNeeded(tag.length + 64 * 40_000, SIZE - 32 * KIB, needed(join(tag, song)));
        // A short one
        assertAll(needed(song, song.length, 300_000), 300_000);
    }

    @Test
    public void testOgg() throws IOException {
        byte[] sound = page(1, 48_000, 4000);
        byte[] head = page(2, 0, 19);
        assertNeeded(head.length + 60 + 27 + 1 + 400_000, OGG_END, needed(join(head, page(0, 0, 60), sound)));

        // A picture of many pages, most of which no packet ends in
        byte[] pages = join(head, page(0, -1, 65025), page(1, -1, 65025), page(1, 0, 30_000));
        byte[] song = join(pages, sound);
        assertNeeded(pages.length + 400_000, OGG_END, needed(song));
        assertNeeded(head.length + 2 * (27 + 255 + 65025) + 400_000, OGG_END, needed(song, 130_700, SIZE));
        assertNeeded(head.length + 400_000, OGG_END, needed(join(head, sound), 70, SIZE));
        assertAll(needed(song, song.length, 400_000), 400_000);
    }

    @Test
    public void testFlac() throws IOException {
        for (int pictureLength : new int[] {100, PICTURE_LENGTH}) {
            byte[] info = flacInfo(44100, 200 * 44100);
            byte[] song = join("fLaC".getBytes(StandardCharsets.US_ASCII), info, flacBlock(6, pictureLength), flacBlock(0x84, 40));
            assertStart(song.length + SIZE / 20, Arrays.copyOf(song, song.length + 100));
            if (pictureLength == PICTURE_LENGTH) {
                assertEquals("The last block isn't there yet", song.length - 44 + MIN, needed(song, 1000, SIZE).start);
            }
        }
        // Its length is unknown, or it is silent
        byte[] song = join("fLaC".getBytes(StandardCharsets.US_ASCII), flacInfo(44100, 0), flacBlock(0x84, 40), new byte[60]);
        assertStart(song.length - 60 + MIB, song);
        song = join("fLaC".getBytes(StandardCharsets.US_ASCII), flacInfo(44100, 44100 * 3600L), flacBlock(0x84, 40), new byte[60]);
        assertStart(song.length - 60 + MIN, song);
        assertAll(needed(song, song.length, 1000), 1000);
    }

    @Test
    public void testWav() throws IOException {
        byte[] list = join("LIST".getBytes(StandardCharsets.US_ASCII), lowNumber(5), new byte[6]);
        for (byte[] extra : new byte[][] {new byte[0], list}) {
            byte[] start = join("RIFF....WAVE".getBytes(StandardCharsets.US_ASCII), wavFormat(176_400), extra, "data".getBytes(StandardCharsets.US_ASCII));
            int from = start.length + 4;
            assertStart(from + 1_764_000, join(start, lowNumber((int) SIZE - from), new byte[60]));
            // Something comes after it
            byte[] song = join(start, lowNumber((int) SIZE - from - 5000), new byte[60]);
            assertNeeded(from + 1_764_000, SIZE - 32 * KIB, needed(song));
            // Too much to read at once: then it waits for the whole file
            long size = 100 * MIB;
            byte[] most = join(start, lowNumber((int) (68 * MIB) - from), new byte[60]);
            assertNeeded(from + 1_764_000, 68 * MIB, needed(most, most.length, size));
            byte[] more = join(start, lowNumber((int) (68 * MIB) - from - 1), new byte[60]);
            assertNeeded(size, size, needed(more, more.length, size));
            // It says nothing, as when it is written to a pipe
            assertStart(from + 1_764_000, join(start, lowNumber(-1), new byte[60]));
        }
        byte[] slow = join("RIFF....WAVE".getBytes(StandardCharsets.US_ASCII), wavFormat(8000), "data".getBytes(StandardCharsets.US_ASCII), lowNumber((int) SIZE - 44), new byte[60]);
        assertStart(44 + MIN, slow);
        byte[] tag = tag(3, 0, frame(3, "TIT2", 50));
        assertStart(tag.length + 44 + MIN, join(tag, slow));
        // Most of AVI's index is at the end, and it isn't played by browsers
        assertStart(MIB, join("RIFF....AVI LIST".getBytes(StandardCharsets.US_ASCII), new byte[100]));
    }

    @Test
    public void testMp4WithPicture() throws IOException {
        // 200 s
        byte[] duration = box("mvhd", join(new byte[12], number(1000), number(200_000), new byte[80]));
        long perSecond = SIZE / 200;
        for (byte[] version : new byte[][] {new byte[4], new byte[0]}) { // MOV has none
            byte[] list = box("ilst", box("\u00a9nam", new byte[30]), box("covr", box("data", new byte[PICTURE_LENGTH])));
            byte[] tags = box("udta", box("meta", version, box("hdlr", new byte[25]), list));
            byte[] song = join(box("ftyp", new byte[24]), box("moov", duration, box("trak", new byte[500]), tags));
            assertAbout(song.length + Math.min(perSecond * 64, 5_200_000), needed(song).start);
            assertAbout(song.length + perSecond * 10, needed(song, 1000, SIZE).start);
            // The index has a 64-bit length
            byte[] index = join(duration, box("trak", new byte[500]), tags);
            song = join(box("ftyp", new byte[24]), number(1), "moov".getBytes(StandardCharsets.US_ASCII), number(0), number(16 + index.length), index);
            assertAbout(song.length + Math.min(perSecond * 64, 5_200_000), needed(song).start);
        }
        for (byte[] tags : new byte[][] {box("udta", box("meta", new byte[4], box("ilst", box("\u00a9nam", new byte[30])))),
                box("covr", new byte[100]), box("udta", box("covr", new byte[100])), box("udta", new byte[4])}) {
            byte[] song = join(box("ftyp", new byte[24]), box("moov", duration, box("trak", new byte[500]), tags));
            assertAbout(song.length + perSecond * 10, needed(song).start);
        }
    }

    @Test
    public void testDamagedFiles() throws IOException {
        Random random = new Random(1);
        byte[][] songs = {join(tag(3, 0, frame(3, "TIT2", 50), frame(3, "APIC", 300)), mp3(MP3_128, 44100, 32)), join(page(2, 0, 19), page(0, 0, 600), page(1, 9, 40)),
                join("fLaC".getBytes(StandardCharsets.US_ASCII), flacInfo(44100, 5000), flacBlock(6, 300), flacBlock(0x84, 40)),
                join("RIFF....WAVE".getBytes(StandardCharsets.US_ASCII), wavFormat(8000), "data".getBytes(StandardCharsets.US_ASCII), lowNumber(100), new byte[100])};
        for (byte[] song : songs) {
            for (int i = 0; i < 2000; i++) {
                byte[] damaged = song.clone();
                for (int k = 0; k < 4; k++) {
                    damaged[4 + random.nextInt(damaged.length - 4)] = (byte) random.nextInt();
                }
                int available = 16 + random.nextInt(damaged.length - 15);
                for (long size : new long[] {damaged.length, SIZE}) {
                    Needed needed = needed(damaged, available, size);
                    assertTrue(needed.start > 0 && needed.start <= size && needed.end >= needed.start - 1 && needed.end <= size);
                }
            }
        }
    }

    private void assertStart(long expected, byte[] song) throws IOException {
        this.assertStart("", expected, song);
    }

    private void assertStart(String message, long expected, byte[] song) throws IOException {
        Needed needed = needed(song);
        assertEquals(message, expected, needed.start);
        assertEquals(message, SIZE, needed.end);
    }

    private static void assertAbout(long expected, long actual) {
        assertEquals(expected, actual, expected / 100.0);
    }

    private static void assertNeeded(long start, long end, Needed needed) {
        assertEquals("From the start", start, needed.start);
        assertEquals("At the end", end, needed.end);
    }

    private static void assertAll(Needed needed, long size) {
        assertNeeded(size, size, needed);
    }

    private Needed needed(byte[] song) throws IOException {
        return needed(song, song.length, SIZE);
    }

    private Needed needed(byte[] song, long available, long size) throws IOException {
        Path file = folder.getRoot().toPath().resolve("song");
        Files.write(file, song);
        try (SeekableByteChannel channel = Files.newByteChannel(file)) {
            return MediaFormat.neededToStart(channel, available, size, size);
        }
    }

    /** The first frame. With a table of its frames if it has a variable rate: so many bytes after the header. */
    private static byte[] mp3(int header, int sampleRate, int table) {
        ByteBuffer frame = ByteBuffer.allocate(200).putInt(header);
        if (table > 0) {
            frame.position(4 + table);
            frame.put("Xing".getBytes(StandardCharsets.US_ASCII));
        }
        return frame.array();
    }

    private static byte[] tag(int version, int flags, byte[]... parts) {
        byte[] content = join(parts);
        return join("ID3".getBytes(StandardCharsets.US_ASCII), new byte[] {(byte) version, 0, (byte) flags}, sevenBits(content.length), content);
    }

    private static byte[] frame(int version, String type, int length) {
        byte[] content = new byte[length];
        Arrays.fill(content, (byte) 'x');
        if (version == 2) {
            String shortType = type.equals("APIC") ? "PIC" : type.substring(0, 3);
            return join(shortType.getBytes(StandardCharsets.US_ASCII), Arrays.copyOfRange(number(length), 1, 4), content);
        }
        return join(type.getBytes(StandardCharsets.US_ASCII), version == 3 ? number(length) : sevenBits(length), new byte[2], content);
    }

    private static byte[] page(int flags, long position, int length) {
        int partCount = Math.min(length / 255 + 1, 255);
        byte[] parts = new byte[partCount];
        Arrays.fill(parts, (byte) 255);
        if (length < 255 * 255) {
            parts[partCount - 1] = (byte) (length % 255);
        }
        byte[] header = ByteBuffer.allocate(27).put("OggS".getBytes(StandardCharsets.US_ASCII)).put((byte) 0).put((byte) flags)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(position).array();
        header[26] = (byte) partCount;
        return join(header, parts, new byte[length]);
    }

    private static byte[] flacInfo(int sampleRate, long samples) {
        byte[] content = ByteBuffer.allocate(34).putShort((short) 4096).putShort((short) 4096).putInt(0).putShort((short) 0)
                .putLong((long) sampleRate << 44 | 1L << 41 | 15L << 36 | samples).array();
        return join(new byte[] {0, 0, 0, 34}, content);
    }

    private static byte[] flacBlock(int type, int length) {
        return join(number(type << 24 | length), new byte[length]);
    }

    private static byte[] wavFormat(int bytesPerSecond) {
        return join("fmt ".getBytes(StandardCharsets.US_ASCII), lowNumber(16), new byte[8], lowNumber(bytesPerSecond), new byte[4]);
    }

    private static byte[] box(String type, byte[]... parts) {
        byte[] content = join(parts);
        return join(number(8 + content.length), type.getBytes(StandardCharsets.ISO_8859_1), content);
    }

    private static byte[] number(int number) {
        return ByteBuffer.allocate(4).putInt(number).array();
    }

    private static byte[] lowNumber(int number) {
        return number(Integer.reverseBytes(number));
    }

    private static byte[] sevenBits(int number) {
        return new byte[] {(byte) (number >> 21), (byte) (number >> 14 & 0x7F), (byte) (number >> 7 & 0x7F), (byte) (number & 0x7F)};
    }

    private static byte[] join(byte[]... parts) {
        ByteBuffer joined = ByteBuffer.allocate(Arrays.stream(parts).mapToInt(part -> part.length).sum());
        Arrays.stream(parts).forEach(joined::put);
        return joined.array();
    }

}
