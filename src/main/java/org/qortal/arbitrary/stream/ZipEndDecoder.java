package org.qortal.arbitrary.stream;

import org.qortal.arbitrary.ArbitraryDataFile;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.IvParameterSpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Unpacks the end of a published zip without what comes before it: many videos have their index there, and no player
 * starts without it. Not thread safe.
 * <p>
 * Deflated data can usually only be read from its start. But pictures and sound don't get smaller, so that they are in
 * "stored" blocks, and such a block starts at a full byte, with its length and the complement of its length. From the
 * first one that we find, all blocks follow each other up to the end. What they repeat from the 32 KiB before it isn't
 * known, so everything is unpacked twice, with different bytes in place of these: what is the same both times is right.
 * <p>
 * Checked is that the blocks end where the file does. A publisher could still make another end than the one that
 * ZipMediaDecoder gets later, but could as well have published that one.
 */
public class ZipEndDecoder {

    /** How far back a block can refer to. */
    private static final int WINDOW = 32 * 1024;
    private static final int BUFFER_LENGTH = 64 * 1024;
    /** How much smaller an index gets in a zip: usually half, rarely less than a quarter. */
    private static final double USUAL_RATIO = 0.6, MIN_RATIO = 0.25;
    /** For all searches together. They usually take some milliseconds. */
    private static final long MAX_TIME_NS = 2_000_000_000L;

    private final ZipDirectory directory;
    private final SecretKey key;
    private final long start;
    private final byte[] buffer = new byte[BUFFER_LENGTH];
    private final byte[] otherBuffer = new byte[BUFFER_LENGTH];
    /** With how many of the last chunks it was tried in vain. */
    private volatile int triedCount;
    private volatile boolean isGivenUp = false;
    private long remainingTime = MAX_TIME_NS;

    /** @param start from where on the file is needed */
    public ZipEndDecoder(ZipDirectory directory, SecretKey key, long start) {
        this.directory = directory;
        this.key = key;
        this.start = start;
        this.triedCount = (int) ((directory.size - start) * MIN_RATIO / ArbitraryDataFile.CHUNK_SIZE);
    }

    /** How many of the last chunks are usually enough for so many bytes. */
    public static int getUsualChunkCount(long length) {
        return (int) (length * USUAL_RATIO / ArbitraryDataFile.CHUNK_SIZE) + 2;
    }

    /** How many are enough even if nothing gets smaller. */
    private int getMaxChunkCount() {
        // The last one may be short, and the first one has the block we start with
        return (int) ((this.directory.size - this.start) / ArbitraryDataFile.CHUNK_SIZE) + 3;
    }

    /** How many of the last chunks should be requested. 0 if the end can't be unpacked alone. */
    public int getWantedChunkCount() {
        if (this.isGivenUp) {
            return 0;
        }
        int usualCount = getUsualChunkCount(this.directory.size - this.start);
        return this.triedCount < usualCount ? usualCount : this.getMaxChunkCount();
    }

    /**
     * Writes the end of the file, if enough of the last chunks are there. To be called again when there are more.
     *
     * @param now see ChunkFiles.read()
     * @return how many of the last chunks were needed, or 0 if nothing (or nothing useful) was written
     */
    public int decode(ChunkFiles chunks, Path file, long now) throws IOException, GeneralSecurityException, NotStreamableException {
        if (this.isGivenUp) {
            return 0;
        }
        int maxCount = Math.min(this.getMaxChunkCount(), chunks.getCount());
        int count = 0;
        while (count < maxCount && chunks.isThere(chunks.getCount() - 1 - count)) {
            count++;
        }
        if (count <= this.triedCount && count < maxCount) {
            return 0;
        }

        byte[] zip = this.decrypt(chunks, count, now);
        if (zip == null) {
            return 0;
        }
        this.triedCount = count;
        long zipStart = (long) (chunks.getCount() - count) * ArbitraryDataFile.CHUNK_SIZE;
        int packedEnd = (int) (this.directory.getPackedEnd() - zipStart);
        try (SeekableByteChannel out = Files.newByteChannel(file, StandardOpenOption.WRITE)) {
            if (this.unpack(zip, packedEnd, out)) {
                return count;
            }
        }
        // More chunks wouldn't help
        this.isGivenUp |= count == maxCount;
        return 0;
    }

