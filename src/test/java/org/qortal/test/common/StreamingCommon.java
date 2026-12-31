package org.qortal.test.common;

import org.apache.commons.lang3.reflect.FieldUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import org.qortal.controller.Controller;
import org.qortal.controller.arbitrary.ArbitraryDataBuildManager;
import org.qortal.controller.arbitrary.ArbitraryDataManager;
import org.qortal.controller.arbitrary.ArbitraryDataStream;
import org.qortal.controller.arbitrary.ArbitraryDataStream.State;
import org.qortal.controller.arbitrary.ArbitraryDataStreamManager;
import org.qortal.controller.arbitrary.WaitingRequests;
import org.qortal.settings.Settings;

import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** For tests that play videos of "alice" and "bob" while they are still being downloaded. */
public class StreamingCommon extends Common {

    protected static final long MINUTE = 60 * 1000L;

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    protected final ArbitraryDataStreamManager manager = ArbitraryDataStreamManager.getInstance();
    protected final ExecutorService executor = Executors.newCachedThreadPool();
    protected Path streamsPath;

    @Before
    public void setUpStreaming() throws Exception {
        Common.useDefaultSettings();
        Path tempPath = folder.newFolder("temp").toPath();
        streamsPath = tempPath.resolve("reader/STREAM");
        changeSetting("dataPath", folder.newFolder("data").getPath());
        changeSetting("tempDataPath", tempPath.toString());
        changeSetting("qdnStreamingEnabled", true);
        FieldUtils.writeField(ArbitraryDataManager.getInstance(), "powDifficulty", 1, true);

        PublishedVideo.registerName("alice", "alice");
        PublishedVideo.registerName("bob", "bob");
    }

    protected void stopTimer() throws Exception {
        ExecutorService timer = (ExecutorService) FieldUtils.readField(manager, "scheduler", true);
        if (timer != null) {
            timer.shutdownNow();
        }
    }

    @After
    public void tearDownStreaming() throws Exception {
        FieldUtils.writeStaticField(Controller.class, "isStopping", true, true); // For the builder threads
        try {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        } finally {
            FieldUtils.writeStaticField(Controller.class, "isStopping", false, true);
        }
        manager.cleanup(System.currentTimeMillis() + 60 * MINUTE);
        manager.shutdown();
        FieldUtils.writeField(manager, "scheduler", null, true);
        FieldUtils.writeField(manager, "isStopping", false, true);
        ArbitraryDataBuildManager.getInstance().arbitraryDataBuildQueue.clear();
        ArbitraryDataBuildManager.getInstance().arbitraryDataFailedBuilds.clear();
    }

    protected static void changeSetting(String name, Object value) throws IllegalAccessException {
        FieldUtils.writeField(Settings.getInstance(), name, value, true);
    }

    /** How many folders of streams there are. */
    protected int countStreamFolders() {
        String[] names = streamsPath.toFile().list();
        return names != null ? names.length : 0;
    }

    protected static void awaitWaiting(WaitingRequests waitingRequests, int count) throws Exception {
        Collection<?> places = (Collection<?>) FieldUtils.readField(waitingRequests, "places", true);
        for (int i = 0; i < 500; i++) {
            synchronized (waitingRequests) {
                if (places.size() == count) {
                    return;
                }
            }
            Thread.sleep(10);
        }
        assertEquals(count, places.size());
    }

    /** Much faster than assertArrayEquals. */
    protected static void assertSameBytes(byte[] expected, byte[] actual) {
        assertTrue("Other bytes", Arrays.equals(expected, actual));
    }

    /** Reads it like a player: asks again if nothing came. */
    protected static byte[] readAll(ArbitraryDataStream stream, WaitingRequests waitingRequests) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!stream.awaitOpen(1000, 1000, waitingRequests)) {
            assertTrue("Ended or too late", stream.getState() == State.OPENING && System.nanoTime() < deadline);
        }
        ByteBuffer buffer = ByteBuffer.allocate((int) stream.getSize());
        try (SeekableByteChannel channel = stream.open()) {
            while (buffer.hasRemaining()) {
                long available = stream.awaitBytes(buffer.position(), 1000, waitingRequests);
                assertTrue("Ended or too late", available >= 0 && System.nanoTime() < deadline);
                buffer.limit(buffer.position() + (int) available);
                while (buffer.hasRemaining()) {
                    assertTrue(channel.read(buffer) > 0);
                }
                buffer.limit(buffer.capacity());
            }
        }
        return buffer.array();
    }

}
