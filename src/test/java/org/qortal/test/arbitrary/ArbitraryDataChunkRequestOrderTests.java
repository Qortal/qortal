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
    public void whatAPlayerReadsComesFirst() {
        List<byte[]> chunks = chunks(200);
        ArbitraryDataChunkRequestOrder usual = ArbitraryDataChunkRequestOrder.fromMetadata(METADATA58, chunks);
        assertSame(usual, usual.withReaders(Collections.emptyList()));
        ArbitraryDataChunkRequestOrder order = usual.withReaders(List.of(100));
        assertSame(order, order.withReaders(List.of(100)));

        assertEquals(expected(chunks, range(100, 140), range(0, 100), range(140, 199)), sorted(order, chunks));
        // Its window moves on, and what it has jumped over is in its usual place again
        assertEquals(expected(chunks, range(101, 141), range(0, 101), range(141, 199)), sorted(order.withReaders(List.of(101)), chunks));
        assertEquals(expected(chunks, range(150, 190), range(0, 150), range(190, 199)), sorted(order.withReaders(List.of(150)), chunks));
        // Nobody is there any more
        assertEquals(sorted(usual, chunks), sorted(order.withReaders(Collections.emptyList()), chunks));

        // As much patience as with the start of the file
        for (int i = 0; i < 199; i++) {
            String chunk = at(chunks, i);
            assertEquals(i <= 10 || i >= 100 && i < 108, order.isSoon(chunk));
            assertEquals(order.isSoon(chunk), order.getSoon().contains(chunk));
            if (i >= 100) {
                assertEquals(i < 108 ? Long.valueOf(3_000L) : i < 140 ? Long.valueOf(6_000L) : null, order.patience(chunk));
            } else {
                assertEquals("The start is needed as before", usual.patience(chunk), order.patience(chunk));
            }
        }
        assertEquals(Integer.MAX_VALUE, order.rank(hash58("not a chunk")));
        assertNull(order.patience(hash58("not a chunk")));
    }

    @Test
    public void allReadersGoOn() {
        List<byte[]> chunks = chunks(300);
        ArbitraryDataChunkRequestOrder order = ArbitraryDataChunkRequestOrder.fromMetadata(METADATA58, chunks).withReaders(List.of(200, 20));

        // In turns, the latest one first
        List<Integer> both = new ArrayList<>(List.of(200));
        for (int i = 0; i < 39; i++) {
            both.addAll(List.of(200 + i + 1, 20 + i));
        }
        both.add(59);
        assertEquals(expected(chunks, both, range(0, 20), range(60, 200), range(240, 299)), sorted(order, chunks));

        // Near each other, no chunk is lost
        order = order.withReaders(List.of(200, 203));
        assertEquals(expected(chunks, List.of(200, 201, 203, 202, 204, 205, 206, 207), range(208, 243), range(0, 200), range(243, 299)),
                sorted(order, chunks));
    }

    @Test
    public void manyJumpsDontLeaveManyWindows() {
        List<byte[]> chunks = chunks(1000);
        List<Integer> readers = IntStream.range(0, 10).mapToObj(i -> 900 - 90 * i).collect(Collectors.toList());
        ArbitraryDataChunkRequestOrder order = ArbitraryDataChunkRequestOrder.fromMetadata(METADATA58, chunks).withReaders(readers);
        List<String> items = sorted(order, chunks);

        // The latest one gets on nearly as if it was the only one
        assertEquals(expected(chunks, List.of(900, 901, 810, 902, 811, 720, 903, 812, 630)), items.subList(0, 11));
        // The window of the one before it is still there. The others may be players too, but only get their next chunk for now
        List<String> beforeTheOthers = items.subList(2, 2 + 40 + 40 + 8);
        for (int i = 0; i < 10; i++) {
            List<String> window = hashes58(chunks.subList(readers.get(i), readers.get(i) + 40));
            assertEquals(i < 2 ? 40 : 1, window.stream().filter(beforeTheOthers::contains).count());
            assertTrue(beforeTheOthers.contains(window.get(0)));
        }
        // The rest of theirs comes then, before what nobody reads
        assertEquals(expected(chunks, List.of(721, 631, 541, 451, 361, 271, 181, 91, 722)).subList(2, 11), items.subList(2 + 40 + 40 + 8, 2 + 40 + 40 + 8 + 9));
        assertEquals(at(chunks, 0), items.get(2 + 10 * 40));
    }

    @Test
    public void whoWaitsGetsMoreThanTheNextChunk() {
        // Two play what is there already. They ask again and again, so they are always the latest
        List<byte[]> chunks = chunks(300);
        ArbitraryDataChunkRequestOrder order = ArbitraryDataChunkRequestOrder.fromMetadata(METADATA58, chunks).withReaders(List.of(200, 100, 50));
        List<Integer> there = new ArrayList<>(range(100, 140));
        there.addAll(range(200, 240));
        List<String> missing = sorted(order, chunks);
        missing.removeAll(there.stream().map(index -> at(chunks, index)).collect(Collectors.toList()));
        assertEquals(expected(chunks, range(50, 90), range(0, 50), range(90, 100), range(140, 200), range(240, 299)), missing);

        // What the two miss comes before all but its next chunk
        missing.addAll(List.of(at(chunks, 139), at(chunks, 238)));
        order.sort(missing, Function.identity());
        assertEquals(expected(chunks, List.of(50, 238, 139, 51, 52)), missing.subList(0, 7));
        assertTrue("Another peer is asked when one keeps it waiting", order.isSoon(at(chunks, 50)));
    }

    @Test
    public void readersNearTheEndAndLastChunks() {
        List<byte[]> chunks = chunks(60);
        ArbitraryDataChunkRequestOrder order = ArbitraryDataChunkRequestOrder.fromMetadata(METADATA58, chunks)
                .withEnd(4).withReaders(List.of(50));
        assertEquals(expected(chunks, range(50, 59), range(0, 50)), sorted(order, chunks));
        assertSame("The last chunks keep their place", order, order.withEnd(4));

        order = order.withReaders(List.of(20));
        assertEquals(expected(chunks, range(20, 59), range(0, 20)), sorted(order, chunks));
        order = order.withReaders(List.of(10));
        assertEquals(expected(chunks, range(10, 50), range(0, 6), List.of(58, 57, 56), range(6, 10), range(50, 56)), sorted(order, chunks));

        // It reads the last chunk, or chunks that aren't known or come twice
        order = order.withEnd(0);
        assertEquals(sorted(order.withReaders(Collections.emptyList()), chunks), sorted(order.withReaders(List.of(59)), chunks));
        chunks.set(31, null);
        chunks.set(33, chunks.get(30));
        order = ArbitraryDataChunkRequestOrder.fromMetadata(METADATA58, chunks).withReaders(List.of(30));
        assertEquals(2, order.rank(at(chunks, 30)));
        assertEquals(3, order.rank(at(chunks, 32)));
        assertEquals(4, order.rank(at(chunks, 34)));
    }

    /** All in the order in which they are requested. */
    private static List<String> sorted(ArbitraryDataChunkRequestOrder order, List<byte[]> chunks) {
        List<String> items = new ArrayList<>(hashes58(chunks));
        items.add(METADATA58);
        Collections.shuffle(items, new Random(3));
        order.sort(items, Function.identity());
        return items;
    }

    private static List<Integer> range(int start, int end) {
        return IntStream.range(start, end).boxed().collect(Collectors.toList());
    }

    /** The metadata and the last chunk, then these. */
    @SafeVarargs
    private static List<String> expected(List<byte[]> chunks, List<Integer>... parts) {
        List<String> expected = new ArrayList<>(List.of(METADATA58, at(chunks, chunks.size() - 1)));
        for (List<Integer> part : parts) {
            part.forEach(index -> expected.add(at(chunks, index)));
        }
        return expected;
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
