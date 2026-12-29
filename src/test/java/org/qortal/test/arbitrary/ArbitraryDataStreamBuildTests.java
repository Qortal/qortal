package org.qortal.test.arbitrary;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.reflect.FieldUtils;
import org.junit.Before;
import org.junit.Test;
import org.qortal.arbitrary.ArbitraryDataFile;
import org.qortal.arbitrary.ArbitraryDataFile.ResourceIdType;
import org.qortal.arbitrary.ArbitraryDataReader;
import org.qortal.arbitrary.ArbitraryDataResource;
import org.qortal.arbitrary.exception.MissingDataException;
import org.qortal.arbitrary.misc.Service;
import org.qortal.controller.arbitrary.ArbitraryDataBuildManager;
import org.qortal.controller.arbitrary.ArbitraryDataBuilderThread;
import org.qortal.controller.arbitrary.ArbitraryDataStream;
import org.qortal.controller.arbitrary.ArbitraryDataStream.State;
import org.qortal.controller.arbitrary.WaitingRequests;
import org.qortal.data.arbitrary.ArbitraryResourceStatus.Status;
import org.qortal.test.common.PublishedVideo;
import org.qortal.test.common.StreamingCommon;
import org.qortal.utils.ArbitraryTransactionUtils;

import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ArbitraryDataStreamBuildTests extends StreamingCommon {

    private static final int SIZE = 1_300_000; // 3 chunks

    private final WaitingRequests waitingRequests = new WaitingRequests(100);
    private byte[] content;
    private PublishedVideo video;

    @Before
    public void publish() throws Exception {
        publish(SIZE);
    }

    private void publish(int size) throws Exception {
        content = PublishedVideo.createMp4(size, 1000, true);
        video = PublishedVideo.publish("alice", "alice", "clip", content);
    }

    @Test
    public void testBuildTakesTheStreamedFile() throws Exception {
        video.putBackAll();
        ArbitraryDataStream stream = getStream();
        assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));
        Object fileKey = fileKey(streamsPath.resolve(streamsPath.toFile().list()[0]).resolve("data").resolve(PublishedVideo.FILENAME));

        try (SeekableByteChannel channel = stream.open()) {
            assertSameBytes(content, build());
            assertEquals(fileKey, fileKey(getBuiltFile()));
            assertEquals(State.TAKEN, stream.getState());
            assertEquals(0, countStreamFolders());
            assertNull(manager.takeOutput(video.transactionData.getSignature()));

            // Requests that have opened the file go on. Others get the built one
            assertEquals(SIZE, stream.awaitBytes(0, 0, waitingRequests));
            assertTrue(stream.canStart());
            ByteBuffer buffer = ByteBuffer.allocate(SIZE);
            while (channel.read(buffer) > 0) {
                // Goes on until the end
            }
            assertSameBytes(content, buffer.array());
        }
        try {
            stream.open();
            fail("The file should have been moved");
        } catch (NoSuchFileException e) {
            // Expected
        }
        assertNull(getStream());

        // Forgetting the stream doesn't touch the built file
        manager.cancel(video.signature58);
        manager.cleanup(System.currentTimeMillis() + 11 * MINUTE);
        assertSameBytes(content, Files.readAllBytes(getBuiltFile()));
    }

    @Test
    public void testRequestsGoOnWhileTheBuildDecodesTheRest() throws Exception {
        publish(30_000_000);
        video.putBackAll();
        ArbitraryDataStream stream = getStream();
        long available = stream.awaitBytes(0, 5000, waitingRequests);

        Future<Integer> request = executor.submit(() -> {
            long position = available;
            int answers = 0;
            while (stream.getState() == State.RUNNING && position < content.length) {
                position += stream.awaitBytes(position, 5000, waitingRequests);
                answers++;
            }
            return answers;
        });
        Path output = manager.takeOutput(video.transactionData.getSignature());

        assertSameBytes(content, Files.readAllBytes(output.resolve(PublishedVideo.FILENAME)));
        int answers = request.get(5, TimeUnit.SECONDS);
        assertTrue("Only " + answers + " answers", answers > video.getChunkCount() / 4);
    }

    @Test
    public void testOneBuildWhileStatusIsPolled() throws Exception {
        publish(20_000_000);
        video.putBackMetadata();
        ArbitraryDataStream stream = getStream();
        stream.awaitOpen(0, 0, waitingRequests);
        executor.submit(new ArbitraryDataBuilderThread(false));
        executor.submit(new ArbitraryDataBuilderThread(false));
        Future<byte[]> player = executor.submit(() -> readAll(stream, waitingRequests));
        Future<List<Status>> statusPolling = executor.submit(() -> {
            List<Status> statuses = new ArrayList<>();
            do {
                statuses.add(ArbitraryTransactionUtils.getStatus(Service.VIDEO, "alice", "clip", true, false).getStatus());
                assertTrue(ArbitraryDataBuildManager.getInstance().arbitraryDataFailedBuilds.isEmpty());
                Path builtFile = getBuiltFile();
                if (Files.exists(builtFile)) {
                    assertEquals(content.length, Files.size(builtFile));
                }
                Thread.sleep(20);
            } while (statuses.get(statuses.size() - 1) != Status.READY);
            return statuses;
        });

        video.putBack(video.getChunkCount() - 1);
        video.putBack(0);
        assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));
        Object fileKey = fileKey((Path) FieldUtils.readField(stream, "file", true));
        for (int i = 1; i < video.getChunkCount() - 1; i++) {
            video.putBack(i);
            Thread.sleep(20);
        }
        assertSameBytes(content, player.get(15, TimeUnit.SECONDS));
        assertFalse(statusPolling.get(15, TimeUnit.SECONDS).contains(Status.BUILD_FAILED));

        // There was one build, and it took the file of the stream
        assertEquals(fileKey, fileKey(getBuiltFile()));
        assertEquals(State.TAKEN, stream.getState());
        assertSameBytes(content, Files.readAllBytes(getBuiltFile()));
    }

    @Test
    public void testStreamGoesOnIfChunksAreMissing() throws Exception {
        video.putBackAll();
        Files.delete(video.getChunkPath(1));
        ArbitraryDataStream stream = getStream();
        assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));

        long started = System.nanoTime();
        assertNull(manager.takeOutput(video.transactionData.getSignature()));
        assertTrue("The build shouldn't wait", System.nanoTime() - started < TimeUnit.SECONDS.toNanos(2));
        assertEquals(State.RUNNING, stream.getState());

        video.putBack(1);
        assertSameBytes(content, build());
        assertEquals(State.TAKEN, stream.getState());
    }

    @Test
    public void testDamagedChunkIsDeletedAlone() throws Exception {
        video.putBackAll();
        video.putBackHalf(1);
        Files.setLastModifiedTime(video.getChunkPath(1), FileTime.fromMillis(System.currentTimeMillis() - 4000));
        getStream();

        assertNull(manager.takeOutput(video.transactionData.getSignature()));
        assertFalse(Files.exists(video.getChunkPath(1)));
        assertTrue(Files.exists(video.getChunkPath(0)));
        assertTrue(Files.exists(video.getChunkPath(2)));

        video.putBack(1);
        assertSameBytes(content, build());
    }

    @Test
    public void testBuildWaitsForAChunkThatIsBeingWritten() throws Exception {
        video.putBackAll();
        video.putBackHalf(1);
        ArbitraryDataStream stream = getStream();
        Future<Path> output = executor.submit(() -> manager.takeOutput(video.transactionData.getSignature()));
        while (stream.awaitBytes(0, 1000, waitingRequests) == 0) {
            // The build has decoded the chunk before it soon
        }
        Thread.sleep(300);
        video.putBack(1);

        assertNotNull(output.get(5, TimeUnit.SECONDS));
    }

    @Test
    public void testBuildWorksWithoutAStream() throws Exception {
        changeSetting("qdnStreamingEnabled", false);
        video.putBackAll();
        assertNull(getStream());
        assertSameBytes(content, build());
        assertFalse(Files.exists(streamsPath));
    }

    @Test
    public void testStoredVideoIsBuilt() throws Exception {
        for (boolean isStreamed : new boolean[] {false, true}) {
            changeSetting("qdnStreamingEnabled", isStreamed);
            content = PublishedVideo.createMp4(SIZE, 1000, true);
            video = PublishedVideo.publishStored("alice", "alice", "clip", content);
            video.putBackAll();
            ArbitraryDataStream stream = getStream();
            assertEquals(isStreamed, stream != null && stream.awaitOpen(5000, 5000, waitingRequests));
            assertSameBytes(content, build());
            assertEquals(isStreamed, stream != null && stream.getState() == State.TAKEN);
        }
    }

    @Test
    public void testBuildWorksIfNobodyAskedTheStream() throws Exception {
        ArbitraryDataStream stream = getStream();
        video.putBackAll();
        assertSameBytes(content, build());
        assertEquals(State.TAKEN, stream.getState());
    }

    @Test
    public void testBuildWorksIfTheStreamIsCancelled() throws Exception {
        video.putBackAll();
        ArbitraryDataStream stream = getStream();
        assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));
        manager.cancel(video.signature58);
        assertSameBytes(content, build());
        assertEquals(State.CANCELLED, stream.getState());
    }

    @Test
    public void testBuildStopsIfTheVideoIsDeleted() throws Exception {
        video.putBackAll();
        video.putBackHalf(1);
        ArbitraryDataStream stream = getStream();
        Future<Path> output = executor.submit(() -> manager.takeOutput(video.transactionData.getSignature()));
        while ((Long) FieldUtils.readField(stream, "available", true) == 0) {
            Thread.sleep(10); // Until the build has decoded the chunk before it
        }
        manager.cancel(video.signature58);
        try {
            output.get(5, TimeUnit.SECONDS);
            fail("The normal build would download it again");
        } catch (ExecutionException e) {
            assertTrue(e.getCause() instanceof MissingDataException);
        }
    }

    @Test
    public void testNoChunkIsLostIfCoreStopsDuringTheBuild() throws Exception {
        video.putBackAll();
        video.putBackHalf(1);
        ArbitraryDataStream stream = getStream();
        Future<byte[]> build = executor.submit(ArbitraryDataStreamBuildTests::build);
        while ((Long) FieldUtils.readField(stream, "available", true) == 0) {
            Thread.sleep(10); // Until the build has decoded the chunk before it
        }
        manager.shutdown();
        try {
            build.get(5, TimeUnit.SECONDS);
            fail("The normal build deletes all chunks if one is damaged");
        } catch (ExecutionException e) {
            assertTrue(e.getCause() instanceof MissingDataException);
        }
        for (int i = 0; i < 3; i++) {
            assertTrue(Files.exists(video.getChunkPath(i)));
        }
        assertFalse(Files.exists(streamsPath.resolveSibling("TRANSACTION_DATA")));
        assertEquals(0, countStreamFolders());
    }

    @Test
    public void testBuildWorksIfTheStreamFails() throws Exception {
        video.putBackAll();
        ArbitraryDataStream stream = getStream();
        assertTrue(stream.awaitOpen(5000, 5000, waitingRequests));
        FieldUtils.writeField(stream, "nextChunk", 2, true); // The wrong one can't be decoded
        assertSameBytes(content, build());
        assertEquals(State.ENDED, stream.getState());
        assertEquals(0, countStreamFolders());
    }

    @Test
    public void testBuildWorksWithAnotherChunkSize() throws Exception {
        video = PublishedVideo.publish("alice", "alice", Service.VIDEO, "clip", content, ArbitraryDataFile.CHUNK_SIZE - 16);
        video.putBackAll();
        ArbitraryDataStream stream = getStream();
        assertFalse(stream.awaitOpen(5000, 5000, waitingRequests));
        assertEquals(State.ENDED, stream.getState());
        assertTrue(Files.exists(video.getChunkPath(0)));
        assertSameBytes(content, build());
    }

    @Test
    public void testBuildWorksAgainAfterItWasTaken() throws Exception {
        video.putBackAll();
        ArbitraryDataStream stream = getStream();
        assertSameBytes(content, build());

        // As when the transaction gets into a block
        FileUtils.deleteDirectory(getBuiltFile().getParent().toFile());
        Map<String, Long> inProgress = (Map<String, Long>) FieldUtils.readStaticField(ArbitraryDataReader.class, "inProgress", true);
        ArbitraryDataReader reader = new ArbitraryDataReader("alice", ResourceIdType.NAME, Service.VIDEO, "clip");
        String key = new ArbitraryDataResource("alice", ResourceIdType.NAME, Service.VIDEO, "clip").getUniqueKey();
        inProgress.put(key, 0L);
        try {
            assertTrue(reader.isLoading());
            assertSame("The build may just have moved the file", stream, getStream());
        } finally {
            inProgress.remove(key);
        }
        reader.loadAsynchronously(false, 1);
        assertSame("The build isn't over before it leaves the queue", stream, getStream());
        ArbitraryDataBuildManager.getInstance().arbitraryDataBuildQueue.clear();

        assertNull("It has no file any more", manager.getRunning(Service.VIDEO, "alice", "clip"));
        assertNotSame("A request for the status mustn't be in the way", State.ENDED, getStream().getState());
        assertNotSame(stream, getStream());
        assertSameBytes(content, build());
    }

    @Test
    public void testFilesOfAFailedBuildAreDeleted() throws Exception {
        video.putBackAll();
        ArbitraryDataStream stream = getStream();
        FieldUtils.writeField(stream, "lastUsed", System.currentTimeMillis() - 11 * MINUTE, true);
        Path output = manager.takeOutput(video.transactionData.getSignature());
        assertSame("It still has its file", stream, getStream());

        manager.cleanup(System.currentTimeMillis());
        manager.cancel(video.signature58);
        assertTrue("The build needs it", Files.exists(output));
        manager.cleanup(System.currentTimeMillis() + 11 * MINUTE);
        assertFalse(Files.exists(output));
        assertEquals(0, countStreamFolders());
    }

    private ArbitraryDataStream getStream() throws Exception {
        return manager.getOrStart(Service.VIDEO, "alice", "clip");
    }

    private static byte[] build() throws Exception {
        ArbitraryDataReader reader = new ArbitraryDataReader("alice", ResourceIdType.NAME, Service.VIDEO, "clip");
        reader.loadSynchronously(false);
        // The requests may have queued it
        ArbitraryDataBuildManager.getInstance().arbitraryDataBuildQueue.clear();
        assertTrue(reader.isCachedDataAvailable());
        return Files.readAllBytes(getBuiltFile());
    }

    private static Path getBuiltFile() throws Exception {
        ArbitraryDataReader reader = new ArbitraryDataReader("alice", ResourceIdType.NAME, Service.VIDEO, "clip");
        return ((Path) FieldUtils.readField(reader, "uncompressedPath", true)).resolve(PublishedVideo.FILENAME);
    }

    private static Object fileKey(Path file) throws Exception {
        return Files.readAttributes(file, BasicFileAttributes.class).fileKey();
    }

}
