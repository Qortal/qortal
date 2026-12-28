package org.qortal.arbitrary.stream;

import org.apache.commons.io.IOUtils;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Stream;

/** What the first bytes of a video or audio file tell about it. */
public class MediaFormat {

    /** The types of the boxes that MP4 and MOV files start with. */
    private static final List<String> MP4_TYPES = List.of("ftyp", "moov", "mdat", "wide", "free");

    /** So much of the video after its index should be there when a player starts, if its length is known. */
    private static final int FIRST_SECONDS = 10;
    /** Some seconds of most videos. */
    static final long FIRST_SECONDS_LENGTH = 1024 * 1024L;
    private static final long MIN_FIRST_SECONDS_LENGTH = 128 * 1024L;
    private static final long MAX_FIRST_SECONDS_LENGTH = 8 * 1024 * 1024L;
    /**
     * If there is a picture in the file (the cover of a song), browsers read so much of it before they play: they look for
     * what else they can find out about the picture. In fact 60 s, or 5 MB, and a bit more.
     */
    private static final int PICTURE_SECONDS = 64;
    private static final long PICTURE_LENGTH = 5_200_000L;
    /** How many of them a long video has, as long as its index is missing: some for a series, more for a film. */
    private static final int USUAL_FIRST_SECONDS_COUNT = 300;
    /** The index ("moov") of a video of some hours has a few MiB. */
    static final long MAX_BOX_LENGTH = 32 * 1024 * 1024L;
    /** Two or three are usual before the index. */
    private static final int MAX_BOXES = 10;
    /** Where a picture is in the index: each of these is in the one before it. */
    private static final List<String> PICTURE_PATH = List.of("udta", "meta", "ilst", "covr");
    private static final int MAX_INDEX_BOXES = 200;
    /** Browsers don't ask for the index from its first byte on, but from the start of the block of this size that it is in. */
    private static final int BLOCK_LENGTH = 32 * 1024;
    /** The index up to the duration, which is in its first box ("mvhd"). */
    private static final int INDEX_START_LENGTH = 56;

    /** Whether this is video or audio, and not e.g. data that an app encrypted. */
    public static boolean isMedia(byte[] firstBytes) {
        if (firstBytes.length < 8) {
            return false;
        }
        String text = new String(firstBytes, 0, 8, StandardCharsets.ISO_8859_1);
        int number = ByteBuffer.wrap(firstBytes).getInt();
        String type = text.substring(4);
        // The number before the type is its length, which tells it from a text like "The free ..."
        return MP4_TYPES.contains(type) && (type.equals("mdat") || number == 1 || number >= 8 && number <= MAX_BOX_LENGTH)
                || number == 0x1A45DFA3 // WebM, Matroska
                || number >>> 21 == 0x7FF // MP3, AAC
                || text.startsWith("ID3") && firstBytes[3] >= 2 && firstBytes[3] <= 4 // Its version
                || Stream.of("OggS\0", "fLaC", "RIFF", "FLV\1").anyMatch(text::startsWith);
    }

    /** Whether this is video or audio that is compressed already, so that zipping it hardly makes it smaller. */
    public static boolean isCompressedMedia(byte[] firstBytes) {
        if (!isMedia(firstBytes)) {
            return false;
        }
        int number = ByteBuffer.wrap(firstBytes).getInt();
        return number != 0x52494646 // "RIFF": WAV isn't compressed, and AVI not always
                && number >>> 17 != 0x7FFF; // Text in UTF-16 starts like MPEG audio of layer 1, which nobody uses
    }

    /** What a player needs before it can play. */
    public static class Needed {
        /** So many bytes from the start. The size of the file if all of it is needed. */
        public final long start;
        /** And all bytes from this position to the end. The size of the file if it needs none there. */
        public final long end;

        Needed(long start, long end) {
            this.start = start;
            this.end = end;
        }

        /** All of a file of this size. */
        public static Needed all(long size) {
            return new Needed(size, size);
        }
    }

