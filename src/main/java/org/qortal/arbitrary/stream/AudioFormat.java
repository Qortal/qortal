package org.qortal.arbitrary.stream;

import org.apache.commons.io.IOUtils;
import org.qortal.arbitrary.stream.MediaFormat.Needed;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;

/** What a player needs of an audio file before it can play, for all but MP4. Measured in Chromium, which needs the most. */
class AudioFormat {

    /** Less than this isn't enough for some formats, however short it plays. */
    private static final long MIN_LENGTH = 256 * 1024L;
    private static final long MAX_LENGTH = 8 * 1024 * 1024L;
    /** Bytes per second of an MP3 file: at most, and at least if we only know one that may be too low. */
    private static final int MAX_MP3_RATE = 320 * 1000 / 8;
    private static final int MIN_MP3_RATE = 128 * 1000 / 8;
    /** The first frame of an MP3 file, as far as we look into it. */
    private static final int FRAME_START_LENGTH = 56;
    private static final int MAX_TAGS = 3;
    private static final int MAX_BLOCKS = 200;
    private static final int OGG_PAGE_HEADER_LENGTH = 27;
    /** Players look for the length of an Ogg file in its last page, which has at most this size. */
    private static final int MAX_OGG_PAGE_LENGTH = 65307;
    /** And for tags in the last bytes of an AAC file. */
    private static final int END_TAG_LENGTH = 128;

    // In kbit/s
    private static final int[] MPEG_1_RATES = {0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320};
    private static final int[] MPEG_2_RATES = {0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160};
    private static final int[] MPEG_1_SAMPLE_RATES = {44100, 48000, 32000};

    /** @return null if it is something else */
    static Needed neededToStart(SeekableByteChannel file, long available, long size) throws IOException {
        long start = 0;
        boolean hasPicture = false;
        for (int i = 0; ; i++) {
            if (start + FRAME_START_LENGTH > size) {
                return Needed.all(size);
            }
            if (start + FRAME_START_LENGTH > available) {
                // Most tags have a picture, so more is needed than this
                return upTo(start + 10L * MAX_MP3_RATE, size);
            }
            ByteBuffer header = read(file, start, FRAME_START_LENGTH);
            String type = new String(header.array(), 0, 4, StandardCharsets.ISO_8859_1);
            if (type.startsWith("ID3") && i < MAX_TAGS) {
                long length = 10 + getTagNumber(header, 6) + ((header.get(5) & 0x10) != 0 ? 10 : 0);
                if (start + length + FRAME_START_LENGTH <= available) {
                    hasPicture |= hasPicture(file, start, header, start + length);
                }
                start += length;
                continue;
            }

            switch (type) {
                case "fLaC":
                    return neededOfFlac(file, start, available, size, hasPicture);
                case "OggS":
                    return neededOfOgg(file, start, available, size);
                case "RIFF":
                    return neededOfWav(file, start, header, available, size);
                default:
            }

            int number = header.getInt(0);
            if (number >>> 21 == 0x7FF && (number >>> 17 & 3) == 0) { // AAC
                return withEnd(start + lengthOf(MAX_MP3_RATE, hasPicture), size - END_TAG_LENGTH, size);
            }
            if (number >>> 21 != 0x7FF && start == 0) {
                return null;
            }
            // Or some empty bytes after the tag
            return upTo(start + lengthOf(getMp3Rate(header), hasPicture), size);
        }
    }

    private static Needed upTo(long start, long size) {
        return new Needed(Math.min(start, size), size);
    }

    /** The end as well, from the block that this position is in, unless that is so much that it is read as a whole. */
    private static Needed withEnd(long start, long end, long size) {
        long block = MediaFormat.toBlock(Math.max(end, 0));
        return start < block && size - block <= MediaFormat.MAX_BOX_LENGTH ? new Needed(start, block) : Needed.all(size);
    }

    private static long lengthOf(double bytesPerSecond, boolean hasPicture) {
        return Math.max(MIN_LENGTH, MediaFormat.lengthOf(bytesPerSecond, hasPicture, MAX_LENGTH));
    }

