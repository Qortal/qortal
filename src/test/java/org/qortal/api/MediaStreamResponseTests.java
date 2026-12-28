package org.qortal.api;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.reflect.FieldUtils;
import org.eclipse.jetty.http.MimeTypes;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.servlet.ServletContextHandler;
import org.eclipse.jetty.servlet.ServletHolder;
import org.glassfish.jersey.media.multipart.MultiPartFeature;
import org.glassfish.jersey.server.ResourceConfig;
import org.glassfish.jersey.servlet.ServletContainer;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.qortal.api.resource.ArbitraryResource;
import org.qortal.arbitrary.ArbitraryDataFile;
import org.qortal.arbitrary.ArbitraryDataFile.ResourceIdType;
import org.qortal.arbitrary.ArbitraryDataReader;
import org.qortal.arbitrary.misc.Service;
import org.qortal.controller.arbitrary.ArbitraryDataBuildManager;
import org.qortal.controller.arbitrary.ArbitraryDataBuilderThread;
import org.qortal.controller.arbitrary.ArbitraryDataFileRequestThread;
import org.qortal.controller.arbitrary.ArbitraryDataStream;
import org.qortal.controller.arbitrary.ArbitraryDataStream.State;
import org.qortal.controller.arbitrary.WaitingRequests;
import org.qortal.list.ResourceListManager;
import org.qortal.repository.DataException;
import org.qortal.repository.RepositoryFactory;
import org.qortal.repository.RepositoryManager;
import org.qortal.test.common.PublishedVideo;
import org.qortal.test.common.StreamingCommon;

import javax.servlet.ServletContext;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/** Asks the real ArbitraryResource over HTTP for videos whose chunks arrive one by one. */
public class MediaStreamResponseTests extends StreamingCommon {

    private static final int SIZE = 3_000_000; // 6 chunks
    private static final int LAST_CHUNK = 5;
    private static final int CLOSED = -1;

    private static final long START_TIMEOUT = MediaStreamResponse.startTimeout;
    private static final long DATA_TIMEOUT = MediaStreamResponse.dataTimeout;
    private static final long SEARCH_TIMEOUT = MediaStreamResponse.searchTimeout;

    private final ServletContextHandler context = new ServletContextHandler();
    private Server server;
    private byte[] content;
    private PublishedVideo video;

    @Before
    public void startServer() throws Exception {
        server = new Server(new InetSocketAddress("127.0.0.1", 0));
        context.setContextPath("/");
        ResourceConfig config = new ResourceConfig(ArbitraryResource.class, MultiPartFeature.class);
        context.addServlet(new ServletHolder(new ServletContainer(config)), "/*");
        server.setHandler(context);
        server.start();

        content = PublishedVideo.createMp4(SIZE, 1000, true);
        video = PublishedVideo.publish("alice", "alice", "clip", content);
    }

    @After
    public void stopServer() throws Exception {
        MediaStreamResponse.startTimeout = START_TIMEOUT;
        MediaStreamResponse.dataTimeout = DATA_TIMEOUT;
        MediaStreamResponse.searchTimeout = SEARCH_TIMEOUT;
        server.stop();
    }

    @Test
    public void testRequestsWaitUntilSizeAndFirstBytesAreKnown() throws Exception {
        try (Connection start = new Connection(); Connection end = new Connection()) {
            start.ask("clip", "bytes=0-1");
            awaitWaiting(getWaitingRequests(60), 1);
            end.ask("clip", "bytes=-500");
            awaitWaiting(getWaitingRequests(40), 1);
            video.putBackMetadata();
            video.putBack(LAST_CHUNK);
            Thread.sleep(200);
            assertEquals(0, start.socket.getInputStream().available());
            assertEquals(0, end.socket.getInputStream().available());

            video.putBack(0);
            assertEquals(206, start.readHeader());
            assertSameBytes(Arrays.copyOf(content, 2), start.readBody());
            assertEquals("bytes 0-1/3000000", start.getHeader("Content-Range"));

            for (int i = 1; i < LAST_CHUNK; i++) {
                assertEquals(0, end.socket.getInputStream().available());
                video.putBack(i);
            }
            assertEquals(206, end.readHeader());
            assertEquals("bytes 2999500-2999999/3000000", end.getHeader("Content-Range"));
            assertSameBytes(Arrays.copyOfRange(content, SIZE - 500, SIZE), end.readBody());
        }
    }

