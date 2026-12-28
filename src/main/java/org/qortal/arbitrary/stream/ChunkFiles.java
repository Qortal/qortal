package org.qortal.arbitrary.stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.qortal.arbitrary.ArbitraryDataFile;
import org.qortal.arbitrary.ArbitraryDataFileChunk;
import org.qortal.crypto.Crypto;
import org.qortal.repository.DataException;
import org.qortal.transform.Transformer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** The chunk files of one transaction, in file order. */
public class ChunkFiles {

    private static final Logger LOGGER = LogManager.getLogger(ChunkFiles.class);

    /** Chunks are written in place. One that isn't complete and didn't change for this long won't be completed. */
    private static final long DAMAGED_AFTER_MS = 5_000L;

    private final List<ArbitraryDataFileChunk> chunks = new ArrayList<>();
    private final long size;

    /**
     * @param hashes the chunk hashes in file order, from the metadata file; null if it lists none
     * @param size the size of all chunks together, from the transaction
     */
    public ChunkFiles(byte[] signature, List<byte[]> hashes, long size) throws DataException, NotStreamableException {
        int count = hashes != null ? hashes.size() : 0;
        long expectedCount = (size + ArbitraryDataFile.CHUNK_SIZE - 1) / ArbitraryDataFile.CHUNK_SIZE;
        if (count < 2 || count != expectedCount || size % 16 != 0) {
            throw new NotStreamableException(String.format("%d chunks don't fit a size of %d bytes", count, size));
        }
        for (byte[] hash : hashes) {
            if (hash == null || hash.length != Transformer.SHA256_LENGTH) {
                throw new NotStreamableException("Invalid chunk hash");
            }
            this.chunks.add(ArbitraryDataFileChunk.fromHash(hash, signature));
        }
        this.size = size;
    }

    public int getCount() {
        return this.chunks.size();
    }

    public long getSize() {
        return this.size;
    }

    /** Whether the file of this chunk is there. It may still be incomplete. */
    public boolean isThere(int index) {
        return this.chunks.get(index).exists();
    }

    /** The same for this chunk and all later ones. */
    public boolean areThereFrom(int index) {
        // Backwards, as the end usually arrives last
        for (int i = this.chunks.size() - 1; i >= index; i--) {
            if (!this.isThere(i)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Reads a chunk and checks its hash. Deletes the file if it is damaged, so that it is requested again.
     *
     * @param now the system time, which file times are compared with
     * @return null if the file isn't there, or is there but not complete
     * @throws NotStreamableException if the publisher used another chunk size
     */
    public byte[] read(int index, long now) throws IOException, NotStreamableException {
        ArbitraryDataFileChunk chunk = this.chunks.get(index);
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(chunk.getFilePath());
            if (!Arrays.equals(Crypto.digest(bytes), chunk.getHash())) {
                if (now - Files.getLastModifiedTime(chunk.getFilePath()).toMillis() > DAMAGED_AFTER_MS) {
                    LOGGER.debug("Deleting damaged chunk: path = {}", chunk.getFilePath());
                    chunk.delete();
                }
                return null;
            }
        } catch (NoSuchFileException e) {
            return null;
        }

        long expectedLength = Math.min(ArbitraryDataFile.CHUNK_SIZE, this.size - (long) index * ArbitraryDataFile.CHUNK_SIZE);
        if (bytes.length != expectedLength) {
            throw new NotStreamableException(String.format("Chunk %d has %d bytes instead of %d", index, bytes.length, expectedLength));
        }
        return bytes;
    }

}
