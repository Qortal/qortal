package org.qortal.controller.arbitrary;

import org.apache.commons.lang3.reflect.FieldUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.qortal.arbitrary.ArbitraryDataFile;
import org.qortal.arbitrary.misc.Service;
import org.qortal.data.arbitrary.ArbitraryResourceStatus.LoadedPart;
import org.qortal.data.network.PeerData;
import org.qortal.data.transaction.ArbitraryTransactionData;
import org.qortal.list.ResourceListManager;
import org.qortal.network.Handshake;
import org.qortal.network.MessageFactory;
import org.qortal.network.NetworkData;
import org.qortal.network.Peer;
import org.qortal.network.PeerAddress;
import org.qortal.network.PeerSendManagement;
import org.qortal.network.PeerSendManager;
import org.qortal.network.message.Message;
import org.qortal.network.message.MessageException;
import org.qortal.network.message.MessageType;
import org.qortal.settings.Settings;
import org.qortal.test.common.PublishedVideo;
import org.qortal.test.common.StreamingCommon;
import org.qortal.utils.Base58;
import org.qortal.utils.NTP;

import java.io.File;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What goes on without a request: a video that somebody started is fetched to its end, and decoded while it is open. */
public class StartedDownloadsTests extends StreamingCommon {

    private static final long SECOND = 1000L;
    private static final long HOUR = 60 * MINUTE;

    private final WaitingRequests waitingRequests = new WaitingRequests(100);
    private final List<Message> searches = new CopyOnWriteArrayList<>();
    private FakePeer peer;
    private PeerSendManager sendManager;
    private long time;

    @Before
    public void setUpPeer() throws Exception {
        peer = new FakePeer();
        sendManager = new PeerSendManager(peer, true) {
            @Override
            public void queueMessageFactoryWithPriority(int priority, MessageFactory messageFactory, int estimatedSize, String hash58) throws MessageException {
                Message message = messageFactory.createMessage();
                if (message.getType() == MessageType.GET_ARBITRARY_DATA_FILE_LIST) {
                    searches.add(message);
                }
            }
        };
        getSendManagers().put(peer.toString(), sendManager);
        getHandshakedPeers().add(peer);
    }

    @After
    public void tearDownPeer() throws Exception {
        getHandshakedPeers().remove(peer);
        getSendManagers().remove(peer.toString());
        sendManager.shutdown();
        ((Map<?, ?>) FieldUtils.readField(ArbitraryDataFileListManager.getInstance(), "lastEarlySearches", true)).clear();
        NTP.setFixedOffset(Settings.getInstance().getTestNtpOffset());
    }

    @Test
    public void testStoppedDownloadIsSearchedAgain() throws Exception {
        PublishedVideo video = start(3_000_000);
        assertEquals("It may go on by itself", 0, countSearchesAt(0));
        assertEquals(0, countSearchesAt(29 * SECOND));
        assertEquals(1, countSearchesAt(31 * SECOND));

        // Less and less often
        assertEquals(1, countSearchesAt(60 * SECOND));
        assertEquals(2, countSearchesAt(62 * SECOND));
        assertEquals(2, countSearchesAt(121 * SECOND));
        assertEquals(3, countSearchesAt(123 * SECOND));

        // Something arrives: then it goes on by itself again
        video.putBack(1);
        assertEquals(3, countSearchesAt(243 * SECOND));
        assertEquals(3, countSearchesAt(272 * SECOND));
        assertEquals(4, countSearchesAt(274 * SECOND));
    }

    @Test
    public void testSearchesGetRareWithoutThePlayer() throws Exception {
        start(3_000_000);
        ArbitraryDataStream stream = manager.getRunning(Service.VIDEO, "alice", "clip");
        FieldUtils.writeField(stream, "lastUsed", System.currentTimeMillis() - 61 * SECOND, true);
        int count = 0;
        while (time < 24 * HOUR) {
            count = countSearchesAt(time + 30 * SECOND);
        }
        assertTrue("Sent " + count, count >= 20 && count <= 40);
        assertEquals("After about a day it is given up", count, countSearchesAt(26 * HOUR));
        assertTrue(getDownloads().isEmpty());

        // Until somebody plays it again
        manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertEquals(count, countSearchesAt(26 * HOUR + SECOND));
        assertEquals(count + 1, countSearchesAt(26 * HOUR + 32 * SECOND));
    }