    @Test
    public void testNothingComesInTime() throws Exception {
        // Would try to build it for up to 60 seconds then
        String path = "clip?attempts=1000";
        MediaStreamResponse.dataTimeout = 500;
        try (Connection connection = new Connection()) {
            // Probably nobody has it
            MediaStreamResponse.searchTimeout = 1000;
            assertAnswerAfter(1000, connection, path, "bytes=0-", 404);
            assertTrue(connection.readText().contains("Data unavailable"));
            assertAnswerAfter(500, connection, path, "bytes=1000000-", 307);

            // Somebody has it
            MediaStreamResponse.searchTimeout = 300;
            MediaStreamResponse.startTimeout = 1500;
            video.putBackMetadata();
            video.putBack(LAST_CHUNK);
            assertAnswerAfter(1500, connection, path, "bytes=0-", 404);
            connection.readText();

            // Players follow this to the same address without an error, and stay connected
            video.putBack(0);
            for (int i = 0; i < 2; i++) {
                assertAnswerAfter(500, connection, path, "bytes=1000000-", 307);
                assertEquals("./" + path, connection.getHeader("Location"));
                assertEquals("0", connection.getHeader("Content-Length"));
            }
            video.putBackAll();
            assertRange(connection, "bytes=1000000-", 1000000, SIZE - 1);
        }
    }

    /** A player asks for the start first. Others go on with a download, and wouldn't ask for the rest of an answer that is cut. */
    @Test
    public void testOtherServiceIsStreamedFromItsStartOnly() throws Exception {
        PublishedVideo song = PublishedVideo.publish("alice", "alice", Service.FILE, "song", content, ArbitraryDataFile.CHUNK_SIZE);
        song.putBackAll();
        Files.delete(song.getChunkPath(4));
        try (Connection connection = new Connection()) {
            connection.ask("GET", "/arbitrary/FILE/alice/song", "bytes=5-");
            Thread.sleep(500);
            assertNull(manager.getRunning(Service.FILE, "alice", "song"));
            song.putBack(4);
            assertEquals(206, connection.readHeader());
            assertEquals("bytes 5-2999999/3000000", connection.getHeader("Content-Range"));
            assertSameBytes(Arrays.copyOfRange(content, 5, SIZE), connection.readBody());
        }

        PublishedVideo other = PublishedVideo.publish("alice", "alice", Service.FILE, "other", content, ArbitraryDataFile.CHUNK_SIZE);
        other.putBackMetadata();
        other.putBack(0);
        other.putBack(LAST_CHUNK);
        try (Connection connection = new Connection()) {
            connection.ask("GET", "/arbitrary/FILE/alice/other", "bytes=0-1");
            assertEquals(206, connection.readHeader());
            assertSameBytes(Arrays.copyOf(content, 2), connection.readBody());
            assertNotNull(manager.getRunning(Service.FILE, "alice", "other"));
            // From then on also from any other place
            connection.ask("GET", "/arbitrary/FILE/alice/other", "bytes=5-");
            assertEquals(206, connection.readHeader());
            assertEquals("bytes 5-2097156/3000000", connection.getHeader("Content-Range"));
        }
    }

    private static void assertAnswerAfter(long millis, Connection connection, String path, String range, int status) throws IOException {
        long started = System.nanoTime();
        connection.ask(path, range);
        assertEquals(status, connection.readHeader());
        long passed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue(passed + " ms", passed >= millis && passed < millis + 4000);
    }

    @Test
    public void testBytesAreSentAsTheyCome() throws Exception {
        putBackFirstChunks(2);
        manager.getOrStart(Service.VIDEO, "alice", "clip");
        try (Connection connection = new Connection()) {
            // The end of the second chunk: so few bytes that Jetty would keep them until there are more
            int available = 600_000 + (int) getStream("clip").awaitBytes(600_000, 5000, new WaitingRequests(1));
            int start = available - 100;
            connection.ask("clip", "bytes=" + start + "-2999999");
            assertEquals(206, connection.readHeader());
            assertSameBytes(Arrays.copyOfRange(content, start, available), connection.input.readNBytes(100));
            putBackFirstChunks(LAST_CHUNK);
            assertSameBytes(Arrays.copyOfRange(content, available, SIZE), connection.input.readNBytes(SIZE - available));
        }
    }

    @Test
    public void testAnswerIsCutIfTheNextBytesDoNotCome() throws Exception {
        putBackFirstChunks(2);
        MediaStreamResponse.dataTimeout = 500;
        int available;
        try (Connection connection = new Connection()) {
            connection.ask("clip", "bytes=0-2999999");
            assertEquals(206, connection.readHeader());
            assertEquals("3000000", connection.getHeader("Content-Length"));
            byte[] body = connection.readBody();
            available = body.length;
            assertEquals(getStream("clip").awaitBytes(0, 0, new WaitingRequests(1)), available);
            assertSameBytes(Arrays.copyOf(content, available), body);
        }
        putBackFirstChunks(LAST_CHUNK);
        try (Connection connection = new Connection()) {
            connection.ask("clip", "bytes=" + available + "-");
            assertEquals(206, connection.readHeader());
            assertSameBytes(Arrays.copyOfRange(content, available, SIZE), connection.readBody());
        }
    }