    /**
     * What a player needs of the file before it can play. If the available bytes don't tell that yet, this is what is
     * needed to tell more.
     *
     * @param file its position is changed
     * @param available how many bytes from the start can be read
     * @param availableEnd from which position on the rest can be read as well
     * @return all of the file if its index is in fragments all over it, or can't be found
     */
    public static Needed neededToStart(SeekableByteChannel file, long available, long availableEnd, long size) throws IOException {
        Needed all = Needed.all(size);
        Needed needed = null;
        boolean isIndexFound = false;
        long mediaStart = -1; // If the index isn't before it
        long position = 0;
        for (int i = 0; i < MAX_BOXES && position + 16 <= size; i++) {
            if (!isAvailable(position, 16, available, availableEnd)) {
                return atLeast(position + 16, needed, size);
            }
            ByteBuffer header = ByteBuffer.allocate(16);
            IOUtils.readFully(file.position(position), header);
            String type = new String(header.array(), 4, 4, StandardCharsets.ISO_8859_1);
            if (i == 0 && !MP4_TYPES.contains(type)) {
                Needed audio = AudioFormat.neededToStart(file, available, size);
                return audio != null ? audio : new Needed(Math.min(FIRST_SECONDS_LENGTH, size), size);
            }

            long length = Integer.toUnsignedLong(header.getInt(0));
            if (length == 1) {
                length = header.getLong(8);
            }
            if (type.equals("moof") || type.equals("sidx")) {
                // Browsers read the start of every fragment before they play the first one
                return all;
            }
            boolean isMedia = type.equals("mdat");
            if (length < 8 || length > size - position || (isMedia ? isIndexFound : length > MAX_BOX_LENGTH)) {
                break;
            }

            if (isMedia && mediaStart < 0) {
                long mediaEnd = position + length;
                if (size - mediaEnd > MAX_BOX_LENGTH) {
                    break;
                }
                mediaStart = position;
                // A guess that is far too low would let a player announce the start too early
                long firstSecondsLength = Math.max(FIRST_SECONDS_LENGTH,
                        Math.min(size / USUAL_FIRST_SECONDS_COUNT, MAX_FIRST_SECONDS_LENGTH));
                // If nothing comes after it, nothing is needed there
                long end = mediaEnd == size ? size : toBlock(mediaEnd);
                needed = new Needed(Math.min(mediaStart + firstSecondsLength, size), end);
            }
            if (type.equals("moov")) {
                isIndexFound = true;
                long firstSecondsLength = FIRST_SECONDS_LENGTH;
                if (length >= INDEX_START_LENGTH) {
                    if (!isAvailable(position, INDEX_START_LENGTH, available, availableEnd)) {
                        return atLeast(position + INDEX_START_LENGTH, needed, size);
                    }
                    ByteBuffer index = ByteBuffer.allocate(INDEX_START_LENGTH);
                    IOUtils.readFully(file.position(position), index);
                    // The picture is in the index. Until that is there, we count on none
                    boolean hasPicture = isAvailable(position, length, available, availableEnd)
                            && hasPicture(file, position + (header.getInt(0) == 1 ? 16 : 8), position + length);
                    firstSecondsLength = getFirstSecondsLength(index.flip(), size, hasPicture);
                }
                needed = mediaStart < 0
                        ? new Needed(Math.min(position + length + firstSecondsLength, size), size)
                        : new Needed(Math.min(mediaStart + firstSecondsLength, size), needed.end);
            }
            position += length;
        }
        return isIndexFound ? needed : all;
    }

    /** What is needed to read up to this position, and what we know already. */
    private static Needed atLeast(long position, Needed needed, long size) {
        // Either it is at the end, or after the index
        return needed != null && (needed.end < size || needed.start >= position) ? needed : new Needed(position, size);
    }

    private static boolean isAvailable(long position, long length, long available, long availableEnd) {
        return position + length <= available || position >= availableEnd;
    }

    /** Where the block starts that this position is in. */
    static long toBlock(long position) {
        return position - position % BLOCK_LENGTH;
    }

    /** How much of the video or audio itself a player needs to start. */
    static long lengthOf(double bytesPerSecond, boolean hasPicture, long maxLength) {
        double length = Math.min(bytesPerSecond * FIRST_SECONDS, maxLength);
        return (long) (hasPicture ? Math.max(length, Math.min(bytesPerSecond * PICTURE_SECONDS, PICTURE_LENGTH)) : length);
    }

    /** Whether there is a picture between these positions, which are those of the index without its header. */
    private static boolean hasPicture(SeekableByteChannel file, long position, long end) throws IOException {
        int depth = 0;
        for (int i = 0; i < MAX_INDEX_BOXES && position + 16 <= end; i++) {
            ByteBuffer header = ByteBuffer.allocate(16);
            IOUtils.readFully(file.position(position), header);
            String type = new String(header.array(), 4, 4, StandardCharsets.ISO_8859_1);
            long length = Integer.toUnsignedLong(header.getInt(0));
            if (length < 8 || length > end - position) {
                return false;
            }
            if (!type.equals(PICTURE_PATH.get(depth))) {
                position += length;
                continue;
            }
            depth++;
            if (depth == PICTURE_PATH.size()) {
                return true;
            }
            end = position + length;
            // "meta" usually starts with a version, which is 0
            position += type.equals("meta") && header.getInt(8) == 0 ? 12 : 8;
        }
        return false;
    }

    private static long getFirstSecondsLength(ByteBuffer index, long size, boolean hasPicture) {
        index.position(index.getInt(0) == 1 ? 20 : 12);
        if (index.getInt() != 0x6D766864) { // "mvhd"
            return FIRST_SECONDS_LENGTH;
        }

        boolean isLong = index.getInt() >>> 24 == 1;
        index.position(index.position() + (isLong ? 16 : 8)); // When it was made and changed
        long unitsPerSecond = Integer.toUnsignedLong(index.getInt());
        long duration = isLong ? index.getLong() : Integer.toUnsignedLong(index.getInt());
        if (unitsPerSecond == 0 || duration <= 0) {
            return FIRST_SECONDS_LENGTH;
        }
        double bytesPerSecond = (double) size * unitsPerSecond / duration;
        return Math.max(MIN_FIRST_SECONDS_LENGTH, lengthOf(bytesPerSecond, hasPicture, MAX_FIRST_SECONDS_LENGTH));
    }

}