    @Test
    public void testSearchedMoreOftenWhileItIsOpen() throws Exception {
        start(3_000_000);
        ArbitraryDataStream stream = manager.getRunning(Service.VIDEO, "alice", "clip");
        while (time < 2 * HOUR) {
            stream.setLastWanted(0); // So that only this searches
            countSearchesAt(time + 10 * SECOND);
        }
        int count = searches.size();
        while (time < 3 * HOUR) {
            countSearchesAt(time + 10 * SECOND);
        }
        int perHour = searches.size() - count;
        assertTrue("Sent " + perHour, perHour >= 11 && perHour <= 12);
    }

    @Test
    public void testNextStopIsSearchedAtOnceIfTheLastSearchHelped() throws Exception {
        PublishedVideo video = start(35_000_000);
        int count = countSearchesAfter(20 * MINUTE);
        assertTrue("Sent " + count, count >= 5);

        // A peer that sends a chunk now and then is no reason to search all the time
        int chunk = 1;
        for (; chunk < 20; chunk++) {
            video.putBack(chunk);
            countSearchesAt(time + 10 * SECOND);
            countSearchesAt(time + 31 * SECOND);
        }
        assertTrue("Sent " + (searches.size() - count), searches.size() - count <= 4);

        // One that sends many is
        for (; chunk < 60; chunk++) {
            video.putBack(chunk);
        }
        count = countSearchesAt(time + 10 * SECOND);
        assertEquals(count, countSearchesAt(time + 29 * SECOND));
        assertEquals(count + 1, countSearchesAt(time + 2 * SECOND));
        assertEquals(count + 2, countSearchesAt(time + 31 * SECOND));
    }

    @Test
    public void testCompleteDownloadIsNotSearched() throws Exception {
        PublishedVideo video = start(3_000_000);
        video.putBackAll();
        assertEquals(0, countSearchesAfter(HOUR));
        assertTrue(getDownloads().isEmpty());
    }

    @Test
    public void testDeletedDownloadIsNotSearched() throws Exception {
        PublishedVideo video = start(3_000_000);
        ArbitraryDataFileRequestThread.getInstance().cancelDownload(video.signature58);
        assertEquals(0, countSearchesAfter(HOUR));

        // Nor does a player that is still open bring it back
        manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertEquals(0, countSearchesAfter(HOUR));
    }

    @Test
    public void testDownloadOfABlockedNameIsNotSearched() throws Exception {
        start(3_000_000);
        ResourceListManager.getInstance().addToList("blockedNames", "alice", false);
        try {
            assertEquals(0, countSearchesAfter(HOUR));
        } finally {
            ResourceListManager.getInstance().removeFromList("blockedNames", "alice", false);
        }
        assertEquals("It was given up", 0, countSearchesAfter(HOUR));
    }

    @Test
    public void testOldVersionIsNotSearched() throws Exception {
        start(3_000_000);
        PublishedVideo.publish("alice", "alice", "clip", PublishedVideo.createMp4(2_000_000, 1000, true));
        assertEquals(0, countSearchesAfter(HOUR));
        assertTrue(getDownloads().isEmpty());
    }

    @Test
    public void testNothingIsFetchedIfTheStorageIsFull() throws Exception {
        start(3_000_000);
        ArbitraryDataStorageManager storageManager = ArbitraryDataStorageManager.getInstance();
        Object capacity = FieldUtils.readField(storageManager, "storageCapacity", true);
        Object size = FieldUtils.readField(storageManager, "totalDirectorySize", true);
        try {
            FieldUtils.writeField(storageManager, "storageCapacity", 100_000_000L, true);
            FieldUtils.writeField(storageManager, "totalDirectorySize", 87_900_000L, true);
            assertEquals(0, countSearchesAfter(HOUR));
            FieldUtils.writeField(storageManager, "totalDirectorySize", 86_000_000L, true);
            assertEquals(1, countSearchesAfter(10 * SECOND));
        } finally {
            FieldUtils.writeField(storageManager, "storageCapacity", capacity, true);
            FieldUtils.writeField(storageManager, "totalDirectorySize", size, true);
        }
    }