    @Test
    public void testRanges() throws Exception {
        video.putBackAll();
        Files.delete(video.getChunkPath(4));
        try (Connection connection = new Connection()) {
            connection.ask("clip", "bytes=5-");
            assertEquals(206, connection.readHeader());
            assertEquals("bytes 5-2097156/3000000", connection.getHeader("Content-Range"));
            video.putBack(4);
            assertSameBytes(Arrays.copyOfRange(content, 5, 2097157), connection.readBody());

            // Some programs don't ask for the rest, so they get all of it once there is nothing to wait for
            assertRange(connection, "bytes=0-", 0, 2999999);
            assertRange(connection, "bytes=5-", 5, 2999999);
            assertNotNull(manager.takeOutput(video.transactionData.getSignature()));
            assertRange(connection, "bytes=0-", 0, 2999999);
            assertRange(connection, "bytes=2999999-", 2999999, 2999999);
            assertRange(connection, "bytes=0-0", 0, 0);
            assertRange(connection, "bytes=1000-1999", 1000, 1999);
            assertRange(connection, "bytes=0-2999999", 0, 2999999);
            assertRange(connection, "bytes=1000-9999999999", 1000, 2999999);
            assertRange(connection, "bytes=-2500000", 500000, 2999999);
            assertRange(connection, "bytes=-9999999999", 0, 2999999);
            for (String range : List.of("bytes=3000000-", "bytes=3000000-3000001", "bytes=-0")) {
                connection.ask("clip", range);
                assertEquals(range, 416, connection.readHeader());
                assertEquals("bytes */3000000", connection.getHeader("Content-Range"));
                assertEquals("0", connection.getHeader("Content-Length"));
            }

            context.setMimeTypes(new MimeTypes() {
                @Override
                public String getMimeByExtension(String filename) {
                    return null;
                }
            });
            connection.ask("clip", "bytes=0-1");
            connection.readHeader();
            assertEquals("application/octet-stream", connection.getHeader("Content-Type"));
        }
    }

    @Test
    public void testOldestWaitingRequestGivesWay() throws Exception {
        List<Connection> starting = new ArrayList<>();
        List<Connection> playing = new ArrayList<>();
        try {
            for (int i = 0; i < 61; i++) {
                starting.add(new Connection());
                starting.get(i).ask("clip", "bytes=0-");
                awaitWaiting(getWaitingRequests(60), Math.min(i + 1, 60));
            }
            for (int i = 0; i < 41; i++) {
                playing.add(new Connection());
                playing.get(i).ask("clip", "bytes=1000-");
                awaitWaiting(getWaitingRequests(40), Math.min(i + 1, 40));
            }
            assertEquals(404, starting.remove(0).readHeader());
            assertEquals("It would push out the next one at once", CLOSED, playing.remove(0).readHeader());

            video.putBackAll();
            starting.addAll(playing);
            for (Connection connection : starting) {
                assertEquals(206, connection.readHeader());
            }
        } finally {
            for (Connection connection : starting) {
                connection.close();
            }
        }
    }

    @Test
    public void testServersDoNotShareTheirLimits() {
        ServletContext otherServer = new ServletContextHandler().getServletContext();
        for (int limit : new int[] {60, 40}) {
            assertSame(getWaitingRequests(limit), getWaitingRequests(limit));
            assertNotSame(getWaitingRequests(limit), MediaStreamResponse.getWaitingRequests(otherServer, limit));
        }
    }

    @Test
    public void testRefusedDataIsBuilt() throws Exception {
        executor.submit(new ArbitraryDataBuilderThread(false));
        new Random(1).nextBytes(content);
        Arrays.fill(content, 0, 16, (byte) 'x');
        video = PublishedVideo.publish("alice", "alice", "other", content);
        try (Connection connection = new Connection()) {
            connection.ask("other", "bytes=0-99");
            awaitWaiting(getWaitingRequests(60), 1);
            ArbitraryDataStream stream = getStream("other");
            video.putBackAll();
            assertEquals(206, connection.readHeader());
            assertSameBytes(Arrays.copyOf(content, 100), connection.readBody());
            assertEquals(State.ENDED, stream.getState());
        }
    }

