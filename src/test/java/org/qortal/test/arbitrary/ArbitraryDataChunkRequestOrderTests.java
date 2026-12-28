package org.qortal.test.arbitrary;

import org.junit.Test;
import org.qortal.controller.arbitrary.ArbitraryDataChunkRequestOrder;
import org.qortal.crypto.Crypto;
import org.qortal.utils.Base58;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class ArbitraryDataChunkRequestOrderTests {

    private static final String METADATA58 = hash58("metadata");

    @Test
    public void metadataThenLastChunkThenFileOrder() {
        List<byte[]> chunks = chunks(5);
        ArbitraryDataChunkRequestOrder order = ArbitraryDataChunkRequestOrder.fromMetadata(METADATA58, chunks);

        List<String> items = new ArrayList<>(hashes58(chunks));
        items.add(METADATA58);
        Collections.shuffle(items, new Random(1));
        order.sort(items, Function.identity());

        List<String> expected = Arrays.asList(METADATA58, at(chunks, 4), at(chunks, 0), at(chunks, 1), at(chunks, 2), at(chunks, 3));
        assertEquals(expected, items);
    }

    @Test
    public void ranks() {
        List<byte[]> chunks = chunks(5);
        ArbitraryDataChunkRequestOrder order = ArbitraryDataChunkRequestOrder.fromMetadata(METADATA58, chunks);

        assertEquals(0, order.rank(METADATA58));
        assertEquals(1, order.rank(at(chunks, 4)));
        assertEquals(2, order.rank(at(chunks, 0)));
        assertEquals(5, order.rank(at(chunks, 3)));
        assertEquals(Integer.MAX_VALUE, order.rank(hash58("not a chunk")));
    }

    @Test
    public void theFurtherIntoTheFileTheMorePatience() {
        List<byte[]> chunks = chunks(60);
        ArbitraryDataChunkRequestOrder order = ArbitraryDataChunkRequestOrder.fromMetadata(METADATA58, chunks);

        for (String first : Arrays.asList(METADATA58, at(chunks, 59), at(chunks, 0), at(chunks, 2))) {
            assertEquals(Long.valueOf(0L), order.patience(first));
        }
        assertEquals(Long.valueOf(3_000L), order.patience(at(chunks, 3)));
        assertEquals(Long.valueOf(3_000L), order.patience(at(chunks, 10)));
        assertEquals(Long.valueOf(6_000L), order.patience(at(chunks, 11)));
        assertEquals(Long.valueOf(6_000L), order.patience(at(chunks, 42)));
        assertNull(order.patience(at(chunks, 43)));
        assertNull(order.patience(hash58("not a chunk")));

        List<String> soon = hashes58(chunks.subList(0, 11));
        soon = new ArrayList<>(soon);
        soon.add(METADATA58);
        soon.add(at(chunks, 59));
        assertEquals(new HashSet<>(soon), new HashSet<>(order.getSoon()));
    }

    @Test
    public void lastChunksComeRightAfterTheFirstOnes() {
        List<byte[]> chunks = chunks(60);
        ArbitraryDataChunkRequestOrder order = ArbitraryDataChunkRequestOrder.fromMetadata(METADATA58, chunks);
        assertSame(order, order.withEnd(0));
        assertSame(order, order.withEnd(1));
        ArbitraryDataChunkRequestOrder withEnd = order.withEnd(4);
        assertSame(withEnd, withEnd.withEnd(4));

        List<String> items = new ArrayList<>(hashes58(chunks));
        items.add(METADATA58);
        withEnd.sort(items, Function.identity());
        List<String> expected = new ArrayList<>(Arrays.asList(METADATA58, at(chunks, 59)));
        expected.addAll(hashes58(chunks.subList(0, 6)));
        expected.addAll(Arrays.asList(at(chunks, 58), at(chunks, 57), at(chunks, 56)));
        expected.addAll(hashes58(chunks.subList(6, 56)));
        assertEquals(expected, items);
        for (int i = 0; i < items.size(); i++) {
            assertEquals(i, withEnd.rank(items.get(i)));
        }

        // They are needed as soon as the first ones. The others don't lose for that
        for (int i = 0; i < items.size(); i++) {
            assertEquals(i <= 12 + 3, withEnd.isSoon(items.get(i)));
            assertEquals(i <= 4 ? Long.valueOf(0L) : i <= 12 + 3 ? Long.valueOf(3_000L) : i <= 44 + 3 ? Long.valueOf(6_000L) : null,
                    withEnd.patience(items.get(i)));
        }
        assertEquals(new HashSet<>(items.subList(0, 16)), new HashSet<>(withEnd.getSoon()));

        items = new ArrayList<>(hashes58(chunks));
        withEnd.withEnd(0).sort(items, Function.identity());
        assertEquals(at(chunks, 6), items.get(7));
    }

    @Test
    public void moreLastChunksThanThereAre() {
        for (int count : new int[] {1, 2, 5, 6, 7, 8, 12}) {
            List<byte[]> chunks = chunks(count);
            ArbitraryDataChunkRequestOrder order = ArbitraryDataChunkRequestOrder.fromMetadata(METADATA58, chunks).withEnd(100);
            Set<Integer> ranks = new HashSet<>();
            for (byte[] chunk : chunks) {
                ranks.add(order.rank(Base58.encode(chunk)));
            }
            assertEquals("Each has its own rank", count, ranks.size());
            assertEquals(count, (int) Collections.max(ranks));
        }
    }

    @Test
    public void twoChunks() {
        List<byte[]> chunks = chunks(2);
        ArbitraryDataChunkRequestOrder order = ArbitraryDataChunkRequestOrder.fromMetadata(METADATA58, chunks);

        List<String> items = new ArrayList<>(Arrays.asList(at(chunks, 0), at(chunks, 1), METADATA58));
        order.sort(items, Function.identity());

        assertEquals(Arrays.asList(METADATA58, at(chunks, 1), at(chunks, 0)), items);
    }

    @Test
    public void oneChunk() {
        List<byte[]> chunks = chunks(1);
        ArbitraryDataChunkRequestOrder order = ArbitraryDataChunkRequestOrder.fromMetadata(METADATA58, chunks);

        assertEquals(0, order.rank(METADATA58));
        assertEquals(1, order.rank(at(chunks, 0)));
    }

    @Test
    public void noChunkListKeepsGivenOrderAfterTheMetadata() {
        for (List<byte[]> none : Arrays.asList(null, Collections.<byte[]>emptyList())) {
            ArbitraryDataChunkRequestOrder order = ArbitraryDataChunkRequestOrder.fromMetadata(METADATA58, none);

            List<String> items = new ArrayList<>(Arrays.asList(hash58("b"), hash58("a"), METADATA58, hash58("c")));
            order.sort(items, Function.identity());

            assertEquals(Arrays.asList(METADATA58, hash58("b"), hash58("a"), hash58("c")), items);
        }
    }

    @Test
    public void unknownHashesGoLastInTheirOwnOrder() {
        List<byte[]> chunks = chunks(3);
        ArbitraryDataChunkRequestOrder order = ArbitraryDataChunkRequestOrder.fromMetadata(METADATA58, chunks);

        String unknownA = hash58("unknown a");
        String unknownB = hash58("unknown b");
        List<String> items = new ArrayList<>(Arrays.asList(unknownB, at(chunks, 1), unknownA, at(chunks, 0)));
        order.sort(items, Function.identity());

        assertEquals(Arrays.asList(at(chunks, 0), at(chunks, 1), unknownB, unknownA), items);
    }

    @Test
    public void repeatedChunkKeepsItsFirstPosition() {
        // Two chunks with the same content have the same hash
        List<byte[]> chunks = chunks(4);
        chunks.set(3, chunks.get(1));
        ArbitraryDataChunkRequestOrder order = ArbitraryDataChunkRequestOrder.fromMetadata(METADATA58, chunks);

        assertEquals(3, order.rank(at(chunks, 1)));
        assertTrue(order.rank(at(chunks, 0)) < order.rank(at(chunks, 1)));
    }

    @Test
    public void emptyEntryInTheMetadataIsSkipped() {
        // The metadata reader turns an empty chunk string into null
        List<byte[]> chunks = chunks(3);
        chunks.set(1, null);
        ArbitraryDataChunkRequestOrder order = ArbitraryDataChunkRequestOrder.fromMetadata(METADATA58, chunks);

        assertEquals(2, order.rank(at(chunks, 0)));
        assertEquals(1, order.rank(at(chunks, 2)));
    }

    @Test
    public void largeResourceInFileOrder() {
        List<byte[]> chunks = chunks(2447);
        ArbitraryDataChunkRequestOrder order = ArbitraryDataChunkRequestOrder.fromMetadata(METADATA58, chunks);

        List<String> items = new ArrayList<>(hashes58(chunks));
        Collections.shuffle(items, new Random(2));
        order.sort(items, Function.identity());

        List<String> expected = new ArrayList<>();
        expected.add(at(chunks, chunks.size() - 1));
        expected.addAll(hashes58(chunks).subList(0, chunks.size() - 1));
        assertEquals(expected, items);
    }

    private static List<byte[]> chunks(int count) {
        return IntStream.range(0, count)
                .mapToObj(i -> Crypto.digest(("chunk " + i).getBytes(StandardCharsets.UTF_8)))
                .collect(Collectors.toCollection(ArrayList::new));
    }

    private static List<String> hashes58(List<byte[]> chunks) {
        return chunks.stream().map(Base58::encode).collect(Collectors.toList());
    }

    private static String at(List<byte[]> chunks, int index) {
        return Base58.encode(chunks.get(index));
    }

    private static String hash58(String text) {
        return Base58.encode(Crypto.digest(text.getBytes(StandardCharsets.UTF_8)));
    }
}
