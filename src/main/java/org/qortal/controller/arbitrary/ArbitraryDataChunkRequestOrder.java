package org.qortal.controller.arbitrary;

import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.qortal.utils.Base58;

/**
 * The order in which the chunks of one resource are requested: the metadata file first
 * (it lists the chunks), then the last chunk, then the others by their position in the file.
 * So a reader of the file gets its start first.
 *
 * Hashes not in the metadata's chunk list (e.g. the complete file of a single-chunk
 * resource) go last, in the order they were given.
 */
public final class ArbitraryDataChunkRequestOrder {

    private static final int UNKNOWN = Integer.MAX_VALUE;

    private final Map<String, Integer> rankByHash58;

    private ArbitraryDataChunkRequestOrder(Map<String, Integer> rankByHash58) {
        this.rankByHash58 = rankByHash58;
    }

    /**
     * @param metadataHash58 the resource's metadata file hash, or null
     * @param chunkHashes the chunk hashes in file order, from the metadata file; null or empty if none
     */
    public static ArbitraryDataChunkRequestOrder fromMetadata(String metadataHash58, List<byte[]> chunkHashes) {
        List<byte[]> chunks = chunkHashes != null ? chunkHashes : Collections.emptyList();
        Map<String, Integer> rankByHash58 = new HashMap<>(chunks.size() * 2 + 2);

        if (metadataHash58 != null) {
            rankByHash58.put(metadataHash58, 0);
        }

        // A chunk that appears twice (same content) keeps its first position
        int lastIndex = chunks.size() - 1;
        for (int index = 0; index < chunks.size(); index++) {
            byte[] chunkHash = chunks.get(index);
            if (chunkHash == null) {
                continue; // Nothing to request
            }
            int rank = index == lastIndex ? 1 : index + 2;
            rankByHash58.putIfAbsent(Base58.encode(chunkHash), rank);
        }

        return new ArbitraryDataChunkRequestOrder(rankByHash58);
    }

    /** Lower is requested first; {@code Integer.MAX_VALUE} for hashes not in the order. */
    public int rank(String hash58) {
        return this.rankByHash58.getOrDefault(hash58, UNKNOWN);
    }

    /** Sorts the items into request order, in place. Stable: items of equal rank keep their order. */
    public <T> void sort(List<T> items, Function<T, String> hash58Of) {
        items.sort(Comparator.comparingInt(item -> rank(hash58Of.apply(item))));
    }
}