    @Test
    public void testDeletedVideo() throws Exception {
        // Would try to build it for up to 60 seconds then
        String path = "clip?attempts=1000";
        PublishedVideo runningVideo = PublishedVideo.publish("alice", "alice", "running", content);
        runningVideo.putBackMetadata();
        runningVideo.putBack(LAST_CHUNK);
        runningVideo.putBack(0);
        try (Connection start = new Connection(); Connection later = new Connection(); Connection running = new Connection()) {
            start.ask(path, "bytes=0-");
            awaitWaiting(getWaitingRequests(60), 1);
            later.ask(path, "bytes=1000-");
            running.ask("running", "bytes=0-");
            assertEquals(206, running.readHeader());
            awaitWaiting(getWaitingRequests(40), 2);

            long started = System.nanoTime();
            ArbitraryDataFileRequestThread.getInstance().cancelDownload(video.signature58);
            ArbitraryDataFileRequestThread.getInstance().cancelDownload(runningVideo.signature58);
            assertEquals(404, start.readHeader());
            assertEquals(404, later.readHeader());
            assertTrue(running.readBody().length < ArbitraryDataFile.CHUNK_SIZE);
            try (Connection next = new Connection()) {
                next.ask(path, "bytes=1000-");
                assertEquals(404, next.readHeader());
            }
            assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5));
        }
    }

    @Test
    public void testBuildTakesTheFileBetweenTwoRequests() throws Exception {
        video.putBackAll();
        try (Connection connection = new Connection()) {
            assertRange(connection, "bytes=0-999999", 0, 999999);
            String streamedHeader = connection.header.replaceAll("Date: .*", "");
            ArbitraryDataStream stream = getStream("clip");
            assertSameBytes(content, build("clip"));
            assertEquals(State.TAKEN, stream.getState());
            assertRange(connection, "bytes=0-999999", 0, 999999);
            assertEquals(streamedHeader, connection.header.replaceAll("Date: .*", ""));

            // Without the built file it is streamed again
            FileUtils.deleteDirectory(getBuiltFile("clip").getParent().toFile());
            assertRange(connection, "bytes=1000000-2999999", 1000000, 2999999);
            assertNotSame(stream, getStream("clip"));
        }
    }

    @Test
    public void testBuildTakesTheFileDuringAnAnswer() throws Exception {
        content = PublishedVideo.createMp4(20_000_000, 1000, true);
        video = PublishedVideo.publish("alice", "alice", "long", content);
        video.putBackAll();
        try (Connection connection = new Connection()) {
            connection.ask("long", "bytes=0-19999999");
            assertEquals(206, connection.readHeader());
            // The server can't send all of it before we read on
            assertTrue(getStream("long").awaitBytes(0, 0, new WaitingRequests(1)) < content.length);
            assertSameBytes(content, build("long"));
            assertSameBytes(content, connection.readBody());
        }
    }

    @Test
    public void testPlayerLeaves() throws Exception {
        content = PublishedVideo.createMp4(20_000_000, 1000, true);
        video = PublishedVideo.publish("alice", "alice", "long", content);
        video.putBackAll();
        Files.delete(video.getChunkPath(30));
        try (Connection connection = new Connection()) {
            connection.ask("long", "bytes=0-19999999");
            assertEquals(206, connection.readHeader());
            assertEquals(1_000_000, connection.input.readNBytes(1_000_000).length);
        }
        ArbitraryDataStream stream = getStream("long");
        long available = awaitQuiet(stream);
        assertTrue(available < 30 * ArbitraryDataFile.CHUNK_SIZE);

        video.putBack(30);
        assertEquals(available, awaitQuiet(stream));
        ArbitraryDataReader reader = createReader("long");
        assertFalse(reader.isBuilding());
        assertFalse(reader.isCachedDataAvailable());

        try (Connection connection = new Connection()) {
            connection.ask("long", "bytes=19000000-");
            assertEquals(206, connection.readHeader());
            assertSameBytes(Arrays.copyOfRange(content, 19_000_000, 20_000_000), connection.readBody());
        }
    }

    @Test
    public void testOtherRequestsAreNotStreamed() throws Exception {
        assertTrue(startsStream("GET", Service.VIDEO, "", "bytes=0-"));
        assertFalse(startsStream("GET", Service.VIDEO, "", null));
        assertFalse(startsStream("GET", Service.VIDEO, "", "bytes=0-1,5-6"));
        assertFalse(startsStream("HEAD", Service.VIDEO, "", "bytes=0-"));
        assertFalse(startsStream("GET", Service.DOCUMENT, "", "bytes=0-"));
        assertTrue(startsStream("GET", Service.FILE, "", "bytes=0-"));
        assertFalse("Most files are no video", startsStream("GET", Service.FILE, "", null));
        for (String query : List.of("rebuild=true", "encoding=base64", "attachment=true", "filepath=My%20video.mp4")) {
            assertFalse(query, startsStream("GET", Service.VIDEO, "?" + query, "bytes=0-"));
        }
        changeSetting("qdnStreamingEnabled", false);
        assertFalse(startsStream("GET", Service.VIDEO, "", "bytes=0-"));
    }

    private boolean startsStream(String method, Service service, String query, String range) throws Exception {
        String identifier = "clip" + System.nanoTime();
        PublishedVideo.publish("alice", "alice", service, identifier, content, ArbitraryDataFile.CHUNK_SIZE).putBackAll();
        try (Connection connection = new Connection()) {
            connection.ask(method, "/arbitrary/" + service + "/alice/" + identifier + query, range);
            assertTrue(connection.readHeader() > 0);
        }
        return manager.getRunning(service, "alice", identifier) != null;
    }

    @Test
    public void testErrorsLeadToTheBuild() throws Exception {
        video.putBackAll();
        ArbitraryDataStream brokenStream = spy(manager.getOrStart(Service.VIDEO, "alice", "clip"));
        doThrow(new IllegalStateException()).when(brokenStream).awaitOpen(anyLong(), anyLong(), any());
        Map<Object, ArbitraryDataStream> streams = (Map<Object, ArbitraryDataStream>) FieldUtils.readField(manager, "streams", true);
        streams.replaceAll((key, stream) -> brokenStream);
        try (Connection connection = new Connection()) {
            assertRange(connection, "bytes=0-999", 0, 999);
        } finally {
            streams.clear();
        }
    }

    @Test
    public void testAsyncStartsAStreamAndNeverWaits() throws Exception {
        try (Connection connection = new Connection()) {
            for (String range : new String[] {null, "bytes=0-"}) {
                connection.ask("clip?async=true", range);
                assertEquals(404, connection.readHeader());
                connection.readText();
            }
            assertEquals(State.OPENING, getStream("clip").getState());
            assertTrue(createReader("clip").isBuilding());

            video.putBackAll();
            assertRange(connection, "bytes=0-999999", 0, 999999);
            assertEquals(State.RUNNING, getStream("clip").getState());

            // Once it is built, it sends the file as always
            build("clip");
            manager.cancel(video.signature58);
            manager.cleanup(System.currentTimeMillis() + MINUTE);
            connection.ask("clip?async=true", null);
            assertEquals(200, connection.readHeader());
            assertSameBytes(content, connection.readBody());
            assertNull(getStream("clip"));
        }
    }

    @Test
    public void testDatabaseErrorDoesNotStopTheDownload() throws Exception {
        RepositoryFactory factory = RepositoryManager.getRepositoryFactory();
        RepositoryFactory brokenFactory = mock(RepositoryFactory.class);
        when(brokenFactory.getRepository()).thenThrow(new DataException("No connection"));
        RepositoryManager.setRepositoryFactory(brokenFactory);
        try (Connection connection = new Connection()) {
            connection.ask("clip?async=true", null);
            assertEquals(404, connection.readHeader());
        } finally {
            RepositoryManager.setRepositoryFactory(factory);
        }
        assertTrue(createReader("clip").isBuilding());
    }

    @Test
    public void testStatusTellsWhetherItCanStart() throws Exception {
        PublishedVideo defaultVideo = PublishedVideo.publish("alice", "alice", null, content);
        PublishedVideo indexAtEnd = PublishedVideo.publish("alice", "alice", "end", PublishedVideo.createMp4(SIZE, 1000, false));
        PublishedVideo fragmented = PublishedVideo.publish("alice", "alice", "fragments", PublishedVideo.createFragmentedMp4(SIZE));
        for (Map.Entry<String, PublishedVideo> entry
                : Map.of("/clip", video, "", defaultVideo, "/end", indexAtEnd, "/fragments", fragmented).entrySet()) {
            String path = entry.getKey();
            assertFalse("Not streamed", getStatus(path).has("streamable"));
            try (Connection connection = new Connection()) {
                connection.ask("GET", "/arbitrary/VIDEO/alice" + path + "?async=true", null);
                assertEquals(404, connection.readHeader());
            }
            assertFalse(getStatus(path).getBoolean("streamable"));

            PublishedVideo published = entry.getValue();
            published.putBackMetadata();
            for (int i = LAST_CHUNK; i > 0; i--) {
                published.putBack(i);
            }
            JSONObject status = getStatus(path);
            assertFalse(status.getBoolean("streamable"));
            assertFalse("Without the first chunk it isn't known", status.has("localStartChunkCount") || status.has("totalStartChunkCount"));
            published.putBack(0);
            Files.delete(published.getChunkPath(4));
            status = getStatus(path);
            assertEquals(published != fragmented, status.getBoolean("streamable"));
            assertEquals(published == fragmented, status.has("localStartChunkCount"));
            if (published == fragmented) {
                assertEquals(LAST_CHUNK, status.getInt("localStartChunkCount"));
                assertEquals(LAST_CHUNK + 1, status.getInt("totalStartChunkCount"));
            }
        }

        video.putBack(4);
        assertTrue(getStatus("/clip").getBoolean("streamable"));
        build("clip");
        JSONObject status = getStatus("/clip");
        assertEquals("READY", status.getString("status"));
        assertFalse(status.has("streamable"));

        // As when the transaction gets into a block
        FileUtils.deleteDirectory(getBuiltFile("clip").getParent().toFile());
        assertFalse("The old stream has no file", getStatus("/clip").has("streamable"));
    }

    @Test
    public void testStatusOfABlockedOrNewVideo() throws Exception {
        video.putBackAll();
        Files.delete(video.getChunkPath(4));
        manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertTrue(getStatus("/clip").getBoolean("streamable"));

        ResourceListManager.getInstance().addToList("blockedNames", "alice", false);
        try {
            JSONObject status = getStatus("/clip");
            assertEquals("BLOCKED", status.getString("status"));
            assertFalse(status.has("streamable"));
        } finally {
            ResourceListManager.getInstance().removeFromList("blockedNames", "alice", false);
        }

        ArbitraryDataStream stream = getStream("clip");
        assertTrue(getStatus("/clip").getBoolean("streamable"));
        PublishedVideo.publish("alice", "alice", "clip", content);
        FieldUtils.writeField(stream, "lastChecked", System.currentTimeMillis() - 11_000, true);
        assertFalse("Nothing of the new version is there", getStatus("/clip").has("streamable"));
    }

    /** Asks like Chromium: always without an end, for the rest after 25 ms, and again from the next byte if it was cut off. */
    @Test
    public void testIndexAtTheEndIsSentFirst() throws Exception {
        int indexStart = 6_000_000 - 700_000;
        content = PublishedVideo.createMp4WithIndexAtEnd(6_000_000, 700_000);
        video = PublishedVideo.publish("alice", "alice", "long", content);
        video.putBackMetadata();
        int last = video.getChunkCount() - 1;
        for (int i : new int[] {0, 1, 2, last, last - 1, last - 2}) {
            video.putBack(i);
        }
        try (Connection connection = new Connection()) {
            // As Chrome does: the start tells where the index is
            connection.ask("long", "bytes=0-99999");
            assertEquals(206, connection.readHeader());
            assertSameBytes(Arrays.copyOf(content, 100_000), connection.readBody());
            connection.ask("long", "bytes=" + indexStart + "-");
            assertEquals(206, connection.readHeader());
            assertEquals("bytes " + indexStart + "-5999999/6000000", connection.getHeader("Content-Range"));
            assertSameBytes(Arrays.copyOfRange(content, indexStart, content.length), connection.readBody());
            connection.ask("long", "bytes=100000-1399999");
            assertEquals(206, connection.readHeader());
            assertSameBytes(Arrays.copyOfRange(content, 100_000, 1_400_000), connection.readBody());
        }
    }

    @Test
    public void testJumpAhead() throws Exception {
        content = PublishedVideo.createMp4(6_000_000, 1000, true);
        video = PublishedVideo.publishStored("alice", "alice", "long", content);
        video.putBackMetadata();
        for (int i : new int[] {0, 6, 7, video.getChunkCount() - 1}) {
            video.putBack(i);
        }
        try (Connection connection = new Connection()) {
            connection.ask("long", "bytes=0-99999");
            assertEquals(206, connection.readHeader());
            assertSameBytes(Arrays.copyOf(content, 100_000), connection.readBody());

            // From the middle, where a border between two chunks is at about 3,670,000, and up to what is missing
            int start = 3_200_000;
            int there = 4_100_000 - start;
            connection.ask("long", "bytes=" + start + "-");
            assertEquals(206, connection.readHeader());
            assertEquals("bytes 3200000-5297151/6000000", connection.getHeader("Content-Range"));
            assertEquals("2097152", connection.getHeader("Content-Length"));
            assertSameBytes(Arrays.copyOfRange(content, start, start + there), connection.input.readNBytes(there));
            video.putBack(8);
            video.putBack(9);
            video.putBack(10);
            assertSameBytes(Arrays.copyOfRange(content, start + there, 5_297_152), connection.input.readNBytes(2_097_152 - there));

            // Over the end, and back to the start
            connection.ask("long", "bytes=5900000-9999999");
            assertEquals(206, connection.readHeader());
            assertEquals("bytes 5900000-5999999/6000000", connection.getHeader("Content-Range"));
            assertSameBytes(Arrays.copyOfRange(content, 5_900_000, 6_000_000), connection.readBody());
            connection.ask("long", "bytes=1000-1999");
            assertEquals(206, connection.readHeader());
            assertSameBytes(Arrays.copyOfRange(content, 1000, 2000), connection.readBody());

            // Where nothing comes, it is asked again
            MediaStreamResponse.dataTimeout = 300;
            connection.ask("long", "bytes=2000000-");
            assertEquals(307, connection.readHeader());
            connection.ask("long", "bytes=4000000-4000999");
            assertEquals(206, connection.readHeader());
            assertSameBytes(Arrays.copyOfRange(content, 4_000_000, 4_001_000), connection.readBody());
        }
    }

    @Test
    public void testPlayerJumpsAndLeaves() throws Exception {
        content = PublishedVideo.createMp4(6_000_000, 1000, true);
        video = PublishedVideo.publishStored("alice", "alice", "long", content);
        video.putBackMetadata();
        video.putBack(0);
        video.putBack(video.getChunkCount() - 1);
        MediaStreamResponse.dataTimeout = 1500;
        // Ten times, and never waits for the answer
        for (int i = 1; i <= 10; i++) {
            try (Connection connection = new Connection()) {
                connection.ask("long", "bytes=" + 500_000 * i + "-");
            }
        }
        try (Connection connection = new Connection()) {
            connection.ask("long", "bytes=3000000-3099999");
            Thread.sleep(500);
            video.putBack(5);
            assertEquals(206, connection.readHeader());
            assertSameBytes(Arrays.copyOfRange(content, 3_000_000, 3_100_000), connection.readBody());
        }
        // Those that it left behind are over, and don't count as readers any more
        Thread.sleep(1500 + 2000 + 500);
        assertEquals(List.of(), getStream("long").getReadChunks());
        assertEquals(State.RUNNING, getStream("long").getState());
    }

    @Test
    public void testWholePlayback() throws Exception {
        content = PublishedVideo.createMp4(10_000_000, 1000, true);
        video = PublishedVideo.publish("alice", "alice", "long", content);
        assertPlayedAndBuilt(0, 0, 0);
    }

    @Test
    public void testWholePlaybackWithJumps() throws Exception {
        content = PublishedVideo.createMp4(10_000_000, 1000, true);
        video = PublishedVideo.publishStored("alice", "alice", "long", content);
        assertPlayedAndBuilt(0, 4_000_000, 9_000_000);
    }

    /** With a player for each of these positions, that starts there and goes back to the start later. */
    private void assertPlayedAndBuilt(int... positions) throws Exception {
        MediaStreamResponse.dataTimeout = 300;
        executor.submit(new ArbitraryDataBuilderThread(false));
        List<Future<?>> players = new ArrayList<>();
        for (int position : positions) {
            players.add(executor.submit(() -> {
                play(position, content.length);
                play(0, position);
                return null;
            }));
        }

        video.putBackMetadata();
        video.putBack(video.getChunkCount() - 1);
        for (int i = 0; i < video.getChunkCount() - 1; i++) {
            video.putBack(i);
            Thread.sleep(i % 8 == 7 ? 600 : 20); // Some answers are cut
        }
        for (Future<?> player : players) {
            player.get(15, TimeUnit.SECONDS);
        }
        for (int i = 0; i < 100 && !createReader("long").isCachedDataAvailable(); i++) {
            manager.cleanup(System.currentTimeMillis());
            Thread.sleep(50);
        }
        assertSameBytes(content, Files.readAllBytes(getBuiltFile("long")));
    }

    private void play(int start, int end) throws Exception {
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        Connection connection = new Connection();
        try {
            while (received.size() < end - start) {
                int position = start + received.size();
                connection.ask("long", "bytes=" + position + "-" + (end < content.length ? end - 1 : ""));
                int status = connection.readHeader();
                if (status == 307) {
                    continue;
                }
                if (status != CLOSED) {
                    assertEquals(206, status);
                    assertTrue(connection.getHeader("Content-Range").startsWith("bytes " + position + "-"));
                    assertTrue(connection.getHeader("Content-Range").endsWith("/" + content.length));
                    byte[] body = connection.readBody();
                    received.write(body);
                    if (body.length == Integer.parseInt(connection.getHeader("Content-Length"))) {
                        Thread.sleep(25);
                        continue;
                    }
                }
                connection.close();
                connection = new Connection();
            }
        } finally {
            connection.close();
        }
        assertSameBytes(Arrays.copyOfRange(content, start, end), received.toByteArray());
    }

    private void putBackFirstChunks(int count) throws IOException {
        video.putBackMetadata();
        video.putBack(video.getChunkCount() - 1);
        for (int i = 0; i < count; i++) {
            video.putBack(i);
        }
    }

    private void assertRange(Connection connection, String range, int first, int last) throws IOException {
        connection.ask("clip", range);
        assertEquals(range, 206, connection.readHeader());
        assertEquals("bytes " + first + "-" + last + "/" + content.length, connection.getHeader("Content-Range"));
        assertEquals(String.valueOf(last - first + 1), connection.getHeader("Content-Length"));
        assertEquals("video/mp4", connection.getHeader("Content-Type"));
        assertEquals("bytes", connection.getHeader("Accept-Ranges"));
        assertSameBytes(Arrays.copyOfRange(content, first, last + 1), connection.readBody());
    }

    private JSONObject getStatus(String path) throws IOException {
        try (Connection connection = new Connection()) {
            connection.ask("GET", "/arbitrary/resource/status/VIDEO/alice" + path, null);
            assertEquals(200, connection.readHeader());
            return new JSONObject(connection.readText());
        }
    }

    private ArbitraryDataStream getStream(String identifier) throws DataException {
        return manager.getRunning(Service.VIDEO, "alice", identifier);
    }

    /** Waits until no request decodes for it any more. */
    private static long awaitQuiet(ArbitraryDataStream stream) throws Exception {
        long before;
        do {
            before = (Long) FieldUtils.readField(stream, "available", true);
            Thread.sleep(300);
        } while (before != (Long) FieldUtils.readField(stream, "available", true));
        return before;
    }

    private WaitingRequests getWaitingRequests(int limit) {
        return MediaStreamResponse.getWaitingRequests(context.getServletContext(), limit);
    }

    private static ArbitraryDataReader createReader(String identifier) throws Exception {
        return new ArbitraryDataReader("alice", ResourceIdType.NAME, Service.VIDEO, identifier);
    }

    private static byte[] build(String identifier) throws Exception {
        createReader(identifier).loadSynchronously(false);
        // The requests may have queued it
        ArbitraryDataBuildManager.getInstance().arbitraryDataBuildQueue.clear();
        return Files.readAllBytes(getBuiltFile(identifier));
    }

    private static Path getBuiltFile(String identifier) throws Exception {
        return createReader(identifier).getUncompressedPath().resolve(PublishedVideo.FILENAME);
    }

    /** What a player has: it sees each byte when it comes, and nothing is asked again behind its back. */
    private class Connection implements AutoCloseable {

        private final Socket socket = new Socket();
        private final InputStream input;
        private String header;

        private Connection() throws IOException {
            socket.setReceiveBufferSize(64 * 1024);
            socket.setSoTimeout(20_000);
            socket.connect(new InetSocketAddress("127.0.0.1", ((ServerConnector) server.getConnectors()[0]).getLocalPort()));
            input = new BufferedInputStream(socket.getInputStream());
        }

        private void ask(String identifier, String range) throws IOException {
            this.ask("GET", "/arbitrary/VIDEO/alice/" + identifier, range);
        }

        private void ask(String method, String path, String range) throws IOException {
            String request = method + " " + path + " HTTP/1.1\r\nHost: localhost\r\n" + (range != null ? "Range: " + range + "\r\n" : "") + "\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
        }

        /** @return the status, or CLOSED if there was no answer */
        private int readHeader() throws IOException {
            StringBuilder builder = new StringBuilder();
            while (builder.indexOf("\r\n\r\n") < 0) {
                int next = input.read();
                if (next < 0) {
                    assertEquals(0, builder.length());
                    return CLOSED;
                }
                builder.append((char) next);
            }
            header = builder.toString();
            return Integer.parseInt(header.split(" ")[1]);
        }

        private String getHeader(String name) {
            for (String line : header.split("\r\n")) {
                if (line.startsWith(name + ": ")) {
                    return line.substring(name.length() + 2);
                }
            }
            return null;
        }

        /** Reads until the end, or until the connection is closed. */
        private byte[] readBody() throws IOException {
            return input.readNBytes(Integer.parseInt(getHeader("Content-Length")));
        }

        private String readText() throws IOException {
            return new String(readBody(), StandardCharsets.UTF_8);
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

}