    /** @return the last chunks without their first 16 bytes, or null if one of them isn't complete yet */
    private byte[] decrypt(ChunkFiles chunks, int count, long now) throws IOException, GeneralSecurityException, NotStreamableException {
        byte[] zip = new byte[count * ArbitraryDataFile.CHUNK_SIZE];
        int length = 0;
        Cipher cipher = null;
        for (int i = chunks.getCount() - count; i < chunks.getCount(); i++) {
            byte[] chunk = chunks.read(i, now);
            if (chunk == null) {
                return null;
            }
            int start = 0;
            if (cipher == null) {
                // In CBC mode a block is decrypted with the one before it, so we don't get the first one
                cipher = Cipher.getInstance("AES/CBC/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, this.key, new IvParameterSpec(chunk, 0, 16));
                start = 16;
            }
            length += cipher.update(chunk, start, chunk.length - start, zip, length);
        }
        return zip;
    }

    private boolean unpack(byte[] zip, int packedEnd, SeekableByteChannel out) throws IOException {
        // More than this is wrong, or useless
        long maxLength = this.directory.size - this.start + zip.length;
        long started = System.nanoTime();
        long deadline = started + this.remainingTime;
        Inflater inflater = new Inflater(true);
        Inflater otherInflater = new Inflater(true);
        try {
            // Not the first byte, as start() needs one before it
            for (int i = 1; i + 4 <= packedEnd; i++) {
                // Shorter blocks than 256 bytes are rare, but such bytes aren't
                if ((zip[i] ^ zip[i + 2]) != -1 || (zip[i + 1] ^ zip[i + 3]) != -1 || zip[i + 1] == 0) {
                    continue;
                }
                long length = this.getLength(inflater, zip, i, packedEnd, maxLength, deadline);
                if (length > 0) {
                    long position = this.directory.size - length;
                    return position >= 0 && position <= this.start && this.write(inflater, otherInflater, zip, i, packedEnd, position, out);
                }
                if (System.nanoTime() - deadline > 0) {
                    this.isGivenUp = true;
                    return false;
                }
            }
            return false;
        } finally {
            this.remainingTime -= System.nanoTime() - started;
            inflater.end();
            otherInflater.end();
        }
    }

    /** Prepares it to read a stored block whose length is at this index. */
    private static void start(Inflater inflater, int unknownBytes, byte[] zip, int index, int length) {
        byte[] window = new byte[WINDOW];
        Arrays.fill(window, (byte) unknownBytes);
        inflater.reset();
        inflater.setDictionary(window);
        zip[index - 1] = 0; // "Stored", and not the last block
        inflater.setInput(zip, index - 1, length + 1);
    }

    /** @return how many bytes there are from this block on, or 0 if it isn't one, or not up to the end */
    private long getLength(Inflater inflater, byte[] zip, int index, int packedEnd, long maxLength, long deadline) {
        byte before = zip[index - 1];
        long length = 0;
        try {
            // In parts, as blocks without content would be read to the end in one go
            int position = Math.min(index + BUFFER_LENGTH, packedEnd);
            start(inflater, 0, zip, index, position - index);
            while (length <= maxLength && System.nanoTime() - deadline <= 0) {
                int count = inflater.inflate(this.buffer);
                length += count;
                if (count == 0) {
                    if (!inflater.needsInput() || position == packedEnd) {
                        break;
                    }
                    int next = Math.min(position + BUFFER_LENGTH, packedEnd);
                    inflater.setInput(zip, position, next - position);
                    position = next;
                }
            }
            if (inflater.finished() && inflater.getRemaining() == 0 && position == packedEnd) {
                return length;
            }
        } catch (DataFormatException e) {
            // Just bytes that looked like a block
        }
        zip[index - 1] = before;
        return 0;
    }

    private boolean write(Inflater inflater, Inflater otherInflater, byte[] zip, int index, int packedEnd, long position,
                          SeekableByteChannel out) throws IOException {
        start(inflater, 0, zip, index, packedEnd - index);
        start(otherInflater, 0xFF, zip, index, packedEnd - index);
        out.position(this.start);
        try {
            int count;
            while ((count = inflater.inflate(this.buffer)) > 0) {
                int otherCount = otherInflater.inflate(this.otherBuffer);
                int skipped = (int) Math.max(0, Math.min(this.start - position, count));
                if (otherCount != count || !Arrays.equals(this.buffer, skipped, count, this.otherBuffer, skipped, count)) {
                    return false;
                }
                ByteBuffer bytes = ByteBuffer.wrap(this.buffer, skipped, count - skipped);
                while (bytes.hasRemaining()) {
                    out.write(bytes);
                }
                position += count;
            }
        } catch (DataFormatException e) {
            return false;
        }
        return position == this.directory.size;
    }

}
