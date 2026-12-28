package org.qortal.controller.arbitrary;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.qortal.utils.Base58;

/**
 * The order in which the chunks of one resource are requested: the metadata file first
 * (it lists the chunks), then the last chunk, then the others by their position in the file.
 * So a reader of the file gets its start first. Which resources are requested in this
 * order is decided in ArbitraryDataFileRequestThread (isFileOrderWanted).
 * A video whose index is at the end only starts with that: then more of the last chunks,
 * from the end backwards, come right after the first ones (withEnd).
 *
 * Hashes that aren't in the list (e.g. the complete file of a resource with several
 * chunks) go last, in the order they were given.
 */
public final class ArbitraryDataChunkRequestOrder {

    private static final int UNKNOWN = Integer.MAX_VALUE;

    // A player starts with the first chunks and needs the next ones soon, so we wait less for them
    // before a second peer is asked too. The further into the file, the more time there is. In chunks
    // (512 KiB), as nobody knows yet how long the video is: most play for 1 to 20 s per chunk.
    /** The metadata, the last chunk and the first three: two peers are asked at once. For the others, one more
     * is asked when the first one keeps us waiting. */
    private static final int LAST_FIRST_RANK = 4;
    /** The next eight chunks. */
    private static final int LAST_SOON_RANK = LAST_FIRST_RANK + 8;
    private static final long SOON_PATIENCE_MS = 3_000L;
    /** The next 32 chunks. */
    private static final int LAST_LATER_RANK = LAST_SOON_RANK + 32;
    private static final long LATER_PATIENCE_MS = 6_000L;
    /** So many of the first chunks come before those at the end: some seconds of most videos. */
    private static final int FIRST_CHUNKS = 6;

    private final String metadataHash58;
    /** In file order. An entry can be null. */
    private final List<String> chunkHashes58;
    /** How many chunks at the end come before their turn, not counting the last one. */
    private final int endCount;
    private final Map<String, Integer> rankByHash58;

    private ArbitraryDataChunkRequestOrder(String metadataHash58, List<String> chunkHashes58, int endCount) {
        this.metadataHash58 = metadataHash58;
        this.chunkHashes58 = chunkHashes58;
        this.endCount = endCount;
        this.rankByHash58 = new HashMap<>(chunkHashes58.size() * 2 + 2);

        if (metadataHash58 != null) {
            this.rankByHash58.put(metadataHash58, 0);
        }
        // A chunk that appears twice (same content) keeps its first position
        for (int index = 0; index < chunkHashes58.size(); index++) {
            if (chunkHashes58.get(index) != null) {
                this.rankByHash58.putIfAbsent(chunkHashes58.get(index), this.rankOf(index));
            }
        }
    }

    private int rankOf(int index) {
        int lastIndex = this.chunkHashes58.size() - 1;
        if (index == lastIndex) {
            return 1;
        }
        if (index < FIRST_CHUNKS) {
            return index + 2;
        }
        return index >= lastIndex - this.endCount ? FIRST_CHUNKS + 1 + lastIndex - index : index + 2 + this.endCount;
    }

    /**
     * @param metadataHash58 the resource's metadata file hash, or null
     * @param chunkHashes the chunk hashes in file order, from the metadata file; null or empty if none
     */
    public static ArbitraryDataChunkRequestOrder fromMetadata(String metadataHash58, List<byte[]> chunkHashes) {
        List<String> chunkHashes58 = new ArrayList<>();
        if (chunkHashes != null) {
            for (byte[] chunkHash : chunkHashes) {
                chunkHashes58.add(chunkHash != null ? Base58.encode(chunkHash) : null);
            }
        }
        return new ArbitraryDataChunkRequestOrder(metadataHash58, chunkHashes58, 0);
    }

    /** The same, but with so many of the last chunks right after the first ones. */
    public ArbitraryDataChunkRequestOrder withEnd(int count) {
        int endCount = Math.max(0, Math.min(count, this.chunkHashes58.size() - FIRST_CHUNKS) - 1);
        return endCount == this.endCount ? this : new ArbitraryDataChunkRequestOrder(this.metadataHash58, this.chunkHashes58, endCount);
    }

    /** Whether this is the metadata file or one of the chunks it lists. */
    public boolean contains(String hash58) {
        return this.rankByHash58.containsKey(hash58);
    }

    /** Lower is requested first; {@code Integer.MAX_VALUE} for hashes not in the order. */
    public int rank(String hash58) {
        return this.rankByHash58.getOrDefault(hash58, UNKNOWN);
    }

    /** Whether a player needs this to start, or soon after. */
    public boolean isSoon(String hash58) {
        return this.rank(hash58) <= LAST_SOON_RANK + this.endCount;
    }

    /** The metadata and the chunks that a player needs to start, or soon after. */
    public List<String> getSoon() {
        return this.rankByHash58.entrySet().stream()
                .filter(entry -> this.isSoon(entry.getKey()))
                .map(Map.Entry::getKey)
                .collect(Collectors.toList());
    }

    /** How long to wait for one peer before another one is asked too; null if that isn't worth it. */
    public Long patience(String hash58) {
        int rank = rank(hash58);
        if (rank <= LAST_FIRST_RANK) {
            return 0L;
        }
        if (this.isSoon(hash58)) {
            return SOON_PATIENCE_MS;
        }
        return rank <= LAST_LATER_RANK + this.endCount ? LATER_PATIENCE_MS : null;
    }

    /** Sorts the items into request order, in place. Stable: items of equal rank keep their order. */
    public <T> void sort(List<T> items, Function<T, String> hash58Of) {
        items.sort(Comparator.comparingInt(item -> rank(hash58Of.apply(item))));
    }
}
