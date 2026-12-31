package org.qortal.test.arbitrary;

import org.apache.commons.lang3.reflect.FieldUtils;
import org.junit.Before;
import org.junit.Test;
import org.qortal.arbitrary.ArbitraryDataBuildQueueItem;
import org.qortal.arbitrary.ArbitraryDataFile;
import org.qortal.arbitrary.ArbitraryDataFile.ResourceIdType;
import org.qortal.arbitrary.ArbitraryDataReader;
import org.qortal.arbitrary.ArbitraryDataResource;
import org.qortal.arbitrary.misc.Service;
import org.qortal.controller.arbitrary.ArbitraryDataBuildManager;
import org.qortal.controller.arbitrary.ArbitraryDataFileListManager;
import org.qortal.controller.arbitrary.ArbitraryDataFileRequestThread;
import org.qortal.controller.arbitrary.ArbitraryDataStream;
import org.qortal.controller.arbitrary.ArbitraryDataStream.State;
import org.qortal.controller.arbitrary.ArbitraryDataStreamManager;
import org.qortal.controller.arbitrary.WaitingRequests;
import org.qortal.data.arbitrary.ArbitraryResourceStatus.Status;
import org.qortal.data.transaction.ArbitraryTransactionData;
import org.qortal.data.transaction.ArbitraryTransactionData.Compression;
import org.qortal.data.transaction.ArbitraryTransactionData.DataType;
import org.qortal.data.transaction.ArbitraryTransactionData.Method;
import org.qortal.network.Peer;
import org.qortal.repository.Repository;
import org.qortal.repository.RepositoryManager;
import org.qortal.settings.Settings;
import org.qortal.test.common.Common;
import org.qortal.test.common.PublishedVideo;
import org.qortal.test.common.StreamingCommon;
import org.qortal.utils.NTP;
import org.qortal.utils.Triple;