    private static ByteBuffer read(SeekableByteChannel file, long position, int length) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(length);
        IOUtils.readFully(file.position(position), buffer);
        return buffer.flip();
    }

    /** With 7 bits in each of its 4 bytes. */
    private static long getTagNumber(ByteBuffer buffer, int index) {
        long number = 0;
        for (int i = index; i < index + 4; i++) {
            number = number << 7 | buffer.get(i) & 0x7F;
        }
        return number;
    }

    /** Whether the tag has a picture. Also if we can't tell. */
    private static boolean hasPicture(SeekableByteChannel file, long tag, ByteBuffer header, long end) throws IOException {
        int version = header.get(3);
        boolean isOld = version == 2;
        int headerLength = isOld ? 6 : 10;
        long position = tag + 10;
        if ((header.get(5) & 0x40) != 0) {
            if (isOld) {
                return true; // Compressed
            }
            position += version == 3 ? 4 + Integer.toUnsignedLong(header.getInt(10)) : getTagNumber(header, 10);
            if (position > end) {
                return true;
            }
        }
        for (int i = 0; i < MAX_BLOCKS && position + headerLength <= end; i++) {
            ByteBuffer frame = read(file, position, headerLength);
            if (frame.get(0) == 0) {
                return false; // The rest is empty
            }
            String type = new String(frame.array(), 0, isOld ? 3 : 4, StandardCharsets.ISO_8859_1);
            long length = isOld ? frame.getInt(2) & 0xFFFFFF : version == 3 ? Integer.toUnsignedLong(frame.getInt(4)) : getTagNumber(frame, 4);
            if (type.equals("APIC") || type.equals("PIC") || !type.matches("[A-Z0-9]+ ?") || length > end - position) {
                return true;
            }
            position += headerLength + length;
        }
        return position + headerLength <= end;
    }

    /** Bytes per second, going by the first frame. */
    private static double getMp3Rate(ByteBuffer frame) {
        int number = frame.getInt(0);
        int version = number >>> 19 & 3;
        int rateIndex = number >>> 12 & 15;
        int sampleRateIndex = number >>> 10 & 3;
        if (number >>> 21 != 0x7FF || version == 1 || (number >>> 17 & 3) != 1 || rateIndex == 0 || rateIndex == 15 || sampleRateIndex == 3) {
            return MAX_MP3_RATE;
        }
        boolean isFirstVersion = version == 3;

        // With a variable rate, the first frame tells how many frames and bytes there are
        boolean isMono = (number >>> 6 & 3) == 3;
        int position = 4 + (isFirstVersion ? (isMono ? 17 : 32) : (isMono ? 9 : 17));
        String type = new String(frame.array(), position, 4, StandardCharsets.ISO_8859_1);
        if (type.equals("Xing")) {
            long frames = Integer.toUnsignedLong(frame.getInt(position + 8));
            long bytes = Integer.toUnsignedLong(frame.getInt(position + 12));
            if ((frame.getInt(position + 4) & 3) != 3 || frames == 0) {
                return MAX_MP3_RATE;
            }
            double sampleRate = MPEG_1_SAMPLE_RATES[sampleRateIndex] / (isFirstVersion ? 1.0 : version == 2 ? 2.0 : 4.0);
            double seconds = frames * (isFirstVersion ? 1152 : 576) / sampleRate;
            return Math.min(bytes / seconds, MAX_MP3_RATE);
        }
        // Without such a frame, others may have a higher rate
        return Math.max((isFirstVersion ? MPEG_1_RATES : MPEG_2_RATES)[rateIndex] * 1000 / 8, MIN_MP3_RATE);
    }

    private static Needed neededOfFlac(SeekableByteChannel file, long start, long available, long size, boolean hasPicture) throws IOException {
        long position = start + 4;
        double bytesPerSecond = 0;
        for (int i = 0; i < MAX_BLOCKS && position + 4 <= size; i++) {
            // Pictures are here, but a player needs no more because of them
            if (position + 4 > available) {
                return upTo(position + MIN_LENGTH, size);
            }
            int block = read(file, position, 4).getInt();
            if ((block >>> 24 & 0x7F) == 0 && position + 4 + 18 <= available) {
                long numbers = read(file, position + 4 + 10, 8).getLong();
                long sampleRate = numbers >>> 44;
                long samples = numbers & 0xFFFFFFFFFL;
                bytesPerSecond = samples == 0 ? 0 : (double) size * sampleRate / samples;
            }
            position += 4 + (block & 0xFFFFFF);
            if (block < 0) { // The last one
                return upTo(position + (bytesPerSecond == 0 ? MediaFormat.FIRST_SECONDS_LENGTH : lengthOf(bytesPerSecond, hasPicture)), size);
            }
        }
        return Needed.all(size);
    }

    private static Needed neededOfOgg(SeekableByteChannel file, long start, long available, long size) throws IOException {
        // The first pages have no sound, but maybe a picture. Their position in the sound is 0, or -1 if nothing ends there
        for (int i = 0; i < MAX_BLOCKS && start + OGG_PAGE_HEADER_LENGTH <= available; i++) {
            ByteBuffer page = read(file, start, OGG_PAGE_HEADER_LENGTH);
            if (page.getInt(0) != 0x4F676753 || page.getLong(6) != 0 && page.getLong(6) != -1) { // "OggS"
                break;
            }
            int partCount = page.get(26) & 0xFF;
            long position = start + OGG_PAGE_HEADER_LENGTH + partCount;
            if (position > available) {
                break;
            }
            for (byte partLength : read(file, position - partCount, partCount).array()) {
                position += partLength & 0xFF;
            }
            start = position;
        }
        return withEnd(start + 10L * MAX_MP3_RATE, size - MAX_OGG_PAGE_LENGTH, size);
    }

    private static Needed neededOfWav(SeekableByteChannel file, long fileStart, ByteBuffer header, long available, long size) throws IOException {
        if (!new String(header.array(), 8, 4, StandardCharsets.ISO_8859_1).equals("WAVE")) {
            return null;
        }
        long bytesPerSecond = 0;
        long position = fileStart + 12;
        for (int i = 0; i < MAX_BLOCKS && position + 24 <= size; i++) {
            if (position + 24 > available) {
                return upTo(position + MIN_LENGTH, size);
            }
            ByteBuffer chunk = read(file, position, 24);
            String type = new String(chunk.array(), 0, 4, StandardCharsets.ISO_8859_1);
            long length = Integer.toUnsignedLong(Integer.reverseBytes(chunk.getInt(4)));
            if (type.equals("fmt ")) {
                bytesPerSecond = Integer.toUnsignedLong(Integer.reverseBytes(chunk.getInt(16)));
            }
            if (type.equals("data")) {
                long start = position + 8 + (bytesPerSecond == 0 ? MediaFormat.FIRST_SECONDS_LENGTH : lengthOf(bytesPerSecond, false));
                long end = position + 8 + length;
                // Players look at what comes after it, if anything does
                return end + 8 <= size ? withEnd(start, end, size) : upTo(start, size);
            }
            position += 8 + length + (length & 1);
        }
        return Needed.all(size);
    }

}
