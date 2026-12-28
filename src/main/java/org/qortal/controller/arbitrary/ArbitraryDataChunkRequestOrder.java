package org.qortal.controller.arbitrary;

import java.util.ArrayList;
import java.util.Collections;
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
 * Players that have jumped ahead need the chunks from there on first (withReaders).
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
    private static final int SOON_COUNT = 8;
    private static final int LAST_SOON_RANK = LAST_FIRST_RANK + SOON_COUNT;
    private static final long SOON_PATIENCE_MS = 3_000L;
    /** The next 32 chunks. */
    private static final int LATER_COUNT = 32;
    private static final int LAST_LATER_RANK = LAST_SOON_RANK + LATER_COUNT;
    private static final long LATER_PATIENCE_MS = 6_000L;
    /** So many of the first chunks come before those at the end: some seconds of most videos. */
    private static final int FIRST_CHUNKS = 6;
    /** So many chunks from where a player reads come before all that nobody reads yet. */
    private static final int WINDOW = SOON_COUNT + LATER_COUNT;
    /**
     * For so many of the latest requests at first. We can't see that a player has jumped again and doesn't wait for the
     * earlier ones any more. So of these only the next chunk comes at once, and the rest after that. If they do wait,
     * they get it soon: those who play what is there already are always the latest, but need little.
     */
    private static final int MAX_WINDOWS = 2;

    private final String metadataHash58;
    /** In file order. An entry can be null. */
    private final List<String> chunkHashes58;
    /** How many chunks at the end come before their turn, not counting the last one. */
    private final int endCount;
    /** Without the readers. */
    private final Map<String, Integer> rankByHash58;
    /** Which chunk each of them needs next. */
    private final List<Integer> readers;
    /** The chunks that they need, in the order in which these come before the others. */
    private final Map<String, Integer> readRankByHash58 = new HashMap<>();
    /** How many of these are needed soon. */
    private int readSoonCount = 0;

    private ArbitraryDataChunkRequestOrder(String metadataHash58, List<String> chunkHashes58, int endCount, List<Integer> readers) {
        this.metadataHash58 = metadataHash58;
        this.chunkHashes58 = chunkHashes58;
        this.endCount = endCount;
        this.readers = readers;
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
        this.rankWhatIsRead();
    }

    /** All readers in turns, so that each goes on. The latest one first, and each earlier one a step later. */
    private void rankWhatIsRead() {
        for (int step = 0; step < WINDOW + this.readers.size(); step++) {
            for (int i = 0; i <= step && i < this.readers.size(); i++) {
                int distance = step - i;
                if (distance == 0 || (i < MAX_WINDOWS && distance < WINDOW)) {
                    this.addReadChunk(this.readers.get(i) + distance);
                }
            }
            if (step < SOON_COUNT) {
                this.readSoonCount = this.readRankByHash58.size();
            }
        }
        // The rest of what the earlier ones may wait for, before what nobody reads
        for (int distance = 1; distance < WINDOW; distance++) {
            for (int i = MAX_WINDOWS; i < this.readers.size(); i++) {
                this.addReadChunk(this.readers.get(i) + distance);
            }
        }
    }

    private void addReadChunk(int index) {
        if (index < this.chunkHashes58.size() && this.chunkHashes58.get(index) != null) {
            this.readRankByHash58.putIfAbsent(this.chunkHashes58.get(index), this.readRankByHash58.size());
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
        return new ArbitraryDataChunkRequestOrder(metadataHash58, chunkHashes58, 0, Collections.emptyList());
    }

    /** The same, but with so many of the last chunks right after the first ones. */
    public ArbitraryDataChunkRequestOrder withEnd(int count) {
        int endCount = Math.max(0, Math.min(count, this.chunkHashes58.size() - FIRST_CHUNKS) - 1);
        return endCount == this.endCount ? this
                : new ArbitraryDataChunkRequestOrder(this.metadataHash58, this.chunkHashes58, endCount, this.readers);
    }

    /**
     * The same, but with the chunks that these readers need next right after the metadata and the last chunk.
     *
     * @param readers the chunk that each of them needs next, that of the latest request first; none for the usual order
     */
    public ArbitraryDataChunkRequestOrder withReaders(List<Integer> readers) {
        return readers.equals(this.readers) ? this
                : new ArbitraryDataChunkRequestOrder(this.metadataHash58, this.chunkHashes58, this.endCount, readers);
    }

    /** Whether this is the metadata file or one of the chunks it lists. */
    public boolean contains(String hash58) {
        return this.rankByHash58.containsKey(hash58);
    }

    /** Lower is requested first; {@code Integer.MAX_VALUE} for hashes not in the order. */
    public int rank(String hash58) {
        int rank = this.usualRank(hash58);
        if (rank < 2 || rank == UNKNOWN) {
            return rank;
        }
        Integer readRank = this.readRankByHash58.get(hash58);
        return readRank != null ? 2 + readRank : rank + this.readRankByHash58.size();
    }

    private int usualRank(String hash58) {
        return this.rankByHash58.getOrDefault(hash58, UNKNOWN);
    }

    /** Whether a player needs this to start, or soon after, or soon after where it reads now. */
    public boolean isSoon(String hash58) {
        return this.usualRank(hash58) <= LAST_SOON_RANK + this.endCount
                || this.readRankByHash58.getOrDefault(hash58, UNKNOWN) < this.readSoonCount;
    }

    /** The metadata and the chunks that a player needs soon. */
    public List<String> getSoon() {
        return this.rankByHash58.entrySet().stream()
                .filter(entry -> this.isSoon(entry.getKey()))
                .map(Map.Entry::getKey)
                .collect(Collectors.toList());
    }

    /** How long to wait for one peer before another one is asked too; null if that isn't worth it. */
    public Long patience(String hash58) {
        int rank = this.usualRank(hash58);
        if (rank <= LAST_FIRST_RANK) {
            return 0L;
        }
        if (this.isSoon(hash58)) {
            return SOON_PATIENCE_MS;
        }
        return rank <= LAST_LATER_RANK + this.endCount || this.readRankByHash58.containsKey(hash58) ? LATER_PATIENCE_MS : null;
    }

    /** Sorts the items into request order, in place. Stable: items of equal rank keep their order. */
    public <T> void sort(List<T> items, Function<T, String> hash58Of) {
        items.sort(Comparator.comparingInt(item -> rank(hash58Of.apply(item))));
    }
}