    @Test
    public void testSearchWaitsForThePeers() throws Exception {
        // As after a break of the connection
        start(3_000_000);
        getHandshakedPeers().remove(peer);
        assertEquals(0, countSearchesAfter(HOUR));
        getHandshakedPeers().add(peer);
        assertEquals("At once, not after an hour", 1, countSearchesAfter(10 * SECOND));
    }

    @Test
    public void testNothingIsSearchedThatNobodyHas() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", PublishedVideo.createMp4(3_000_000, 1000, true));
        manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertEquals(0, countSearchesAfter(HOUR));
        video.putBackMetadata();
        assertEquals(0, countSearchesAfter(HOUR));
    }

    @Test
    public void testAnotherSearchCounts() throws Exception {
        PublishedVideo video = start(3_000_000);
        countSearchesAt(25 * SECOND);
        ArbitraryDataFileListManager.getInstance().broadcastFileListRequest(video.transactionData);
        assertEquals(1, searches.size());
        assertEquals("The replies to that one are on their way", 1, countSearchesAt(35 * SECOND));
        assertEquals(2, countSearchesAt(45 * SECOND));
    }

    @Test
    public void testSearchOfAShortFileHelped() throws Exception {
        PublishedVideo video = start(3_000_000);
        FieldUtils.writeField(manager.getRunning(Service.VIDEO, "alice", "clip"), "lastUsed", 0L, true);
        int count = countSearchesAfter(6 * HOUR);

        // Half of the five that were missing
        video.putBack(1);
        video.putBack(2);
        assertEquals("Not after an hour", count + 1, countSearchesAfter(50 * SECOND));
    }

    @Test
    public void testDownloadGoesOnAfterADeepSleep() throws Exception {
        // The computer was off, and the network time went on
        start(3_000_000);
        FieldUtils.writeField(manager.getRunning(Service.VIDEO, "alice", "clip"), "lastUsed", 0L, true);
        assertEquals(1, countSearchesAt(60 * HOUR));
        assertEquals(2, countSearchesAt(120 * HOUR));
    }

    @Test
    public void testDownloadThatFailsStopsNoOther() throws Exception {
        for (String identifier : new String[] {"clip1", "clip2", "clip3"}) {
            PublishedVideo video = PublishedVideo.publish("alice", "alice", identifier, PublishedVideo.createMp4(3_000_000, 1000, true));
            video.putBackAll();
            Files.delete(video.getChunkPath(4));
            manager.getOrStart(Service.VIDEO, "alice", identifier);
            if (!identifier.equals("clip2")) {
                Object download = getDownloads().get(Base58.encode(video.transactionData.getSignature()));
                FieldUtils.writeField(download, "transactionData", null, true);
            }
        }
        countSearchesAt(0);
        assertEquals(3, getDownloads().size());
        assertEquals(1, countSearchesAt(31 * SECOND));
        assertEquals(1, getDownloads().size());
    }

    @Test
    public void testAFewChunksPerSearchAreNoReasonToSearchAllTheTime() throws Exception {
        for (int perSearch : new int[] {1, 31}) {
            PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip" + perSearch, PublishedVideo.createMp4(100_000_000, 1000, true));
            startAndLeave(video, "clip" + perSearch);
            int before = searches.size();
            int chunk = 1;
            for (long end = time + HOUR; time < end; ) {
                int count = searches.size();
                if (countSearchesAt(time + 10 * SECOND) > count) {
                    for (int i = 0; i < perSearch && chunk < video.getChunkCount() - 1; i++) {
                        video.putBack(chunk++);
                    }
                }
            }
            int count = searches.size() - before;
            // After 30 s, 1, 2 and 4 min, then every 5 min
            assertTrue("Sent " + count + " with " + perSearch, count >= 7 && count <= 16);
            getDownloads().clear();
        }
    }

    @Test
    public void testSearchesOftenAgainOnceSomethingArrives() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", PublishedVideo.createMp4(35_000_000, 1000, true));
        startAndLeave(video, "clip");
        int count = countSearchesAfter(4 * HOUR);
        while (searches.size() == count) {
            countSearchesAt(time + 10 * SECOND);
        }
        assertEquals("Once an hour", count + 1, countSearchesAfter(50 * MINUTE));
        video.putBack(1);
        assertEquals("The peers are back", count + 2, countSearchesAfter(MINUTE));
        video.putBack(2);
        assertEquals(count + 3, countSearchesAfter(6 * MINUTE));
        // They are gone again
        int now = countSearchesAfter(2 * HOUR);
        assertTrue("Sent " + (now - count), now - count <= 8);
    }

    @Test
    public void testLeftDownloadsTakeTurns() throws Exception {
        List<PublishedVideo> videos = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            videos.add(PublishedVideo.publish("alice", "alice", "clip" + i, PublishedVideo.createMp4(20_000_000, 1000, true)));
            startAndLeave(videos.get(i), "clip" + i);
        }
        assertEquals("One at a time", 1, countSearchesAt(31 * SECOND));
        assertEquals(2, countSearchesAt(41 * SECOND));
        assertEquals(5, countSearchesAfter(30 * SECOND));

        // The first three get a chunk now and then, without a search: the others don't wait for them
        for (int chunk = 1; chunk < 10; chunk++) {
            for (int i = 0; i < 3; i++) {
                videos.get(i).putBack(chunk);
            }
            countSearchesAt(time + 10 * SECOND);
            countSearchesAt(time + 10 * SECOND);
        }
        List<Integer> inVain = new ArrayList<>();
        for (Object download : getDownloads().values()) {
            inVain.add((int) FieldUtils.readField(download, "searchesInVain", true));
        }
        inVain.sort(null);
        assertEquals(Arrays.asList(1, 1, 1, 3, 3), inVain);

        // While a player waits for another video, all of them wait
        int count = searches.size();
        ArbitraryDataStream stream = manager.getRunning(Service.VIDEO, "alice", "clip0");
        stream.setLastWanted(NTP.getTime() + 10 * MINUTE);
        FieldUtils.writeField(stream, "lastAwaited", System.currentTimeMillis(), true);
        assertTrue(stream.isAwaited());
        assertEquals(count, countSearchesAt(time + 10 * MINUTE));
        FieldUtils.writeField(stream, "lastAwaited", 0L, true);
        assertEquals(count + 1, countSearchesAt(time + 10 * SECOND));
    }

    @Test
    public void testLeftDownloadsShareTheQueueOfAPeer() throws Exception {
        List<PublishedVideo> videos = new ArrayList<>();
        int[] expected = {4, 4, 2, 2, 1, 1, 1, 1, 1, 1};
        for (int i = 0; i < 10; i++) {
            videos.add(PublishedVideo.publish("alice", "alice", "clip" + i, PublishedVideo.createMp4(1_000_000, 1000, true)));
            startAndLeave(videos.get(i), "clip" + i);
            for (PublishedVideo video : videos) {
                assertEquals((i + 1) + " videos", expected[i], manager.getMaxRequestsPerPeer(video.signature58));
            }
        }
        // Nothing arrives any more, so the next one that goes on has the queues for itself
        time += 40 * SECOND;
        countSearchesAt(time);
        assertEquals(4, manager.getMaxRequestsPerPeer(videos.get(0).signature58));
    }

    @Test
    public void testDownloadThatCannotBeStreamedIsOpenAsLongAsItsPage() throws Exception {
        PublishedVideo video = start(3_000_000);
        ArbitraryDataStream stream = manager.getRunning(Service.VIDEO, "alice", "clip");
        stream.end(ArbitraryDataStream.State.ENDED);
        FieldUtils.writeField(stream, "lastUsed", System.currentTimeMillis() - 11 * MINUTE, true);
        assertEquals(4, manager.getMaxRequestsPerPeer(video.signature58));
        assertFalse("The page asks for the status", manager.getRunning(Service.VIDEO, "alice", "clip").canStart());
        assertEquals(Integer.MAX_VALUE, manager.getMaxRequestsPerPeer(video.signature58));
        manager.cleanup(System.currentTimeMillis());
        assertEquals("It is kept", stream, manager.getRunning(Service.VIDEO, "alice", "clip"));

        // But one whose data was deleted goes, so that it can be started again
        stream.end(ArbitraryDataStream.State.CANCELLED);
        FieldUtils.writeField(stream, "state", ArbitraryDataStream.State.CANCELLED, true);
        FieldUtils.writeField(stream, "lastUsed", System.currentTimeMillis() - MINUTE, true);
        assertFalse(stream.canStart());
        manager.cleanup(System.currentTimeMillis());
        assertNull(manager.getRunning(Service.VIDEO, "alice", "clip"));
    }

    @Test
    public void testDownloadWithoutAChunkIsForgotten() throws Exception {
        PublishedVideo.publish("alice", "alice", "clip", PublishedVideo.createMp4(3_000_000, 1000, true));
        manager.getOrStart(Service.VIDEO, "alice", "clip");
        FieldUtils.writeField(manager.getRunning(Service.VIDEO, "alice", "clip"), "lastUsed", 0L, true);
        countSearchesAfter(59 * MINUTE);
        assertEquals(1, getDownloads().size());
        assertEquals(0, countSearchesAfter(2 * MINUTE));
        assertTrue(getDownloads().isEmpty());
    }

    @Test
    public void testDeletedChunksCanArriveAgain() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", PublishedVideo.createMp4(3_000_000, 1000, true));
        startAndLeave(video, "clip");
        for (int chunk : new int[] {1, 2, 3}) {
            video.putBack(chunk);
        }
        int count = countSearchesAfter(6 * HOUR);
        for (int chunk : new int[] {1, 2, 3}) {
            Files.delete(video.getChunkPath(chunk));
        }
        countSearchesAt(time + 10 * SECOND);
        for (int chunk : new int[] {1, 2, 3}) {
            video.putBack(chunk);
        }
        assertEquals("Not after an hour", count + 1, countSearchesAfter(MINUTE));
    }

    @Test
    public void testLeftDownloadGoesOnSlowerWithoutItsStream() throws Exception {
        PublishedVideo video = start(3_000_000);
        assertEquals(Integer.MAX_VALUE, manager.getMaxRequestsPerPeer(video.signature58));
        manager.cleanup(System.currentTimeMillis() + 11 * MINUTE);
        assertNull(manager.getRunning(Service.VIDEO, "alice", "clip"));
        assertEquals(4, manager.getMaxRequestsPerPeer(video.signature58));
        assertEquals("Its download goes on", 1, countSearchesAfter(40 * SECOND));
        video.putBackAll();
        countSearchesAfter(40 * SECOND);
        assertEquals("Another resource", Integer.MAX_VALUE, manager.getMaxRequestsPerPeer(video.signature58));
    }

    @Test
    public void testManyDownloads() throws Exception {
        PublishedVideo video = start(3_000_000);
        StartedDownloads downloads = new StartedDownloads();
        FieldUtils.writeField(manager, "startedDownloads", downloads, true);
        for (int i = 0; i < 101; i++) {
            ArbitraryTransactionData transactionData = mock(ArbitraryTransactionData.class);
            when(transactionData.getSignature()).thenReturn(Arrays.copyOf(new byte[] {(byte) (i + 1)}, 64));
            when(transactionData.getData()).thenReturn(new byte[32]);
            downloads.add(i == 50 ? video.transactionData : transactionData, i == 50 ? 0 : 1000 + i);
        }
        assertEquals(100, getDownloads().size());
        assertFalse("The oldest one", getDownloads().containsKey(video.signature58));
    }

    @Test
    public void testArrivedChunksAreDecodedWhileItIsOpen() throws Exception {
        byte[] content = PublishedVideo.createMp4(5_000_000, 1000, true);
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", content);
        video.putBackMetadata();
        for (int chunk : new int[] {0, 1, 2, 9}) {
            video.putBack(chunk);
        }
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        manager.decodeArrived();
        assertEquals("Nobody read from it yet", ArbitraryDataStream.State.OPENING, stream.getState());
        assertTrue(stream.canStart());

        video.putBack(3);
        video.putBack(4);
        manager.decodeArrived();
        long available = stream.awaitBytes(0, 0, waitingRequests);
        assertTrue("Decoded " + available, available > 4 * 512 * 1024 && available <= 5 * 512 * 1024);

        // Nobody has it open
        video.putBack(5);
        FieldUtils.writeField(stream, "lastUsed", System.currentTimeMillis() - 61 * SECOND, true);
        manager.decodeArrived();
        assertEquals(available, FieldUtils.readField(stream, "available", true));

        // Then the build has nothing left to decode
        assertTrue(stream.canStart());
        video.putBackAll();
        manager.decodeArrived();
        assertEquals((long) content.length, FieldUtils.readField(stream, "available", true));
        assertSameBytes(content, readAll(stream, waitingRequests));
    }

    @Test
    public void testDecodingAheadLeavesFreeSpace() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", PublishedVideo.createMp4(5_000_000, 1000, true));
        video.putBackMetadata();
        video.putBack(0);
        video.putBack(9);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertFalse(stream.canStart());
        long available = (long) FieldUtils.readField(stream, "available", true);
        assertTrue(available > 0);
        long needed = 1024 * 1024 * 1024L + video.transactionData.getSize();
        AtomicLong usableSpace = new AtomicLong(needed);
        changeUsableSpace(stream, usableSpace);
        video.putBack(1);
        manager.decodeArrived();
        assertEquals("Only what a player reads", available, FieldUtils.readField(stream, "available", true));
        assertTrue(stream.isActive());

        usableSpace.set(needed + 1);
        manager.decodeArrived();
        assertTrue((long) FieldUtils.readField(stream, "available", true) > available);
    }

    @Test
    public void testLoadedPartsOfADeflatedVideo() throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", PublishedVideo.createMp4(5_000_000, 1000, true));
        assertEquals(10, video.getChunkCount());
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertNull(stream.getLoadedParts());
        video.putBackMetadata();
        video.putBack(9);
        assertFalse(stream.areChunksThere()); // Reads the list of chunks
        assertEquals("What comes later can't be read alone", "", describe(stream));

        video.putBack(0);
        assertFalse(stream.canStart());
        assertEquals("0-10", describe(stream));
        for (int chunk : new int[] {1, 2, 5}) {
            video.putBack(chunk);
        }
        manager.decodeArrived();
        assertEquals("0-31", describe(stream));
        video.putBack(3);
        video.putBack(4);
        manager.decodeArrived();
        assertEquals("0-63", describe(stream));

        video.putBackAll();
        manager.decodeArrived();
        assertEquals("0-100", describe(stream));
        stream.takeOutput();
        assertEquals(ArbitraryDataStream.State.TAKEN, stream.getState());
        assertEquals("The build has it", "0-100", describe(stream));
        stream.end(ArbitraryDataStream.State.ENDED);
        assertNull(stream.getLoadedParts());
    }

    @Test
    public void testLoadedPartsOfAStoredVideo() throws Exception {
        PublishedVideo video = PublishedVideo.publishStored("alice", "alice", "clip", PublishedVideo.createMp4(5_000_000, 1000, true));
        video.putBackMetadata();
        video.putBack(0);
        video.putBack(9);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertFalse(stream.canStart());
        assertEquals("The last chunk is a shorter one", "0-10 94-100", describe(stream));
        for (int chunk : new int[] {1, 5, 6}) {
            video.putBack(chunk);
        }
        assertEquals("0-21 52-73 94-100", describe(stream));
        manager.decodeArrived();
        assertEquals("0-21 52-73 94-100", describe(stream));
        video.putBackAll();
        assertEquals("0-100", describe(stream));
    }

    @Test
    public void testItsThreadRunsOnlyIfStreamingIsOn() throws Exception {
        changeSetting("qdnStreamingEnabled", false);
        manager.start();
        assertNull(FieldUtils.readField(manager, "scheduler", true));

        changeSetting("qdnStreamingEnabled", true);
        manager.start();
        ScheduledExecutorService scheduler = (ScheduledExecutorService) FieldUtils.readField(manager, "scheduler", true);
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", PublishedVideo.createMp4(3_000_000, 1000, true));
        video.putBackMetadata();
        for (int chunk : new int[] {0, 1, 2, 5}) {
            video.putBack(chunk);
        }
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", "clip");
        assertTrue(stream.canStart());
        long available = (long) FieldUtils.readField(stream, "available", true);
        video.putBack(3);
        for (int i = 0; i < 50 && (long) FieldUtils.readField(stream, "available", true) == available; i++) {
            Thread.sleep(100);
        }
        assertTrue((long) FieldUtils.readField(stream, "available", true) > available);
        manager.shutdown();
        assertTrue(scheduler.isShutdown());
        assertTrue(getDownloads().isEmpty());
    }

    /** Somebody plays it, and the first chunk has arrived. */
    @Test
    public void testPlayedFileIsFetchedLikeAVideo() throws Exception {
        PublishedVideo song = publishSong();
        assertNull("Most files aren't played", manager.getOrStart(Service.FILE, "alice", "song"));
        assertFalse(manager.isPlayed(song.signature58));

        ArbitraryDataStream stream = manager.getOrStart(Service.FILE, "alice", "song", true);
        assertTrue(manager.isPlayed(song.signature58));
        assertTrue(stream.awaitOpen(1000, 1000, waitingRequests));
        int count = countSearchesAt(0);
        assertEquals(count + 1, countSearchesAt(31 * SECOND));
        assertEquals(1, getDownloads().size());

        forgetStream("song");
        assertTrue("Its download goes on without the player", manager.isPlayed(song.signature58));
    }

    @Test
    public void testOtherFileIsNotFetchedLikeAVideo() throws Exception {
        byte[] content = PublishedVideo.createMp4(3_000_000, 1000, true);
        System.arraycopy("PK\3\4book".getBytes(), 0, content, 0, 8);
        PublishedVideo book = PublishedVideo.publish("alice", "alice", Service.FILE, "book", content, ArbitraryDataFile.CHUNK_SIZE);
        book.putBackMetadata();
        book.putBack(0);
        book.putBack(book.getChunkCount() - 1);
        ArbitraryDataStream stream = manager.getOrStart(Service.FILE, "alice", "book", true);
        assertTrue("Nobody knows yet", manager.isPlayed(book.signature58));
        assertFalse(stream.awaitOpen(1000, 1000, waitingRequests));
        assertEquals(ArbitraryDataStream.State.ENDED, stream.getState());
        assertFalse(manager.isPlayed(book.signature58));

        // (The search that every file gets when it is asked for)
        int count = countSearchesAt(0);
        assertTrue("Sent " + count, count <= 1);
        assertTrue(getDownloads().isEmpty());
        assertEquals(count, countSearchesAt(HOUR));
        assertFalse(manager.isPlayed(book.signature58));
        assertEquals(stream, manager.getOrStart(Service.FILE, "alice", "book", true));
        assertTrue("It has ended", getDownloads().isEmpty());
    }

    /** Its first request starts it again, and then it isn't held back as something that nobody has open. */
    @Test
    public void testPlayedFileThatIsAskedForAgain() throws Exception {
        PublishedVideo song = publishSong();
        manager.getOrStart(Service.FILE, "alice", "song", true).awaitOpen(1000, 1000, waitingRequests);
        forgetStream("song");
        assertTrue(manager.getMaxRequestsPerPeer(song.signature58) < 10);
        assertNotNull(manager.getOrStart(Service.FILE, "Alice", "song"));
        assertEquals(Integer.MAX_VALUE, manager.getMaxRequestsPerPeer(song.signature58));
        assertNull("Another one", manager.getOrStart(Service.FILE, "alice", "default"));
    }

    /** Its stream is ended, and only then removed: another thread may look in between. */
    @Test
    public void testPlayedFileWhoseStreamEndsRightNow() throws Exception {
        PublishedVideo song = publishSong();
        ArbitraryDataStream stream = manager.getOrStart(Service.FILE, "alice", "song", true);
        assertTrue(stream.awaitOpen(1000, 1000, waitingRequests));
        FieldUtils.writeField(stream, "lastUsed", 0L, true);
        assertTrue(stream.expire(System.currentTimeMillis()));
        manager.continueDownloads();
        manager.cleanup(System.currentTimeMillis() + HOUR);
        assertTrue(manager.isPlayed(song.signature58));
    }

    /** Nobody had it, so it isn't known what it is: when it is downloaded later, that goes on as for any other file. */
    @Test
    public void testFileThatNeverArrived() throws Exception {
        PublishedVideo song = PublishedVideo.publish("alice", "alice", Service.FILE, "song", PublishedVideo.createMp4(3_000_000, 1000, true),
                ArbitraryDataFile.CHUNK_SIZE);
        ArbitraryDataStream stream = manager.getOrStart(Service.FILE, "alice", "song", true);
        assertFalse(stream.awaitOpen(100, 100, waitingRequests));
        assertTrue(manager.isPlayed(song.signature58));
        forgetStream("song");
        assertFalse(manager.isPlayed(song.signature58));
        assertEquals(Integer.MAX_VALUE, manager.getMaxRequestsPerPeer(song.signature58));
        assertNull(manager.getOrStart(Service.FILE, "alice", "song"));
    }

    private static PublishedVideo publishSong() throws Exception {
        PublishedVideo song = PublishedVideo.publish("alice", "alice", Service.FILE, "song", PublishedVideo.createMp4(3_000_000, 1000, true),
                ArbitraryDataFile.CHUNK_SIZE);
        song.putBackMetadata();
        song.putBack(0);
        song.putBack(song.getChunkCount() - 1);
        return song;
    }

    private void forgetStream(String identifier) throws Exception {
        FieldUtils.writeField(manager.getRunning(Service.FILE, "alice", identifier), "lastUsed", 0L, true);
        manager.cleanup(System.currentTimeMillis());
        assertNull(manager.getRunning(Service.FILE, "alice", identifier));
    }

    private PublishedVideo start(int size) throws Exception {
        PublishedVideo video = PublishedVideo.publish("alice", "alice", "clip", PublishedVideo.createMp4(size, 1000, true));
        video.putBackMetadata();
        video.putBack(0);
        assertFalse(Files.exists(video.getChunkPath(1)));
        manager.getOrStart(Service.VIDEO, "alice", "clip");
        countSearchesAt(0);
        return video;
    }

    /** The same, and its player is closed. */
    private void startAndLeave(PublishedVideo video, String identifier) throws Exception {
        video.putBackMetadata();
        video.putBack(0);
        ArbitraryDataStream stream = manager.getOrStart(Service.VIDEO, "alice", identifier);
        FieldUtils.writeField(stream, "lastUsed", 0L, true);
        countSearchesAt(time);
    }

    /** All that were sent so far, after the regular check at this time. */
    private int countSearchesAt(long time) {
        this.time = time;
        NTP.setFixedOffset(Settings.getInstance().getTestNtpOffset() + time);
        manager.continueDownloads();
        return searches.size();
    }

    /** The same with a check every 10 seconds until then. */
    private int countSearchesAfter(long duration) {
        long end = time + duration;
        while (time < end) {
            countSearchesAt(time + 10 * SECOND);
        }
        return searches.size();
    }

    private static void changeUsableSpace(ArbitraryDataStream stream, AtomicLong usableSpace) throws Exception {
        File realFolder = ((Path) FieldUtils.readField(stream, "folder", true)).toFile();
        Path folder = mock(Path.class);
        when(folder.toFile()).thenReturn(new File(realFolder.getPath()) {
            @Override
            public long getUsableSpace() {
                return usableSpace.get();
            }
        });
        FieldUtils.writeField(stream, "folder", folder, true);
    }

    private static String describe(ArbitraryDataStream stream) {
        return stream.getLoadedParts().stream()
                .map((LoadedPart part) -> Math.round(part.from) + "-" + Math.round(part.to))
                .collect(Collectors.joining(" "));
    }

    private Map<?, ?> getDownloads() throws Exception {
        return (Map<?, ?>) FieldUtils.readField(FieldUtils.readField(manager, "startedDownloads", true), "downloads", true);
    }

    private static List<Peer> getHandshakedPeers() throws Exception {
        return (List<Peer>) FieldUtils.readField(NetworkData.getInstance(), "handshakedPeers", true);
    }

    private static Map<String, PeerSendManager> getSendManagers() throws Exception {
        return (Map<String, PeerSendManager>) FieldUtils.readField(PeerSendManagement.getInstance(), "peerSendManagers", true);
    }

    /** Not connected to anything. */
    private static class FakePeer extends Peer {
        FakePeer() {
            super(new PeerData(PeerAddress.fromString("127.0.0.9:12392"), 0L, "test"), Peer.NETWORKDATA);
        }

        @Override
        public Handshake getHandshakeStatus() {
            return Handshake.COMPLETED;
        }

        @Override
        public InetSocketAddress getResolvedAddress() {
            return new InetSocketAddress("127.0.0.9", 12392);
        }
    }

}