import java.io.File;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class ArbitraryDataStreamTests extends StreamingCommon {

    private static final int SIZE = 1_300_000; // 3 chunks

    private final WaitingRequests waitingRequests = new WaitingRequests(100);
    private byte[] content;

    @Before
    public void createContent() {
        content = PublishedVideo.createMp4(SIZE, 1000, true);
    }

    @Test
    public void testSimilarNamesDoNotShareAStream() throws Exception {
        PublishedVideo.registerName("alice-clip", "chloe");
        String[][] resources = {{"alice", "alice", "clip-1"}, {"alice-clip", "chloe", "1"}, {"bob", "bob", "AbC"}, {"bob", "bob", "abc"}};
        List<byte[]> contents = new ArrayList<>();
        for (String[] resource : resources) {
            contents.add(PublishedVideo.createMp4(SIZE, 1000, true));
            PublishedVideo.publish(resource[0], resource[1], resource[2], contents.get(contents.size() - 1)).putBackAll();
        }

        for (int i = 0; i < resources.length; i++) {
            ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, resources[i][0], resources[i][2]);
            assertSameBytes(contents.get(i), readAll(stream, waitingRequests));
        }
    }

    @Test
    public void testSameResourceSharesAStream() throws Exception {
        PublishedVideo.publish("alice", "alice", null, content);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", null);

        assertNotNull(stream);
        assertSame(stream, manager.getOrStart(Service.VIDEO, "Alice", "default"));
        assertSame(stream, manager.getRunning(Service.VIDEO, "ALICE", ""));
        assertNull(manager.getRunning(Service.AUDIO, "alice", null));
    }

    @Test
    public void testFirstRequestsShareOneStream() throws Exception {
        PublishedVideo.publish("alice", "alice", "clip", content).putBackAll();
        CyclicBarrier barrier = new CyclicBarrier(20);
        List<Future<ArbitraryDataStream>> requests = submit(20, () -> {
            barrier.await();
            ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
            assertSameBytes(content, readAll(stream, waitingRequests));
            return stream;
        });

        Set<ArbitraryDataStream> streams = new HashSet<>();
        for (Future<ArbitraryDataStream> request : requests) {
            streams.add(request.get(10, TimeUnit.SECONDS));
        }
        assertEquals(1, streams.size());
        assertEquals(1, countStreamFolders());
    }

    @Test
    public void testQueuedResourceIsStreamed() throws Exception {
        PublishedVideo.publish("alice", "alice", "clip", content).putBackAll();
        ArbitraryDataReader reader = createReader("clip");
        assertTrue(reader.loadAsynchronously(false, 1));
        assertTrue(reader.isBuilding());
        Map<String, ArbitraryDataBuildQueueItem> queue = ArbitraryDataBuildManager.getInstance().arbitraryDataBuildQueue;
        ArbitraryDataBuildQueueItem queueItem = queue.values().iterator().next();

        assertSameBytes(content, readAll(manager.getOrStart(Service.VIDEO, "alice", "clip"), waitingRequests));
        // Queued again, it would be built twice
        assertSame(queueItem, queue.values().iterator().next());
    }

    @Test
    public void testOnlyMediaIsStreamed() throws Exception {
        byte[] page = content.clone();
        System.arraycopy("<!DOCTYPE html>".getBytes(StandardCharsets.UTF_8), 0, page, 0, 15);
        byte[] encryptedByApp = new byte[SIZE];
        new Random(1).nextBytes(encryptedByApp);

        for (byte[] otherContent : List.of(page, encryptedByApp)) {
            String identifier = "clip" + otherContent[0];
            PublishedVideo.publish("alice", "alice", identifier, otherContent).putBackAll();
            ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", identifier);

            assertFalse(stream.awaitOpen(5000, 5000, waitingRequests));
            assertEquals(State.ENDED, stream.getState());
            assertEquals("It must be checked first", 0L, FieldUtils.readField(stream, "available", true));
            assertEquals(0, countStreamFolders());
            // It isn't tried again and again
            assertSame(stream, manager.getOrStart(Service.VIDEO, "alice", identifier));
        }
    }

    @Test
    public void testWhatIsNotStreamed() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", content);
        video.putBackAll();
        PublishedVideo.publish("alice", "alice", Service.VIDEO, "small", Arrays.copyOf(content, 500_000), 100_000).putBackAll();
        PublishedVideo.publish("alice", "alice", Service.DOCUMENT, "clip", content, ArbitraryDataFile.CHUNK_SIZE).putBackAll();

        assertNull(manager.getOrStart(Service.VIDEO, "alice", "small"));
        assertNull(manager.getOrStart(Service.VIDEO, "alice", "unknown"));
        assertNull(manager.getOrStart(Service.DOCUMENT, "alice", "clip"));

        changeSetting("qdnStreamingEnabled", false);
        assertNull(manager.getOrStart(Service.VIDEO, "alice", "clip"));
        changeSetting("qdnStreamingEnabled", true);

        changeSetting("qdnEnabled", false);
        assertNull(manager.getOrStart(Service.VIDEO, "alice", "clip"));
        changeSetting("qdnEnabled", true);

        changeSetting("publicDataEnabled", false);
        assertNull(manager.getOrStart(Service.VIDEO, "alice", "clip"));
        changeSetting("publicDataEnabled", true);

        ArbitraryDataBuildQueueItem failedBuild = new ArbitraryDataBuildQueueItem("alice", ResourceIdType.NAME, Service.VIDEO, "clip");
        ArbitraryDataBuildManager.getInstance().addToFailedBuildsList(failedBuild);
        assertNull(manager.getOrStart(Service.VIDEO, "alice", "clip"));
        ArbitraryDataBuildManager.getInstance().arbitraryDataFailedBuilds.clear();

        Path completeFile = ArbitraryDataFile.fromTransactionData(video.transactionData).getFilePath();
        Files.write(completeFile, new byte[1]);
        assertNull(manager.getOrStart(Service.VIDEO, "alice", "clip"));
        Files.delete(completeFile);

        assertEquals(0, countStreamFolders());
        assertNotNull(manager.getOrStart(Service.VIDEO, "alice", "clip"));
    }

    @Test
    public void testOtherTransactionsAreNotStreamed() throws Exception {
        ArbitraryTransactionData transactionData = PublishedVideo.publish("alice", "alice", "clip", content).transactionData;
        assertTrue(isStreamable(transactionData));
        Object[][] changes = {{"method", Method.PATCH}, {"dataType", DataType.RAW_DATA}, {"compression", Compression.NONE},
                {"secret", null}, {"secret", new byte[16]}, {"metadataHash", null}, {"size", SIZE / 16 * 16 + 1}};
        for (Object[] change : changes) {
            String field = (String) change[0];
            Object value = FieldUtils.readField(transactionData, field, true);
            FieldUtils.writeField(transactionData, field, change[1], true);
            assertFalse(field, isStreamable(transactionData));
            FieldUtils.writeField(transactionData, field, value, true);
        }

        FieldUtils.writeStaticField(NTP.class, "isOffsetSet", false, true);
        assertFalse(isStreamable(transactionData));
    }

    @Test
    public void testStreamingIsOffByDefault() throws Exception {
        Common.useDefaultSettings();
        assertFalse(Settings.getInstance().isQdnStreamingEnabled());
    }

    @Test
    public void testNoStreamIfTheDiskIsFull() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", content);
        video.putBackAll();
        long minFreeSpace = 1024 * 1024 * 1024L;
        AtomicLong usableSpace = new AtomicLong(minFreeSpace + SIZE - 1);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        changeUsableSpace(stream, usableSpace);
        assertFalse(stream.awaitOpen(5000, 5000, waitingRequests));
        assertEquals(State.ENDED, stream.getState());

        manager.cleanup(System.currentTimeMillis() + 11 * MINUTE);
        stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        changeUsableSpace(stream, usableSpace);
        usableSpace.incrementAndGet();
        assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));
        long available = stream.awaitBytes(0, 0, waitingRequests);
        usableSpace.set(minFreeSpace - 1);
        assertEquals(-1, stream.awaitBytes(available, 5000, waitingRequests));
    }

    @Test
    public void testLastBytesAreOnlyServedIfAllIsRight() throws Exception {
        PublishedVideo.publish("alice", "alice", "clip", content).putBackAll();
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        // As if the metadata belonged to other data
        FieldUtils.writeField(FieldUtils.readField(stream, "transactionData", true), "data", new byte[32], true);

        assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));
        assertTrue(stream.awaitBytes(1_000_000, 5000, waitingRequests) > 0);
        assertEquals(-1, stream.awaitBytes(SIZE - 1, 5000, waitingRequests));
        assertEquals(State.ENDED, stream.getState());
    }

    @Test
    public void testOldStreamsAreDeletedAtStart() throws Exception {
        for (boolean isEnabled : new boolean[] {true, false}) {
            changeSetting("qdnStreamingEnabled", isEnabled);
            Files.createDirectories(streamsPath.resolve("signature-1/data"));
            Files.write(streamsPath.resolve("signature-1/data/video.mp4"), content);
            Path builtFile = Files.createDirectories(streamsPath.resolveSibling("NAME")).resolve("built");
            Files.write(builtFile, content);

            manager.start();
            assertFalse(Files.exists(streamsPath));
            assertTrue(Files.exists(builtFile));
            stopTimer(); // Else the first one would go on in the tests that follow
            manager.start();
        }
    }

    @Test
    public void testNoStreamIsLeftAfterShutdown() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", content);
        video.putBackMetadata();
        video.putBack(0);
        video.putBack(2);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));
        PublishedVideo.publish("alice", "alice", "other", content).putBackAll();
        ArbitraryDataStream completeStream = manager.getOrStart(Service.VIDEO, "alice", "other");
        assertSameBytes(content, readAll(completeStream, waitingRequests));
        long available = stream.awaitBytes(0, 5000, waitingRequests);
        Future<Long> request = executor.submit(() -> stream.awaitBytes(available, 60_000, waitingRequests));
        awaitWaiting(waitingRequests, 1);
        assertEquals(2, countStreamFolders());

        manager.shutdown();
        assertEquals(0, countStreamFolders());
        assertEquals(State.CANCELLED, stream.getState());
        assertEquals(State.CANCELLED, completeStream.getState());
        assertEquals(-1L, (long) request.get(5, TimeUnit.SECONDS));

        // Requests may still come in
        assertNull(manager.getOrStart(Service.VIDEO, "alice", "clip"));
        assertNull(manager.getRunning(Service.VIDEO, "alice", "clip"));
        assertEquals(0, countStreamFolders());
    }

    @Test
    public void testNewVersionReplacesTheOldOne() throws Exception {
        PublishedVideo.publish("alice", "alice", "clip", content).putBackAll();
        ArbitraryDataStream oldStream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertSameBytes(content, readAll(oldStream, waitingRequests));

        byte[] newContent = PublishedVideo.createMp4(SIZE, 1000, true);
        PublishedVideo.publish("alice", "alice", "clip", newContent).putBackAll();
        assertSame(oldStream, manager.getOrStart(Service.VIDEO, "alice", "clip"));
        letTimePass(oldStream, "lastChecked", 11);
        ArbitraryDataStream newStream = manager.getOrStart(Service.VIDEO, "alice", "clip");

        assertEquals(State.ENDED, oldStream.getState());
        assertSameBytes(newContent, readAll(newStream, waitingRequests));
        assertEquals(1, countStreamFolders());
        letTimePass(newStream, "lastChecked", 11);
        assertSame(newStream, manager.getOrStart(Service.VIDEO, "alice", "clip"));

        // A version that isn't streamed ends it too
        PublishedVideo.publish("alice", "alice", Service.VIDEO, "clip", Arrays.copyOf(content, 500_000), 100_000);
        letTimePass(newStream, "lastChecked", 11);
        assertNull(manager.getOrStart(Service.VIDEO, "alice", "clip"));
        assertEquals(State.ENDED, newStream.getState());
    }

    @Test
    public void testDataThatMayNotBeStoredAnyMoreIsCancelled() throws Exception {
        PublishedVideo.publish("alice", "alice", "clip", content).putBackAll();
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));

        changeSetting("publicDataEnabled", false);
        letTimePass(stream, "lastChecked", 11);
        assertSame(stream, manager.getOrStart(Service.VIDEO, "alice", "clip"));
        assertEquals(State.CANCELLED, stream.getState());
    }

    @Test
    public void testTooManyStreams() throws Exception {
        List<ArbitraryDataStream> streams = new ArrayList<>();
        byte[] smallContent = Arrays.copyOf(content, 600_000);
        for (int i = 0; i <= 32; i++) {
            PublishedVideo.publish("alice", "alice", "clip" + i, smallContent).putBackAll();
            if (i < 32) {
                streams.add(manager.getOrStart(Service.VIDEO, "alice", "clip" + i));
                assertTrue(streams.get(i).awaitOpen(5000, 5000, waitingRequests));
            }
        }
        assertNull(manager.getOrStart(Service.VIDEO, "alice", "clip32"));

        letTimePass(streams.get(7), "lastUsed", 61);
        letTimePass(streams.get(5), "lastUsed", 62);
        assertNotNull(manager.getOrStart(Service.VIDEO, "alice", "clip32"));
        assertEquals(State.ENDED, streams.get(5).getState());
        assertNull(manager.getRunning(Service.VIDEO, "alice", "clip5"));
        assertEquals(State.RUNNING, streams.get(7).getState());

        // Those that hold nothing any more don't count
        letTimePass(streams.get(7), "lastUsed", 0);
        streams.get(9).awaitOpen(0, 0, waitingRequests);
        manager.cancel(signature58(streams.get(9)));
        assertNotNull(manager.getOrStart(Service.VIDEO, "alice", "clip5"));
        assertEquals(State.RUNNING, streams.get(7).getState());
    }

    @Test
    public void testAbandonedRequestsGiveWay() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", content);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        WaitingRequests waitingForStart = new WaitingRequests(60);
        Future<Boolean> oldest = executor.submit(() -> stream.awaitOpen(20_000, 20_000, waitingForStart));
        awaitWaiting(waitingForStart, 1);
        List<Future<Boolean>> abandoned = submit(59, () -> stream.awaitOpen(20_000, 20_000, waitingForStart));
        awaitWaiting(waitingForStart, 60);

        Future<Boolean> newest = executor.submit(() -> stream.awaitOpen(20_000, 20_000, waitingForStart));
        assertFalse(oldest.get(5, TimeUnit.SECONDS));
        assertEquals(State.OPENING, stream.getState());
        awaitWaiting(waitingForStart, 60);

        video.putBackAll();
        assertTrue(newest.get(5, TimeUnit.SECONDS));
        for (Future<Boolean> request : abandoned) {
            assertTrue(request.get(5, TimeUnit.SECONDS));
        }
        awaitWaiting(waitingForStart, 0);
    }

    @Test
    public void testMoreRequestsThanPlacesOnOneStream() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", content);
        video.putBackMetadata();
        video.putBack(0);
        video.putBack(video.getChunkCount() - 1);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        WaitingRequests waitingInFile = new WaitingRequests(40);
        List<Future<byte[]>> requests = submit(41, () -> readAll(stream, waitingInFile));
        awaitWaiting(waitingInFile, 40);

        for (int i = 1; i < video.getChunkCount() - 1; i++) {
            video.putBack(i);
        }
        for (Future<byte[]> request : requests) {
            assertSameBytes(content, request.get(10, TimeUnit.SECONDS));
        }
    }

    @Test
    public void testWaitingEndsInTime() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", content);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertFalse(stream.awaitOpen(200, 200, waitingRequests));
        assertEquals(State.OPENING, stream.getState());

        video.putBackMetadata();
        video.putBack(0);
        video.putBack(video.getChunkCount() - 1);
        assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));
        assertEquals(State.RUNNING, stream.getState());
        assertEquals(SIZE, stream.getSize());
        assertEquals(PublishedVideo.FILENAME, stream.getFilename());
        long available = stream.awaitBytes(0, 0, waitingRequests);
        assertTrue(available > 500_000 && available < ArbitraryDataFile.CHUNK_SIZE);
        assertEquals(1, stream.awaitBytes(available - 1, 0, waitingRequests));
        assertEquals(0, stream.awaitBytes(available, 200, waitingRequests));
    }

    @Test
    public void testChunksAreOnlyDecodedWhenTheyAreNeeded() throws Exception {
        PublishedVideo.publish("alice", "alice", "clip", content).putBackAll();
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        CyclicBarrier barrier = new CyclicBarrier(20);
        List<Future<Boolean>> requests = submit(20, () -> {
            barrier.await();
            return stream.awaitOpen(5000, 5000, waitingRequests);
        });

        for (Future<Boolean> request : requests) {
            assertTrue(request.get(5, TimeUnit.SECONDS));
        }
        assertTrue(stream.awaitBytes(0, 0, waitingRequests) <= ArbitraryDataFile.CHUNK_SIZE);
    }

    @Test
    public void testCanStart() throws Exception {
        byte[] longContent = PublishedVideo.createMp4(3_000_000, 600_000, true);
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "front", longContent);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "front");
        assertFalse(stream.canStart());
        video.putBackMetadata();
        video.putBack(video.getChunkCount() - 1);
        for (int i = 0; i < 3; i++) {
            video.putBack(i);
            assertFalse(stream.canStart());
        }
        video.putBack(3); // The index, and 1 MiB behind it
        assertTrue(stream.canStart());

        video = PublishedVideo.publish("alice", "alice", "end", PublishedVideo.createMp4(3_000_000, 600_000, false));
        stream = manager.getOrStart(Service.VIDEO, "alice", "end");
        video.putBackAll();
        Files.delete(video.getChunkPath(4));
        assertFalse(stream.canStart());
        video.putBack(4);
        assertTrue(stream.canStart());

        manager.cancel(video.signature58);
        assertFalse(stream.canStart());
    }

    @Test
    public void testIndexAtTheEnd() throws Exception {
        int indexStart = 6_000_000 - 1_500_000;
        content = PublishedVideo.createMp4WithIndexAtEnd(6_000_000, 1_500_000);
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "end", content);
        int last = video.getChunkCount() - 1;
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "end");
        assertNull(stream.getStartChunkCounts());
        assertEquals(-1, stream.getWantedEndChunkCount());

        video.putBackMetadata();
        video.putBack(last);
        assertFalse(stream.canStart());
        assertNull("Nobody knows yet", stream.getStartChunkCounts());
        assertEquals(-1, stream.getWantedEndChunkCount());

        // Not only when somebody asks for the status
        video.putBack(0);
        assertEquals(3, stream.getWantedEndChunkCount());
        assertEquals("The status of a player that waits", 0, stream.awaitBytes(indexStart, 0, waitingRequests));
        assertArrayEquals(new int[] {2, 3 + 3}, stream.getStartChunkCounts());

        video.putBack(1);
        video.putBack(2);
        assertFalse(stream.canStart());
        assertArrayEquals(new int[] {4, 6}, stream.getStartChunkCounts());
        int needed = 1;
        while (!stream.canStart()) {
            assertTrue(stream.getStartChunkCounts()[0] < stream.getStartChunkCounts()[1]);
            assertEquals(0, stream.awaitBytes(indexStart, 0, waitingRequests));
            video.putBack(last - needed++);
        }
        assertTrue("The index gets smaller in the zip", needed <= 3);
        assertEquals("What is there isn't wanted any more", 0, stream.getWantedEndChunkCount());

        // Seconds in the middle are waited for, as always. But a browser asks for the block that the index starts in.
        int blockStart = indexStart - indexStart % (32 * 1024);
        assertTrue(blockStart < indexStart);
        try (SeekableByteChannel channel = stream.open()) {
            for (int position : new int[] {blockStart, indexStart, indexStart + 12_345, content.length - 1}) {
                int length = content.length - position;
                assertEquals(length, stream.awaitBytes(position, 0, waitingRequests));
                assertSameBytes(Arrays.copyOfRange(content, position, content.length), read(channel, position, length));
            }
            assertEquals(0, stream.awaitBytes(blockStart - 1, 0, waitingRequests));
            assertEquals(0, stream.awaitBytes(2_000_000, 0, waitingRequests));
        }

        video.putBackAll();
        assertSameBytes(content, readAll(stream, waitingRequests));
        assertTrue(stream.canStart());
        // With the checksums of all
        assertSameBytes(content, Files.readAllBytes(manager.takeOutput(video.transactionData.getSignature()).resolve(PublishedVideo.FILENAME)));
    }

    @Test
    public void testStoredVideoStartsEarly() throws Exception {
        content = PublishedVideo.createMp4(3_000_000, 600_000, true);
        PublishedVideo video = PublishedVideo.publishStored("alice", "alice", "front", content);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "front");
        video.putBackMetadata();
        video.putBack(video.getChunkCount() - 1);
        for (int i = 0; i < 3; i++) {
            video.putBack(i);
            assertFalse(stream.canStart());
        }
        video.putBack(3); // The index, and 1 MiB behind it
        assertTrue(stream.canStart());
        assertEquals(PublishedVideo.FILENAME, stream.getFilename());
        assertEquals(content.length, stream.getSize());
        int available = (int) stream.awaitBytes(0, 0, waitingRequests);
        assertTrue(available > 2_000_000 && available < content.length);
        try (SeekableByteChannel channel = stream.open()) {
            assertSameBytes(Arrays.copyOf(content, available), read(channel, 0, available));
        }

        video.putBackAll();
        assertSameBytes(content, readAll(stream, waitingRequests));
        // With the checksums of all
        assertSameBytes(content, Files.readAllBytes(manager.takeOutput(video.transactionData.getSignature()).resolve(PublishedVideo.FILENAME)));
    }

    @Test
    public void testStoredVideoWithIndexAtTheEnd() throws Exception {
        int indexStart = 6_000_000 - 1_500_000;
        content = PublishedVideo.createMp4WithIndexAtEnd(6_000_000, 1_500_000);
        PublishedVideo video = PublishedVideo.publishStored("alice", "alice", "end", content);
        int last = video.getChunkCount() - 1;
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "end");
        video.putBackMetadata();
        video.putBack(last);
        video.putBack(0);
        assertEquals("Exactly those that have it", 4, stream.getWantedEndChunkCount());
        video.putBack(1);
        video.putBack(2);
        for (int i = 1; i < 4; i++) {
            assertFalse(stream.canStart());
            assertEquals(4, stream.getWantedEndChunkCount());
            assertArrayEquals(new int[] {3 + i, 3 + 4}, stream.getStartChunkCounts());
            video.putBack(last - i);
        }
        assertTrue(stream.canStart());
        assertEquals(0, stream.getWantedEndChunkCount());

        assertEquals(1_500_000, stream.awaitBytes(indexStart, 0, waitingRequests));
        assertEquals("Not there yet", 0, stream.awaitBytes(2_000_000, 0, waitingRequests));
        try (SeekableByteChannel channel = stream.open()) {
            assertSameBytes(Arrays.copyOfRange(content, indexStart, content.length), read(channel, indexStart, 1_500_000));
        }

        video.putBackAll();
        assertSameBytes(content, readAll(stream, waitingRequests));
        assertSameBytes(content, Files.readAllBytes(manager.takeOutput(video.transactionData.getSignature()).resolve(PublishedVideo.FILENAME)));
    }

    /** 12 chunks in the zip as they are, of which only the first and the last one are there. */
    private PublishedVideo publishForJumps() throws Exception {
        content = PublishedVideo.createMp4(6_000_000, 1000, true);
        PublishedVideo video = PublishedVideo.publishStored("alice", "alice", "clip", content);
        assertEquals(12, video.getChunkCount());
        video.putBackMetadata();
        video.putBack(0);
        video.putBack(11);
        return video;
    }

    /** The position of the first byte that is in this chunk. */
    private static int getChunkStart(int chunk) {
        // Before it are the IV, the entry of the folder, and the header of the video
        return chunk * ArbitraryDataFile.CHUNK_SIZE - 16 - 53 - 30 - ("data/" + PublishedVideo.FILENAME).length();
    }

    private void assertReads(ArbitraryDataStream stream, int start, int end) throws Exception {
        assertEquals(end - start, stream.awaitBytes(start, 5000, waitingRequests));
        try (SeekableByteChannel channel = stream.open()) {
            assertSameBytes(Arrays.copyOfRange(content, start, end), read(channel, start, end - start));
        }
    }

    @Test
    public void testJumpNeedsOnlyTheChunksThere() throws Exception {
        PublishedVideo video = publishForJumps();
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));
        int position = getChunkStart(6) + 100_000;
        assertEquals(0, stream.awaitBytes(position, 200, waitingRequests));
        video.putBack(6);
        assertReads(stream, position, getChunkStart(7));

        // Goes on over the border when the next one comes
        Future<Long> request = executor.submit(() -> stream.awaitBytes(getChunkStart(7), 10_000, waitingRequests));
        awaitWaiting(waitingRequests, 1);
        Thread.sleep(300);
        assertFalse(request.isDone());
        video.putBack(7);
        assertEquals(ArbitraryDataFile.CHUNK_SIZE, (long) request.get(5, TimeUnit.SECONDS));
        assertReads(stream, getChunkStart(7), getChunkStart(8));

        // The rest is as before
        assertReads(stream, 0, getChunkStart(1));
        for (int missing : new int[] {getChunkStart(1), getChunkStart(6) - 1, getChunkStart(6), getChunkStart(6) + 15, getChunkStart(8)}) {
            assertEquals(0, stream.awaitBytes(missing, 150, waitingRequests));
        }
        assertReads(stream, content.length - 1, content.length);
        assertEquals("Not decoded in its turn yet", getChunkStart(1), stream.awaitBytes(0, 0, waitingRequests));
        assertFalse(stream.canStart());

        // Back to the start, up to the chunks that were decoded already
        video.putBack(1);
        assertReads(stream, getChunkStart(1), getChunkStart(2));
        for (int i = 2; i < 11; i++) {
            video.putBack(i);
        }
        assertReads(stream, getChunkStart(5), getChunkStart(6));
        assertSameBytes(content, readAll(stream, waitingRequests));
        // With the checksums of all
        assertSameBytes(content, Files.readAllBytes(manager.takeOutput(video.transactionData.getSignature()).resolve(PublishedVideo.FILENAME)));
    }

    @Test
    public void testAllIsCheckedAfterAJump() throws Exception {
        PublishedVideo video = publishForJumps();
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        // As if the metadata belonged to other data
        FieldUtils.writeField(FieldUtils.readField(stream, "transactionData", true), "data", new byte[32], true);
        video.putBackAll();
        for (int i = 11; i > 0; i--) {
            assertReads(stream, getChunkStart(i), i == 11 ? content.length : getChunkStart(i + 1));
        }
        assertEquals("All but the start was read, and nothing is wrong with that", State.RUNNING, stream.getState());
        assertNull(manager.takeOutput(video.transactionData.getSignature()));
        assertEquals(State.ENDED, stream.getState());
    }

    @Test
    public void testDamagedChunkIsNotReadAfterAJump() throws Exception {
        PublishedVideo video = publishForJumps();
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));
        video.putBack(6);
        byte[] damaged = Files.readAllBytes(video.getChunkPath(6));
        damaged[400_000] ^= 1;
        Files.write(video.getChunkPath(6), damaged);
        int position = getChunkStart(6) + 1000;
        assertEquals(0, stream.awaitBytes(position, 300, waitingRequests));
        assertTrue("Maybe it is still being written", Files.exists(video.getChunkPath(6)));

        Files.setLastModifiedTime(video.getChunkPath(6), FileTime.fromMillis(System.currentTimeMillis() - 6000));
        assertEquals(0, stream.awaitBytes(position, 300, waitingRequests));
        assertFalse("It has to be requested again", Files.exists(video.getChunkPath(6)));
        assertTrue("Alone", Files.exists(video.getChunkPath(0)) && Files.exists(video.getChunkPath(11)));
        assertEquals(State.RUNNING, stream.getState());

        video.putBack(6);
        assertReads(stream, position, getChunkStart(7));
    }

    @Test
    public void testBuildStartsAfterAJump() throws Exception {
        PublishedVideo video = publishForJumps();
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));
        for (int i = 6; i < 11; i++) {
            video.putBack(i);
        }
        for (int i = 6; i < 11; i++) {
            assertReads(stream, getChunkStart(i) + 16, getChunkStart(i + 1));
        }
        assertReads(stream, getChunkStart(11), content.length);
        manager.cleanup(System.currentTimeMillis());
        assertFalse("Not complete yet", createReader("clip").isBuilding());

        // The player has all it wants. The rest comes later, and nobody asks for it
        for (int i = 1; i < 6; i++) {
            video.putBack(i);
        }
        manager.cleanup(System.currentTimeMillis());
        assertTrue(createReader("clip").isBuilding());
    }

    @Test
    public void testLookingAtAPartBuildsNothing() throws Exception {
        content = PublishedVideo.createMp4(6_000_000, 100_000, false);
        testNothingIsBuiltAfterReading("index", content.length - 128 * 1024);
        testNothingIsBuiltAfterReading("middle", getChunkStart(6) + 1000);
        content = PublishedVideo.createMp4(6_000_000, 100_000, true);
        testNothingIsBuiltAfterReading("tags", content.length - 128);
    }

    private void testNothingIsBuiltAfterReading(String identifier, int position) throws Exception {
        PublishedVideo video = PublishedVideo.publishStored("alice", "alice", identifier, content);
        video.putBackAll();
        Files.delete(video.getChunkPath(8));
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", identifier);
        assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));
        assertTrue(stream.awaitBytes(position, 5000, waitingRequests) > 0);

        // Then the player is closed
        video.putBack(8);
        manager.cleanup(System.currentTimeMillis());
        assertFalse("Nobody wants the rest: " + identifier, createReader(identifier).isBuilding());
        assertEquals("Nothing is decoded for it", getChunkStart(1), stream.awaitBytes(0, 0, waitingRequests));
    }

    @Test
    public void testCleanupDoesNotWaitForARequest() throws Exception {
        PublishedVideo video = publishForJumps();
        video.putBackAll();
        Files.delete(video.getChunkPath(3));
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));
        assertReads(stream, getChunkStart(10) + 1000, getChunkStart(11));
        assertReads(stream, getChunkStart(11), content.length);
        video.putBack(3);

        // It runs on the Controller's thread, and a request may need long on a slow disk
        Lock lock = (Lock) FieldUtils.readField(stream, "lock", true);
        lock.lock();
        try {
            executor.submit(() -> manager.cleanup(System.currentTimeMillis())).get(5, TimeUnit.SECONDS);
            assertFalse(createReader("clip").isBuilding());
        } finally {
            lock.unlock();
        }
        manager.cleanup(System.currentTimeMillis());
        assertTrue("The next one looks again", createReader("clip").isBuilding());
    }

    @Test
    public void testJumpWaitsOnlyForItsOwnChunk() throws Exception {
        PublishedVideo video = publishForJumps();
        video.putBackAll();
        Files.delete(video.getChunkPath(8));
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));
        assertFalse(stream.isAwaited());

        // What is there before it may be a lot. Until that was decoded, nobody would know that a player waits
        Future<Long> request = executor.submit(() -> stream.awaitBytes(getChunkStart(8) + 1000, 10_000, waitingRequests));
        awaitWaiting(waitingRequests, 1);
        assertTrue(stream.isAwaited());
        assertEquals("Decoded what it doesn't need", getChunkStart(1), stream.awaitBytes(0, 0, waitingRequests));
        video.putBack(8);
        assertEquals(ArbitraryDataFile.CHUNK_SIZE - 1000, (long) request.get(5, TimeUnit.SECONDS));

        // Whoever reads on from the start, needs it
        assertSameBytes(content, readAll(stream, waitingRequests));
    }

    @Test
    public void testJumpInADeflatedVideoWaits() throws Exception {
        content = PublishedVideo.createMp4(6_000_000, 1000, true);
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", content);
        video.putBackAll();
        Files.delete(video.getChunkPath(3));
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertEquals(0, stream.awaitBytes(getChunkStart(6) + 1000, 300, waitingRequests));
        assertEquals(List.of(), stream.getReadChunks());
        video.putBack(3);
        assertTrue(stream.awaitBytes(getChunkStart(6) + 1000, 5000, waitingRequests) > 0);
        assertTrue("From the start", stream.awaitBytes(0, 0, waitingRequests) > getChunkStart(6) + 1000);
    }

    @Test
    public void testWhereRequestsRead() throws Exception {
        PublishedVideo video = publishForJumps();
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertEquals(List.of(), stream.getReadChunks());
        assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));

        // Nobody jumps
        assertEquals(0, stream.awaitBytes(getChunkStart(1), 0, waitingRequests));
        assertEquals(List.of(), stream.getReadChunks());
        assertEquals(0, stream.awaitBytes(getChunkStart(1) + 1000, 0, waitingRequests));
        assertEquals("The next one", List.of(), stream.getReadChunks());

        // A request is over before the same thread answers another one
        for (int chunk = 2; chunk < 11; chunk++) {
            assertEquals(0, stream.awaitBytes(getChunkStart(chunk) + 1000, 0, waitingRequests));
            assertEquals(List.of(chunk), stream.getReadChunks());
        }
        // Only with the end of the one before it, the start of a chunk can be decrypted
        assertEquals(0, stream.awaitBytes(getChunkStart(6), 0, waitingRequests));
        assertEquals(List.of(5), stream.getReadChunks());
        video.putBack(5);
        assertEquals(List.of(6), stream.getReadChunks());
        assertEquals(List.of(6), manager.getReadChunks(video.signature58));
        assertEquals(List.of(), manager.getReadChunks("another"));

        // It moves on with what is there
        video.putBack(6);
        assertReads(stream, getChunkStart(6), getChunkStart(7));
        assertEquals(0, stream.awaitBytes(getChunkStart(7), 0, waitingRequests));
        assertEquals(List.of(7), stream.getReadChunks());

        // Another one reads at the front. The latest comes first
        Future<Long> front = executor.submit(() -> stream.awaitBytes(getChunkStart(1), 30_000, waitingRequests));
        awaitWaiting(waitingRequests, 1);
        assertEquals(List.of(1, 7), stream.getReadChunks());
        assertEquals(0, stream.awaitBytes(getChunkStart(8), 0, waitingRequests));
        assertEquals("The front has waited since before that", List.of(7, 1), stream.getReadChunks());

        // The first one has left
        Thread.sleep(2100);
        assertEquals(List.of(), stream.getReadChunks());
        video.putBack(1);
        assertTrue(front.get(5, TimeUnit.SECONDS) > 0);

        assertEquals(0, stream.awaitBytes(getChunkStart(8), 0, waitingRequests));
        manager.cancel(video.signature58);
        assertEquals(List.of(), stream.getReadChunks());
    }

    @Test
    public void testManyJumpsAndAnotherPlayer() throws Exception {
        content = PublishedVideo.createMp4(30_000_000, 1000, true);
        PublishedVideo video = PublishedVideo.publishStored("alice", "alice", "clip", content);
        video.putBackMetadata();
        video.putBack(0);
        video.putBack(video.getChunkCount() - 1);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));

        // Core can't see that a player doesn't wait for the earlier ones any more
        Future<Long> other = executor.submit(() -> stream.awaitBytes(getChunkStart(3) + 1000, 30_000, waitingRequests));
        awaitWaiting(waitingRequests, 1);
        List<Integer> expected = new ArrayList<>(List.of(3));
        List<Future<Long>> jumps = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            int chunk = 5 * i;
            jumps.add(executor.submit(() -> stream.awaitBytes(getChunkStart(chunk) + 1000, 30_000, waitingRequests)));
            awaitWaiting(waitingRequests, 1 + i);
            expected.add(0, chunk);
        }
        Thread.sleep(2100);
        assertEquals("Those that wait stay, however long", expected, stream.getReadChunks());

        // The other one goes on with its next chunk, and is the latest then
        video.putBack(3);
        assertEquals(getChunkStart(4) - getChunkStart(3) - 1000, (long) other.get(5, TimeUnit.SECONDS));
        assertEquals(0, stream.awaitBytes(getChunkStart(4), 0, waitingRequests));
        assertEquals(4, (int) stream.getReadChunks().get(0));
        video.putBack(4);
        assertReads(stream, getChunkStart(4), getChunkStart(5));
        assertEquals("Also while it has something to read, or the others would take its place", 4, (int) stream.getReadChunks().get(0));

        // Once their chunks came, they are gone too
        for (int i = 1; i <= 10; i++) {
            video.putBack(5 * i);
            assertTrue(jumps.get(i - 1).get(5, TimeUnit.SECONDS) > 0);
        }
        Thread.sleep(2100);
        assertEquals(List.of(), stream.getReadChunks());
    }

    @Test
    public void testRequestForTheIndexIsNoJump() throws Exception {
        // It has its own place in the order, after the first chunks
        content = PublishedVideo.createMp4WithIndexAtEnd(6_000_000, 1_500_000);
        PublishedVideo video = PublishedVideo.publishStored("alice", "alice", "end", content);
        int last = video.getChunkCount() - 1;
        video.putBackMetadata();
        video.putBack(last);
        video.putBack(0);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "end");
        assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));
        int indexStart = 4_500_000;
        assertEquals(0, stream.awaitBytes(indexStart, 0, waitingRequests));
        assertEquals(List.of(), stream.getReadChunks());
        assertEquals(4, stream.getWantedEndChunkCount());

        // Its first part is enough to go on
        video.putBack(last - 3);
        assertReads(stream, indexStart, getChunkStart(last - 2));
        assertEquals(0, stream.awaitBytes(getChunkStart(last - 2), 150, waitingRequests));
        // And that is the start of a jump
        assertEquals(0, stream.awaitBytes(getChunkStart(5) + 1000, 0, waitingRequests));
        assertEquals(List.of(5), stream.getReadChunks());
    }

    @Test
    public void testPlayersEverywhereWhileChunksArrive() throws Exception {
        content = PublishedVideo.createMp4(20_000_000, 1000, true);
        for (int round = 0; round < 3; round++) {
            PublishedVideo video = PublishedVideo.publishStored("alice", "alice", "clip" + round, content);
            ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip" + round);
            List<Future<Integer>> players = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                Random random = new Random(100 * round + i);
                players.add(executor.submit(() -> {
                    while (!stream.awaitOpen(1000, 1000, waitingRequests)) {
                        assertEquals(State.OPENING, stream.getState());
                    }
                    int read = 0;
                    try (SeekableByteChannel channel = stream.open()) {
                        for (int jump = 0; jump < 12; jump++) {
                            int position = random.nextInt(content.length);
                            int end = Math.min(content.length, position + random.nextInt(3_000_000));
                            while (position < end) {
                                int available = (int) Math.min(stream.awaitBytes(position, 10_000, waitingRequests), end - position);
                                assertTrue(position + ": " + available + ", " + stream.getState(), available > 0);
                                assertSameBytes(Arrays.copyOfRange(content, position, position + available), read(channel, position, available));
                                position += available;
                                read += available;
                            }
                        }
                    }
                    return read;
                }));
            }
            video.putBackMetadata();
            List<Integer> order = IntStream.range(0, video.getChunkCount()).boxed().collect(Collectors.toList());
            Collections.shuffle(order, new Random(round));
            for (int index : order) {
                video.putBack(index);
                Thread.sleep(10);
            }
            // The build may take it at any time
            Path output = manager.takeOutput(video.transactionData.getSignature());
            assertSameBytes(content, Files.readAllBytes(output.resolve(PublishedVideo.FILENAME)));
            for (Future<Integer> player : players) {
                assertTrue(player.get(30, TimeUnit.SECONDS) > 0);
            }
            assertEquals(State.TAKEN, stream.getState());
            assertEquals(List.of(), stream.getReadChunks());
        }
    }

    @Test
    public void testIndexThatCannotBeReadAlone() throws Exception {
        byte[] content = createMp4OfLetters(5_000_000, 600_000);
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "end", content);
        int count = video.getChunkCount();
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "end");
        video.putBackAll();
        Files.delete(video.getChunkPath(count - 3));
        assertFalse(stream.canStart());
        assertFalse(stream.canStart());
        assertEquals("What the end of the zip is good for isn't known yet", 4, stream.getWantedEndChunkCount());

        video.putBack(count - 3);
        for (int i = 0; i < 5 && !stream.canStart(); i++) {
            assertEquals(0, stream.getWantedEndChunkCount());
        }
        assertTrue(stream.canStart());
        assertEquals(content.length, stream.awaitBytes(0, 0, waitingRequests));
        assertSameBytes(content, readAll(stream, waitingRequests));
    }

    @Test
    public void testProgressIfAllIsNeeded() throws Exception {
        byte[] content = createMp4OfLetters(6_000_000, 100_000);
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "end", content);
        int count = video.getChunkCount();
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "end");
        video.putBackMetadata();
        for (int i : new int[] {0, 1, count - 3, count - 2, count - 1}) {
            video.putBack(i);
        }
        assertFalse(stream.canStart());
        assertFalse(stream.canStart());
        assertArrayEquals(new int[] {5, count}, stream.getStartChunkCounts());
    }

    /** One that gets smaller everywhere, so that no block in the zip can be found without those before it. */
    private static byte[] createMp4OfLetters(int size, int indexLength) {
        byte[] content = PublishedVideo.createMp4(size, indexLength, false);
        for (int i = 32; i < size; i++) {
            if (i < size - indexLength || i >= size - indexLength + 8) {
                content[i] = (byte) ('a' + (content[i] & 15));
            }
        }
        return content;
    }

    @Test
    public void testIndexThatStartsInTheFirstChunk() throws Exception {
        content = PublishedVideo.createMp4WithIndexAtEnd(1_600_000, 1_500_000);
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "end", content);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "end");
        video.putBackAll();
        Files.delete(video.getChunkPath(1));
        assertFalse(stream.canStart());
        // It must stay what is checked in the end
        assertEquals(0, stream.awaitBytes(content.length - 1, 0, waitingRequests));
        video.putBack(1);
        assertTrue(stream.canStart());
        assertSameBytes(content, readAll(stream, waitingRequests));
    }

    @Test
    public void testChunkThatUnpacksToALot() throws Exception {
        // The last 70 MiB are in one chunk
        byte[] content = Arrays.copyOf(PublishedVideo.createMp4(10_600_000, 1000, true), 84_000_000);
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", content);
        video.putBackAll();
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        long position = 0;
        long length;
        while ((length = stream.awaitBytes(position, 5000, waitingRequests)) > 0) {
            position += length;
        }
        assertEquals(State.ENDED, stream.getState());
        assertTrue(position + " bytes", position <= 10_600_000);
    }

    private static byte[] read(SeekableByteChannel channel, int position, int length) throws Exception {
        ByteBuffer buffer = ByteBuffer.allocate(length);
        channel.position(position);
        while (buffer.hasRemaining()) {
            assertTrue(channel.read(buffer) > 0);
        }
        return buffer.array();
    }

    @Test
    public void testRequestForTheIndexAtTheEnd() throws Exception {
        // A player that didn't ask for the status
        content = PublishedVideo.createMp4WithIndexAtEnd(6_000_000, 1_200_000);
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "end", content);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "end");
        Future<Long> index = executor.submit(() -> {
            while (!stream.awaitOpen(1000, 1000, waitingRequests)) {
                Thread.sleep(5);
            }
            return stream.awaitBytes(4_800_000, 10_000, waitingRequests);
        });
        video.putBackMetadata();
        video.putBack(video.getChunkCount() - 1);
        video.putBack(0);
        Thread.sleep(300);
        assertFalse(index.isDone());
        video.putBack(video.getChunkCount() - 2);
        video.putBack(video.getChunkCount() - 3);
        assertEquals(1_200_000, (long) index.get(5, TimeUnit.SECONDS));
        assertEquals(0, stream.awaitBytes(1_000_000, 0, waitingRequests));
    }

    @Test
    public void testWhichOneIsAwaited() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", content);
        PublishedVideo other = PublishedVideo.publish("alice", "alice", "other", PublishedVideo.createMp4(SIZE, 1000, true));
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertFalse(stream.isAwaited());
        assertEquals(Integer.MAX_VALUE, manager.getMaxRequestsPerPeer(other.signature58));

        // To start, or to go on
        for (Callable<Object> request : List.<Callable<Object>>of(stream::canStart, () -> stream.awaitBytes(0, 100, waitingRequests))) {
            request.call();
            assertTrue(stream.isAwaited());
            assertEquals(1, manager.getMaxRequestsPerPeer(other.signature58));
            assertEquals(Integer.MAX_VALUE, manager.getMaxRequestsPerPeer(video.signature58));
            letTimePass(stream, "lastAwaited", 5);
            assertFalse(stream.isAwaited());
        }

        // Both are
        ArbitraryDataStream otherStream = manager.getOrStart(Service.VIDEO, "alice", "other");
        assertFalse(stream.canStart());
        assertFalse(otherStream.canStart());
        assertEquals(Integer.MAX_VALUE, manager.getMaxRequestsPerPeer(video.signature58));
        assertEquals(Integer.MAX_VALUE, manager.getMaxRequestsPerPeer(other.signature58));

        // A page that is left open only asks for the status
        NTP.setFixedOffset(Settings.getInstance().getTestNtpOffset() + 5 * 60_000);
        assertFalse(stream.canStart());
        assertFalse(stream.isAwaited());
        manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertTrue(stream.isAwaited());

        // It plays
        letTimePass(stream, "lastAwaited", 5);
        video.putBackAll();
        assertTrue(stream.canStart());
        assertSameBytes(content, readAll(stream, waitingRequests));
        assertFalse(stream.isAwaited());
    }

    @Test
    public void testDownloadGoesOnSlowerWithoutItsPlayer() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", content);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertFalse(stream.canStart());
        letTimePass(stream, "lastAwaited", 60);
        letTimePass(stream, "lastUsed", 14);
        assertEquals(Integer.MAX_VALUE, manager.getMaxRequestsPerPeer(video.signature58));
        letTimePass(stream, "lastUsed", 16);
        assertEquals(4, manager.getMaxRequestsPerPeer(video.signature58));
        assertEquals("Nobody played it here", Integer.MAX_VALUE, manager.getMaxRequestsPerPeer("another"));

        // Somebody comes back
        assertFalse(stream.canStart());
        assertEquals(Integer.MAX_VALUE, manager.getMaxRequestsPerPeer(video.signature58));
    }

    @Test
    public void testAllIsNeeded() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "fragments", PublishedVideo.createFragmentedMp4(3_000_000));
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "fragments");
        video.putBackMetadata();
        for (int i : new int[] {5, 0, 1, 3}) {
            video.putBack(i);
        }
        assertFalse(stream.canStart());
        assertEquals(0, stream.getWantedEndChunkCount());
        assertArrayEquals(new int[] {4, 6}, stream.getStartChunkCounts());
    }

    @Test
    public void testStatusDoesNotDecodeForLong() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "fragments", PublishedVideo.createFragmentedMp4(3_000_000));
        video.putBackAll();
        Files.delete(video.getChunkPath(1));
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "fragments");
        assertFalse(stream.canStart());
        changeOutput(stream, () -> {
            Thread.sleep(600);
            return null;
        });
        video.putBack(1);

        assertFalse(stream.canStart());
        long available = stream.awaitBytes(0, 0, waitingRequests);
        assertTrue(available > ArbitraryDataFile.CHUNK_SIZE && available < stream.getSize());
        // The next ones go on
        for (int i = 0; i < 5 && !stream.canStart(); i++) {
            assertTrue(stream.awaitBytes(0, 0, waitingRequests) > available);
        }
        assertEquals(stream.getSize(), stream.awaitBytes(0, 0, waitingRequests));
    }

    @Test
    public void testStatusSeesWhatOthersDecode() throws Exception {
        content = PublishedVideo.createFragmentedMp4(SIZE);
        PublishedVideo.publish("alice", "alice", "fragments", content).putBackAll();
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "fragments");
        ReentrantLock lock = (ReentrantLock) FieldUtils.readField(stream, "lock", true);
        lock.lock();
        Future<Boolean> canStart;
        try {
            canStart = executor.submit(stream::canStart);
            while (!lock.hasQueuedThreads()) {
                Thread.sleep(5);
            }
            assertSameBytes(content, readAll(stream, waitingRequests));
        } finally {
            lock.unlock();
        }
        assertTrue(canStart.get(5, TimeUnit.SECONDS));
    }

    @Test
    public void testOutOfMemoryEndsTheStream() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", content);
        video.putBackAll();
        Files.delete(video.getChunkPath(1));
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        long available = stream.awaitBytes(0, 5000, waitingRequests);
        changeOutput(stream, () -> {
            throw new OutOfMemoryError("Test");
        });
        video.putBack(1);

        try {
            stream.awaitBytes(available, 5000, waitingRequests);
            fail("The error should be passed on");
        } catch (OutOfMemoryError e) {
            // Half of the chunk is decoded already, so the next request would get wrong bytes
            assertEquals(State.ENDED, stream.getState());
        }
    }

    /** Runs this once in each chunk from now on, before anything is written. */
    private static void changeOutput(ArbitraryDataStream stream, Callable<?> action) throws Exception {
        OutputStream output = (OutputStream) FieldUtils.readField(stream, "output", true);
        AtomicLong lastChunk = new AtomicLong(-1);
        FieldUtils.writeField(stream, "output", new FilterOutputStream(output) {
            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                try {
                    int chunk = (Integer) FieldUtils.readField(stream, "nextChunk", true);
                    if (lastChunk.getAndSet(chunk) != chunk) {
                        action.call();
                    }
                } catch (Exception e) {
                    throw new IOException(e);
                }
                out.write(bytes, offset, length);
            }
        }, true);
    }

    @Test
    public void testMissingChunksAreSearched() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", content);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertEquals(0, countSearches(video));

        stream.awaitOpen(0, 0, waitingRequests);
        assertEquals(1, countSearches(video));
        assertFalse(createReader("clip").isBuilding());

        // It is too early to search again. The build can ask peers directly
        NTP.setFixedOffset(Settings.getInstance().getTestNtpOffset() + 1000);
        letTimePass(stream);
        stream.awaitOpen(0, 0, waitingRequests);
        assertFalse(createReader("clip").isBuilding());
        letTimePass(stream);
        stream.awaitOpen(50, 50, waitingRequests);
        assertFalse("Only once a second", createReader("clip").isBuilding());
        letTimePass(stream);
        stream.awaitBytes(0, 50, waitingRequests);
        assertTrue(createReader("clip").isBuilding());

        ArbitraryDataBuildManager.getInstance().arbitraryDataBuildQueue.clear();
        letTimePass(stream);
        stream.awaitBytes(0, 50, waitingRequests);
        assertFalse("Only every 15 seconds", createReader("clip").isBuilding());

        NTP.setFixedOffset(Settings.getInstance().getTestNtpOffset() + 16_000);
        letTimePass(stream);
        stream.awaitBytes(0, 50, waitingRequests);
        assertEquals(2, countSearches(video));
    }

    @Test
    public void testStatusRepeatsASearchThatNobodyAnswered() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", content);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertFalse(stream.canStart());
        assertEquals("The build searches first", 0, countSentSearches(video));
        stream.awaitOpen(0, 0, waitingRequests);
        assertEquals(1, countSentSearches(video));

        assertEquals("Too early", 1, countSentSearchesAfterStatusRequest(stream, video, 14_000));
        assertEquals(2, countSentSearchesAfterStatusRequest(stream, video, 16_000));
        assertEquals(2, countSentSearchesAfterStatusRequest(stream, video, 30_000));
        assertEquals(3, countSentSearchesAfterStatusRequest(stream, video, 32_000));

        // Also if only the metadata is there: a node often has it already
        video.putBackMetadata();
        assertEquals(4, countSentSearchesAfterStatusRequest(stream, video, 48_000));
        assertEquals("Too early", 4, countSentSearchesAfterStatusRequest(stream, video, 62_000));

        // And if some of the chunks are there, as after a restart
        video.putBack(0);
        assertEquals(5, countSentSearchesAfterStatusRequest(stream, video, 64_000));
        video.putBack(video.getChunkCount() - 1);
        stream.getWantedEndChunkCount(); // Opens it
        assertEquals(ArbitraryDataStream.State.RUNNING, stream.getState());
        assertEquals(6, countSentSearchesAfterStatusRequest(stream, video, 80_000));

        // Not while it is being downloaded: then the download searches when it gets stuck
        ArbitraryDataFileRequestThread requestThread = ArbitraryDataFileRequestThread.getInstance();
        addBatch(requestThread, video);
        try {
            assertEquals(6, countSentSearchesAfterStatusRequest(stream, video, 96_000));
        } finally {
            getBatches(requestThread).remove(video.signature58);
        }
        assertEquals(7, countSentSearchesAfterStatusRequest(stream, video, 96_000));
        assertFalse(createReader("clip").isBuilding());
    }

    @Test
    public void testStatusRequestsDontUseUpTheSearches() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", content);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        stream.awaitOpen(0, 0, waitingRequests);

        // A page that stays open for 45 minutes, while nobody has the data
        long time = 0;
        while (time < 4 * 60_000) {
            countSentSearchesAfterStatusRequest(stream, video, time += 5_000);
        }
        int sent = countSentSearches(video);
        assertTrue("Sent " + sent, sent >= 10 && sent <= 17);
        while (time < 45 * 60_000) {
            assertEquals(sent, countSentSearchesAfterStatusRequest(stream, video, time += 5_000));
        }
        assertEquals("Only the first one is counted", 1, countSearches(video));

        // Then somebody asks for the data again
        stream.awaitOpen(0, 0, waitingRequests);
        assertEquals(2, countSearches(video));
        assertEquals(sent + 2, countSentSearchesAfterStatusRequest(stream, video, time + 16_000));
    }

    @Test
    public void testStatusSearchesIfTheBuildDoesnt() throws Exception {
        // It waits in the queue for up to a minute, and is dropped then
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", content);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertEquals(0, countSentSearchesAfterStatusRequest(stream, video, 14_000));
        assertEquals(1, countSentSearchesAfterStatusRequest(stream, video, 16_000));
        assertEquals(1, countSearches(video));
        assertEquals(2, countSentSearchesAfterStatusRequest(stream, video, 32_000));
        assertEquals("Only the first one is counted", 1, countSearches(video));

        // Once each time that somebody asks for the data
        int sent = countSentSearchesAfterStatusRequest(stream, video, 45 * 60_000);
        assertEquals(2, sent);
        assertSame(stream, manager.getOrStart(Service.VIDEO, "alice", "clip"));
        assertEquals(sent, countSentSearchesAfterStatusRequest(stream, video, 45 * 60_000 + 14_000));
        assertEquals(sent + 1, countSentSearchesAfterStatusRequest(stream, video, 45 * 60_000 + 16_000));
        assertEquals(2, countSearches(video));
    }

    private static int countSentSearchesAfterStatusRequest(ArbitraryDataStream stream, PublishedVideo video, long time) throws Exception {
        NTP.setFixedOffset(Settings.getInstance().getTestNtpOffset() + time);
        letTimePass(stream);
        assertFalse(stream.canStart());
        return countSentSearches(video);
    }

    /** All that were sent, countSearches() only knows those that Core's limits count. */
    private static int countSentSearches(PublishedVideo video) {
        return (int) ArbitraryDataFileListManager.getInstance().arbitraryDataFileListRequests.values().stream()
                .filter(request -> video.signature58.equals(request.getA()))
                .count();
    }

    @Test
    public void testBuildStartsWhenAllChunksAreThere() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", content);
        video.putBackAll();
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertFalse(createReader("clip").isBuilding());

        // Somebody is building it already. A second build would fail, and could not be tried again for 5 minutes
        Map<String, Long> inProgress = (Map<String, Long>) FieldUtils.readStaticField(ArbitraryDataReader.class, "inProgress", true);
        String key = new ArbitraryDataBuildQueueItem("alice", ResourceIdType.NAME, Service.VIDEO, "clip").getUniqueKey();
        inProgress.put(key, NTP.getTime());
        try {
            assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));
            assertFalse(createReader("clip").isBuilding());
        } finally {
            inProgress.remove(key);
        }

        letTimePass(stream);
        assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));
        assertTrue(createReader("clip").isBuilding());
        assertEquals(0, countSearches(video));

        // There may be no other request after the one that gets the last bytes
        ArbitraryDataBuildManager.getInstance().arbitraryDataBuildQueue.clear();
        manager.cleanup(System.currentTimeMillis());
        assertFalse("Not complete yet", createReader("clip").isBuilding());
        assertSameBytes(content, readAll(stream, waitingRequests));
        manager.cleanup(System.currentTimeMillis());
        assertTrue(createReader("clip").isBuilding());
    }

    @Test
    public void testNothingHappensWithoutRequests() throws Exception {
        content = PublishedVideo.createMp4(3_000_000, 1000, true);
        testNothingHappensWithoutRequests("deflated", PublishedVideo.publish("alice", "alice", "deflated", content));
        testNothingHappensWithoutRequests("stored", PublishedVideo.publishStored("alice", "alice", "stored", content));
    }

    private void testNothingHappensWithoutRequests(String identifier, PublishedVideo video) throws Exception {
        video.putBackAll();
        Files.delete(video.getChunkPath(4));
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", identifier);
        assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));
        assertTrue(stream.awaitBytes(1_000_000, 5000, waitingRequests) > 0);
        Path file = getFile(stream);
        long size = Files.size(file);

        video.putBack(4);
        long now = System.currentTimeMillis();
        manager.cleanup(now + 9 * MINUTE);
        assertEquals(size, Files.size(file));
        assertEquals(State.RUNNING, stream.getState());
        assertFalse(identifier, createReader(identifier).isBuilding());
        assertFalse(createReader(identifier).isCachedDataAvailable());

        manager.cleanup(now + 11 * MINUTE);
        assertEquals(State.ENDED, stream.getState());
        assertEquals(0, countStreamFolders());
        assertNull(manager.getRunning(Service.VIDEO, "alice", identifier));

        // The chunks are still there
        ArbitraryDataStream newStream = manager.getOrStart(Service.VIDEO, "alice", identifier);
        assertSameBytes(content, readAll(newStream, waitingRequests));
        assertFalse("The old stream must not delete it", getFile(newStream).equals(file));
    }

    @Test
    public void testStreamStaysWhileItIsUsed() throws Exception {
        PublishedVideo.publish("alice", "alice", "clip", content);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        letTimePass(stream, "lastUsed", 3600);
        stream.awaitBytes(0, 0, waitingRequests);
        manager.cleanup(System.currentTimeMillis());
        assertSame(stream, manager.getRunning(Service.VIDEO, "alice", "clip"));

        letTimePass(stream, "lastUsed", 3600);
        stream.canStart();
        manager.cleanup(System.currentTimeMillis());
        assertSame(stream, manager.getRunning(Service.VIDEO, "alice", "clip"));
    }

    @Test
    public void testCancelledDownloadIsNotSearchedAgain() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", content);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        stream.awaitOpen(0, 0, waitingRequests);
        assertEquals(1, countSearches(video));

        ArbitraryDataFileRequestThread.getInstance().cancelDownload(video.signature58);
        assertEquals(State.CANCELLED, stream.getState());
        NTP.setFixedOffset(Settings.getInstance().getTestNtpOffset() + 16_000);
        letTimePass(stream);
        letTimePass(stream, "lastChecked", 11);
        assertSame(stream, manager.getOrStart(Service.VIDEO, "alice", "clip"));
        assertFalse(stream.awaitOpen(200, 200, waitingRequests));
        assertEquals(-1, stream.awaitBytes(0, 200, waitingRequests));
        assertFalse(stream.canStart());
        assertEquals(1, countSearches(video));
        assertFalse(createReader("clip").isBuilding());

        // It can be watched again after a while
        long now = System.currentTimeMillis();
        manager.cleanup(now + 29_000);
        assertSame(stream, manager.getRunning(Service.VIDEO, "alice", "clip"));
        manager.cleanup(now + 32_000);
        assertNotSame(stream, manager.getOrStart(Service.VIDEO, "alice", "clip"));
    }

    @Test
    public void testEndedStreamAnswersAndHoldsNothing() throws Exception {
        PublishedVideo.publish("bob", "bob", "clip", content).putBackAll();
        List<StreamAction> waysToEnd = List.of(
                (stream, video) -> manager.cancel(video.signature58),
                (stream, video) -> manager.cleanup(System.currentTimeMillis() + 11 * MINUTE),
                (stream, video) -> {
                    PublishedVideo.publish("alice", "alice", "clip", content);
                    letTimePass(stream, "lastChecked", 11);
                    manager.getOrStart(Service.VIDEO, "alice", "clip");
                },
                // The wrong chunk can't be decoded
                (stream, video) -> FieldUtils.writeField(stream, "nextChunk", 2, true));
        for (StreamAction wayToEnd : waysToEnd) {
            PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", content);
            video.putBackAll();
            Files.delete(video.getChunkPath(1));
            ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
            assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));
            long available = stream.awaitBytes(0, 0, waitingRequests);
            List<Future<Long>> requests = submit(5, () -> stream.awaitBytes(available, 20_000, waitingRequests));
            awaitWaiting(waitingRequests, 5);

            wayToEnd.run(stream, video);
            for (Future<Long> request : requests) {
                assertEquals(-1L, (long) request.get(3, TimeUnit.SECONDS));
            }
            assertEquals(-1L, stream.awaitBytes(0, 0, waitingRequests));
            for (String field : List.of("chunks", "decoder", "completeHash", "output")) {
                assertNull(field, FieldUtils.readField(stream, field, true));
            }
            assertFalse(Files.exists(getFile(stream)));
            manager.cleanup(System.currentTimeMillis() + 11 * MINUTE);
            assertEquals(0, countStreamFolders());
        }
    }

    /** Nobody waits for a lock while holding another one, so they can't lock each other out. */
    @Test
    public void testLocksAreIndependent() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", content);
        PublishedVideo.publish("alice", "alice", "other", content);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        ArbitraryDataStream otherStream = manager.getOrStart(Service.VIDEO, "alice", "other");
        ArbitraryDataFileRequestThread requestThread = ArbitraryDataFileRequestThread.getInstance();
        Object batch = addBatch(requestThread, video);

        // Streams need neither the manager nor the batch, not even to search
        List<Future<Boolean>> requests;
        synchronized (manager) {
            synchronized (batch) {
                requests = submit(3, () -> stream.awaitOpen(20_000, 20_000, waitingRequests));
                awaitWaiting(waitingRequests, 3);
                assertEquals(1, countSearches(video));
                assertFalse(executor.submit(stream::canStart).get(5, TimeUnit.SECONDS));
            }
        }

        // The manager doesn't wait for a stream while others need the manager
        Lock lock = (Lock) FieldUtils.readField(stream, "lock", true);
        lock.lock();
        Future<?> cancel;
        try {
            letTimePass(stream, "lastUsed", 3600);
            executor.submit(() -> manager.cleanup(System.currentTimeMillis())).get(5, TimeUnit.SECONDS);
            assertSame(stream, manager.getRunning(Service.VIDEO, "alice", "clip"));
            cancel = executor.submit(() -> requestThread.cancelDownload(video.signature58));
            executor.submit(() -> manager.takeOutput(video.transactionData.getSignature()));
            Thread.sleep(200);
            assertFalse(cancel.isDone());
            assertTrue("The stream has to end first, or it searches again", getBatches(requestThread).containsKey(video.signature58));
            assertSame(otherStream, executor.submit(() -> manager.getOrStart(Service.VIDEO, "alice", "other")).get(5, TimeUnit.SECONDS));
            // And who waits for the stream doesn't hold the batch
            executor.submit(() -> {
                synchronized (batch) {
                    return true;
                }
            }).get(5, TimeUnit.SECONDS);
        } finally {
            lock.unlock();
        }
        cancel.get(5, TimeUnit.SECONDS);
        for (Future<Boolean> request : requests) {
            assertFalse(request.get(5, TimeUnit.SECONDS));
        }
    }

    private interface StreamAction {
        void run(ArbitraryDataStream stream, PublishedVideo video) throws Exception;
    }

    private <T> List<Future<T>> submit(int count, Callable<T> request) {
        List<Future<T>> requests = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            requests.add(executor.submit(request));
        }
        return requests;
    }

    @Test
    public void testStatusSaysDownloadingAsLongAsChunksArrive() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", content);
        video.putBackMetadata();
        video.putBack(0);
        Map<String, Object> requests = (Map<String, Object>) FieldUtils.readField(ArbitraryDataFileListManager.getInstance(),
                "arbitraryDataSignatureRequests", true);
        requests.put(video.signature58, new Triple<>(1, 0, NTP.getTime() - 31 * 1000L));
        assertEquals("The search is over", Status.MISSING_DATA, getStatus());

        ArbitraryDataFileRequestThread requestThread = ArbitraryDataFileRequestThread.getInstance();
        Object batch = addBatch(requestThread, video);
        try {
            assertEquals(Status.DOWNLOADING, getStatus());
            FieldUtils.writeField(batch, "lastReceivedTime", NTP.getTime() - 31 * 1000L, true);
            assertEquals("Nothing arrives any more", Status.MISSING_DATA, getStatus());
            requestThread.onChunkReceived(video.signature58, "chunk", mock(Peer.class));
            assertEquals(Status.DOWNLOADING, getStatus());
        } finally {
            getBatches(requestThread).remove(video.signature58);
            requests.remove(video.signature58);
        }
    }

    private static Status getStatus() throws Exception {
        try (Repository repository = RepositoryManager.getRepository()) {
            return new ArbitraryDataResource("alice", ResourceIdType.NAME, Service.VIDEO, "clip").getStatus(repository).getStatus();
        }
    }

    private static ArbitraryDataReader createReader(String identifier) throws Exception {
        return new ArbitraryDataReader("alice", ResourceIdType.NAME, Service.VIDEO, identifier);
    }

    private static boolean isStreamable(ArbitraryTransactionData transactionData) throws Exception {
        java.lang.reflect.Method isStreamable = ArbitraryDataStreamManager.class
                .getDeclaredMethod("isStreamable", ArbitraryTransactionData.class);
        isStreamable.setAccessible(true);
        return (Boolean) isStreamable.invoke(null, transactionData);
    }

    private static int countSearches(PublishedVideo video) throws Exception {
        Map<?, ?> requests = (Map<?, ?>) FieldUtils.readField(ArbitraryDataFileListManager.getInstance(),
                "arbitraryDataSignatureRequests", true);
        Triple<?, ?, ?> request = (Triple<?, ?, ?>) requests.get(video.signature58);
        return request != null ? (Integer) request.getA() : 0;
    }

    private static Path getFile(ArbitraryDataStream stream) throws Exception {
        return (Path) FieldUtils.readField(stream, "file", true);
    }

    private static String signature58(ArbitraryDataStream stream) throws Exception {
        return (String) FieldUtils.readField(stream, "signature58", true);
    }

    private static void letTimePass(ArbitraryDataStream stream, String field, int seconds) throws Exception {
        FieldUtils.writeField(stream, field, System.currentTimeMillis() - seconds * 1000L, true);
    }

    /** So that it looks after its download again at the next request. */
    private static void letTimePass(ArbitraryDataStream stream) throws Exception {
        FieldUtils.writeField(stream, "nextDownloadCheck", System.nanoTime(), true);
    }

    private static void changeUsableSpace(ArbitraryDataStream stream, AtomicLong usableSpace) throws Exception {
        File realFolder = ((Path) FieldUtils.readField(stream, "folder", true)).toFile();
        Path streamFolder = mock(Path.class);
        when(streamFolder.toFile()).thenReturn(new File(realFolder.getPath()) {
            @Override
            public long getUsableSpace() {
                return usableSpace.get();
            }
        });
        FieldUtils.writeField(stream, "folder", streamFolder, true);
    }

    private static Map<String, Object> getBatches(ArbitraryDataFileRequestThread requestThread) throws Exception {
        return (Map<String, Object>) FieldUtils.readField(requestThread, "signatureBatches", true);
    }

    private static Object addBatch(ArbitraryDataFileRequestThread requestThread, PublishedVideo video) throws Exception {
        Class<?> batchClass = Class.forName(ArbitraryDataFileRequestThread.class.getName() + "$SignatureBatch");
        Constructor<?> constructor = batchClass.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        Object batch = constructor.newInstance(video.signature58, NTP.getTime());
        getBatches(requestThread).put(video.signature58, batch);
        return batch;
    }

}
