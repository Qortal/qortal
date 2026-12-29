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
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Decrypts any chunk of a file that is in the published zip as it is, without the chunks before it: every byte of the
 * file has its place in the zip. Only one thread at a time may decode, but others may ask what is there meanwhile.
 * <p>
 * In CBC mode a block is decrypted with the one before it. So the first 16 bytes of a chunk need the chunk before it too.
 */
public class ZipChunkDecoder {

    private static final int CHUNK_SIZE = ArbitraryDataFile.CHUNK_SIZE;
    private static final int BLOCK_LENGTH = 16;

    private final ChunkFiles chunks;
    private final SecretKey key;
    private final long fileStart;
    private final long size;
    private final Path file;
    /** By chunk: from which position on the bytes that it has of the file were written. */
    private final Map<Integer, Long> writtenFrom = new ConcurrentHashMap<>();

    /**
     * @param fileStart where the file starts in the zip
     * @param size of the file
     * @param file where to write it, each byte to its place
     */
    public ZipChunkDecoder(ChunkFiles chunks, SecretKey key, long fileStart, long size, Path file) {
        this.chunks = chunks;
        this.key = key;
        this.fileStart = fileStart;
        this.size = size;
        this.file = file;
    }

    /** Which chunk has the byte at this position. */
    private int getChunk(long position) {
        // The first block of the encrypted zip is no part of the zip
        return (int) ((this.fileStart + position + BLOCK_LENGTH) / CHUNK_SIZE);
    }

    /** The position of the first byte that this chunk has. Negative for the first chunk, which starts with the zip's headers. */
    private long getStart(int chunk) {
        return (long) chunk * CHUNK_SIZE - BLOCK_LENGTH - this.fileStart;
    }

    private boolean isInFirstBlock(long position) {
        return position < this.getStart(this.getChunk(position)) + BLOCK_LENGTH;
    }

    /** Whether the chunk with the byte at this position comes after the one with the other byte. */
    public boolean isInLaterChunk(long position, long other) {
        return this.getChunk(position) > this.getChunk(other);
    }

    /** The chunk with the byte at this position, or the one before it if that is needed too and isn't there. */
    public int getNeededChunk(long position) {
        int chunk = this.getChunk(position);
        return this.isInFirstBlock(position) && !this.chunks.isThere(chunk - 1) ? chunk - 1 : chunk;
    }

    /** How many of the last chunks are needed for the file from this position on. */
    public int getEndChunkCount(long position) {
        return this.chunks.getCount() - this.getChunk(position) + (this.isInFirstBlock(position) ? 1 : 0);
    }

    /** How many bytes were written from this position on, at least. 0 if the one at this position wasn't. */
    public long getAvailable(long position) {
        int chunk = this.getChunk(position);
        Long start = this.writtenFrom.get(chunk);
        return start != null && position >= start ? Math.min(this.getStart(chunk + 1), this.size) - position : 0;
    }

    /**
     * Writes what the chunk with this position has of the file.
     *
     * @param now see ChunkFiles.read()
     * @return false if a chunk that is needed isn't there, or isn't complete
     */
    public boolean decode(long position, long now) throws IOException, GeneralSecurityException, NotStreamableException {
        int chunk = this.getChunk(position);
        if (!this.chunks.isThere(chunk)) {
            return false; // Requests that wait for it come here often, so don't read the one before it each time
        }
        byte[] previous = null;
        if (this.isInFirstBlock(position)) {
            previous = this.chunks.read(chunk - 1, now);
            if (previous == null) {
                return false;
            }
        }
        byte[] encrypted = this.chunks.read(chunk, now);
        if (encrypted == null) {
            return false;
        }

        // Without the chunk before it we don't get the first block, and don't need it now
        int skipped = previous != null ? 0 : BLOCK_LENGTH;
        IvParameterSpec blockBefore = previous != null
                ? new IvParameterSpec(previous, previous.length - BLOCK_LENGTH, BLOCK_LENGTH)
                : new IvParameterSpec(encrypted, 0, BLOCK_LENGTH);
        Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, this.key, blockBefore);
        byte[] zip = cipher.doFinal(encrypted, skipped, encrypted.length - skipped);

        // The zip has more than the file at its start and at its end
        long zipStart = this.getStart(chunk) + skipped;
        long start = Math.max(zipStart, 0);
        long end = Math.min(zipStart + zip.length, this.size);
        ByteBuffer bytes = ByteBuffer.wrap(zip, (int) (start - zipStart), (int) (end - start));
        try (SeekableByteChannel out = Files.newByteChannel(this.file, StandardOpenOption.WRITE)) {
            out.position(start);
            while (bytes.hasRemaining()) {
                out.write(bytes);
            }
        }
        this.writtenFrom.put(chunk, start);
        return true;
    }

    /**
     * Writes all of the file from this position on, as far as the chunks are there.
     *
     * @return whether that is all up to its end
     */
    public boolean decodeEnd(long position, long now) throws IOException, GeneralSecurityException, NotStreamableException {
        for (long next = position; next < this.size; next = this.getStart(this.getChunk(next) + 1)) {
            if (this.getAvailable(next) == 0 && !this.decode(next, now)) {
                return false;
            }
        }
        return true;
    }

}
