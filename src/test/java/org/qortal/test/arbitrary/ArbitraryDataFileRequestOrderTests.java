package org.qortal.test.arbitrary;

import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.qortal.arbitrary.ArbitraryDataFile;
import org.qortal.arbitrary.misc.Service;
import org.qortal.block.BlockChain;
import org.qortal.block.GenesisBlock;
import org.qortal.controller.Controller;
import org.qortal.controller.arbitrary.ArbitraryDataFileListManager;
import org.qortal.controller.arbitrary.ArbitraryDataFileManager;
import org.qortal.controller.arbitrary.ArbitraryDataFileRequestThread;
import org.qortal.controller.arbitrary.ArbitraryDataStream;
import org.qortal.controller.arbitrary.ArbitraryDataStreamManager;
import org.qortal.crypto.Crypto;
import org.qortal.data.arbitrary.ArbitraryFileListResponseInfo;
import org.qortal.data.network.PeerData;
import org.qortal.data.transaction.ArbitraryTransactionData;
import org.qortal.data.transaction.BaseTransactionData;
import org.qortal.list.ResourceListManager;
import org.qortal.network.Handshake;
import org.qortal.network.MessageFactory;
import org.qortal.network.NetworkData;
import org.qortal.network.Peer;
import org.qortal.network.PeerAddress;
import org.qortal.network.PeerList;
import org.qortal.network.PeerSendManagement;
import org.qortal.network.PeerSendManager;
import org.qortal.network.message.GenericUnknownMessage;
import org.qortal.network.message.Message;
import org.qortal.network.message.MessageException;
import org.qortal.network.message.MessageType;
import org.qortal.repository.Repository;
import org.qortal.repository.RepositoryFactory;
import org.qortal.repository.RepositoryManager;
import org.qortal.repository.TransactionRepository;
import org.qortal.settings.Settings;
import org.qortal.utils.ArbitraryTransactionUtils;
import org.qortal.utils.Base58;
import org.qortal.utils.NTP;
import org.qortal.utils.Triple;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Security;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/**
 * Which chunk requests ArbitraryDataFileRequestThread.sendBatchForSignature sends in one tick, and in
 * what order: nothing but the metadata until the metadata file is on disk (for 5 s at most, and not
 * for a single data file), then the last chunk, then the others in file order.
 *
 * No Core, no DB, no network: the request thread and the file manager are fresh instances with their
 * schedulers stopped, the batch holds the transaction data, and each fake peer has a recording
 * PeerSendManager in PeerSendManagement's map.
 */
public class ArbitraryDataFileRequestOrderTests {

    private static final int CHUNK_COUNT = 40;
    private static final int WINDOW = 4;  // Requests a peer gets at first
    private static final int WINDOW_FOR_PLAYERS = 8;  // The same if a player waits
    private static final List<String> CHUNKS58 = IntStream.range(0, CHUNK_COUNT)
            .mapToObj(index -> Base58.encode(Crypto.digest(chunk(index)))).collect(Collectors.toList());

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private Object oldSettings;
    private Object oldFileManager;
    private Object oldOffset;
    private Object oldOffsetSet;
    private final List<Runnable> restore = new ArrayList<>();  // What prepareNetwork() changed
    private long offset = 0L;

    private ArbitraryDataFileRequestThread requests;
    private ArbitraryDataFileManager files;
    private final List<FakePeer> peers = new ArrayList<>();
    private int unsentSearches = 0;
    private List<Integer> readChunks = Collections.emptyList();  // Where players read that have jumped ahead
    private final List<RecordingSendManager> sendManagers = new ArrayList<>();

    private final byte[] signature = new byte[64];
    private String signature58;
    private final List<String> chunks58 = new ArrayList<>(CHUNKS58);  // file order
    private byte[] metadataBytes;
    private String metadata58;
    private Service service = Service.VIDEO;
    private int size = CHUNK_COUNT * ArbitraryDataFile.CHUNK_SIZE;
    private Step whenReadFromRepository = () -> {};

    private interface Step {
        void run() throws Exception;
    }

    @Before
    public void setUp() throws Exception {
        // The singleton's scheduler starts at class load. Stop it while NTP has no time yet,
        // so it never reaches NetworkData.
        stopSchedulers(ArbitraryDataFileRequestThread.getInstance());

        oldSettings = read(Settings.class, "instance");
        oldFileManager = read(ArbitraryDataFileManager.class, "instance");
        oldOffset = read(NTP.class, "offset");
        oldOffsetSet = read(NTP.class, "isOffsetSet");

        Settings settings = construct(Settings.class);
        write(Settings.class, "instance", settings);
        write(settings, "dataPath", temporaryFolder.newFolder("data").getAbsolutePath());
        write(settings, "tempDataPath", temporaryFolder.newFolder("temp").getAbsolutePath());
        NTP.setFixedOffset(0L);

        write(ArbitraryDataFileManager.class, "instance", null);
        files = ArbitraryDataFileManager.getInstance();
        stopSchedulers(files);
        requests = construct(ArbitraryDataFileRequestThread.class);
        stopSchedulers(requests);

        Arrays.fill(signature, (byte) 9);
        signature58 = Base58.encode(signature);
        String json = chunks58.stream().map(h -> "\"" + h + "\"")
                .collect(Collectors.joining(",", "{\"chunks\":[", "],\"files\":[]}"));
        metadataBytes = json.getBytes(StandardCharsets.UTF_8);
        metadata58 = Base58.encode(Crypto.digest(metadataBytes));
    }

    @After
    public void tearDown() throws Exception {
        Map<?, ?> managers = (Map<?, ?>) read(PeerSendManagement.getInstance(), "peerSendManagers");
        for (FakePeer peer : peers) {
            managers.remove(peer.toString());
        }
        for (RecordingSendManager manager : sendManagers) {
            manager.shutdown();
        }
        Collections.reverse(restore);
        restore.forEach(Runnable::run);
        if (requests != null) stopSchedulers(requests);
        if (files != null) stopSchedulers(files);
        write(ArbitraryDataFileManager.class, "instance", oldFileManager);
        write(Settings.class, "instance", oldSettings);
        write(NTP.class, "offset", oldOffset);
        write(NTP.class, "isOffsetSet", oldOffsetSet);
    }

    @Test
    public void metadataMissingSendsOnlyTheMetadataRequest() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        Object batch = batch(transaction(true));
        addPending(batch, metadata58, peer);
        addChunks(batch, peer);

        send(batch, peer);

        assertEquals(Collections.singletonList(metadata58), sendManager(peer).hashes);
        assertEquals(CHUNK_COUNT + 1, pending(batch).size());
    }

    @Test
    public void metadataMissingAndInFlightSendsNothing() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        Object batch = batch(transaction(true));
        addPending(batch, metadata58, peer);
        addChunks(batch, peer);
        files.arbitraryDataFileRequests.put(metadata58, NTP.getTime());

        send(batch, peer);

        assertTrue(sendManager(peer).hashes.isEmpty());
        assertEquals(CHUNK_COUNT + 1, pending(batch).size());
    }

    @Test
    public void metadataMissingAndNotOfferedSendsNothing() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        Object batch = batch(transaction(true));
        addChunks(batch, peer);

        send(batch, peer);

        assertTrue(sendManager(peer).hashes.isEmpty());
        assertEquals(CHUNK_COUNT, pending(batch).size());
        for (String hash58 : chunks58) {
            assertTrue(files.getTriedPeersForChunk(signature58, hash58).isEmpty());
        }
    }

    @Test
    public void slowMetadataDoesNotBlockTheOtherChunks() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        Object batch = batch(transaction(true), NTP.getTime() - 6_000L);
        addChunks(batch, peer);
        addPending(batch, metadata58, peer);

        send(batch, peer);

        assertEquals(WINDOW, sendManager(peer).hashes.size());
        assertEquals(metadata58, sendManager(peer).hashes.get(0));
    }

    @Test
    public void metadataDoesNotCountAsAQuickChunk() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        request(peer, metadata58);
        files.setMetadataHashForSignature(signature, Base58.decode(metadata58)); // So that no DB is needed
        files.receivedArbitraryDataFile(peer, new ArbitraryDataFile(metadataBytes, signature, false));
        assertFalse(files.getChunkRequests().isRequested(metadata58, address(peer)));
        assertEquals(WINDOW, files.getChunkRequests().getRoom(signature58, address(peer)));
    }

    @Test
    public void singleDataFileDoesNotWaitForItsMetadata() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        ArbitraryTransactionData transaction = transaction(true, ArbitraryDataFile.CHUNK_SIZE);
        String data58 = Base58.encode(transaction.getData());
        Object batch = batch(transaction);
        for (int index = 0; index < 10; index++) {  // These aren't part of it
            addPending(batch, chunks58.get(index), peer);
        }
        addPending(batch, data58, peer);
        addPending(batch, metadata58, peer);

        send(batch, peer);
        assertEquals(Arrays.asList(metadata58, data58), sendManager(peer).hashes);
        assertEquals(Set.of(metadata58, data58), pending(batch).keySet());

        // Two chunks have an order
        FakePeer other = addPeer("127.0.0.2");
        batch = batch(transaction(true, ArbitraryDataFile.CHUNK_SIZE + 1));
        addPending(batch, chunks58.get(0), other);
        send(batch, other);
        assertTrue(sendManager(other).hashes.isEmpty());
        assertEquals(1, pending(batch).size());
    }

    @Test
    public void singleDataFileIsAskedFromTwoPeers() throws Exception {
        FakePeer first = addPeer("127.0.0.1");
        FakePeer second = addPeer("127.0.0.2");
        FakePeer third = addPeer("127.0.0.3");
        metadataBytes = "{\"chunks\":[],\"files\":[]}".getBytes(StandardCharsets.UTF_8);
        metadata58 = Base58.encode(Crypto.digest(metadataBytes));
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true, 400_000));
        String data58 = Base58.encode(transaction(true).getData());
        addPending(batch, data58, first, second, third);
        send(batch, first, second, third);
        assertEquals(Arrays.asList(data58, data58), askedOf(first, second, third));
    }

    @Test
    public void idlePeerTakesOverTheLastChunks() throws Exception {
        service = Service.DOCUMENT;  // So that only this rule applies
        FakePeer slow = addPeer("127.0.0.1");
        FakePeer dead = addPeer("127.0.0.2");
        FakePeer quick = addPeer("127.0.0.3");
        FakePeer second = addPeer("127.0.0.4");
        FakePeer unknown = addPeer("127.0.0.5");
        FakePeer[] all = {slow, dead, quick, second, unknown};
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        for (int index = 10; index < 18; index++) {
            addPending(batch, chunks58.get(index), index % 2 == 0 ? slow : dead);
        }
        addPending(batch, chunks58.get(4), quick);
        addPending(batch, chunks58.get(3), second);
        send(batch, all);
        advance(500L);
        receive(batch, 4, quick);
        receive(batch, 3, second);

        // The others have the open chunks too, but it is early
        for (int index = 10; index < 18; index++) {
            addPending(batch, chunks58.get(index), unknown, quick);
        }
        advance(1_500L);
        send(batch, all);
        assertEquals(1, sendManager(quick).hashes.size());

        // Chunk 1 is still to be asked for: that goes first
        advance(1_100L);
        addPending(batch, chunks58.get(1), quick);
        send(batch, all);
        assertEquals(Arrays.asList(chunks58.get(4), chunks58.get(1)), sendManager(quick).hashes);
        send(batch, all);
        assertEquals(2, sendManager(quick).hashes.size());

        // Now it has nothing else to do, and room for six
        advance(500L);
        receive(batch, 1, quick);
        send(batch, all);
        assertEquals(chunks58.subList(10, 16), sendManager(quick).hashes.subList(2, sendManager(quick).hashes.size()));
        assertTrue(sendManager(unknown).hashes.isEmpty());  // It never sent anything

        // The slow peer's copy is still welcome, and nobody is asked for the same chunk a third time
        receive(batch, 10, slow);
        for (int index = 11; index < 18; index++) {
            ((List<PeerData>) read(pending(batch).get(chunks58.get(index)), "availablePeers")).add(second.getPeerData());
        }
        advance(5_000L);
        send(batch, all);
        assertEquals(chunks58.subList(16, 18), sendManager(second).hashes.subList(1, sendManager(second).hashes.size()));
        assertEquals(8, sendManager(quick).hashes.size());
        assertEquals(4, sendManager(slow).hashes.size());
        assertTrue(files.getChunkRequests().isRequested(chunks58.get(11), address(quick)));
        assertTrue(files.arbitraryDataFileRequests.containsKey(chunks58.get(11)));
    }

    @Test
    public void onlyOneIdlePeerTakesOverAChunk() throws Exception {
        service = Service.DOCUMENT;  // So that only this rule applies
        FakePeer slow = addPeer("127.0.0.1");
        FakePeer quick = addPeer("127.0.0.2");
        FakePeer second = addPeer("127.0.0.3");
        FakePeer[] all = {slow, quick, second};
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addPending(batch, chunks58.get(1), slow);
        addPending(batch, chunks58.get(2), quick);
        addPending(batch, chunks58.get(3), second);
        send(batch, all);
        addPending(batch, chunks58.get(1), all);
        advance(500L);
        receive(batch, 2, quick);
        receive(batch, 3, second);
        advance(3_000L);
        send(batch, all);
        send(batch, all);
        assertEquals(1, sendManager(quick).hashes.size() + sendManager(second).hashes.size() - 2);
    }

    @Test
    public void idlePeerTakesOverNoMoreThanItsWindow() throws Exception {
        service = Service.DOCUMENT;  // So that only this rule applies
        FakePeer slow = addPeer("127.0.0.1");
        FakePeer other = addPeer("127.0.0.2");
        FakePeer quick = addPeer("127.0.0.3");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        for (int index = 10; index < 18; index++) {
            addPending(batch, chunks58.get(index), index % 2 == 0 ? slow : other);
        }
        addPending(batch, chunks58.get(4), quick);
        send(batch, slow, other, quick);
        for (int index = 10; index < 18; index++) {
            addPending(batch, chunks58.get(index), slow, other, quick);
        }
        advance(500L);
        receive(batch, 4, quick);
        advance(3_000L);
        send(batch, slow, other, quick);
        assertEquals(chunks58.subList(10, 15), sendManager(quick).hashes.subList(1, sendManager(quick).hashes.size()));
    }

    @Test
    public void anotherPeerTakesOverWhatTheFirstOneCouldntBeAskedFor() throws Exception {
        service = Service.DOCUMENT;  // So that only this rule applies
        FakePeer slow = addPeer("127.0.0.1");
        FakePeer far = addPeer("127.0.0.2", 55_000);  // Not more than two minutes of work: three chunks
        FakePeer second = addPeer("127.0.0.3");
        FakePeer[] all = {slow, far, second};
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        for (int index = 10; index < 14; index++) {
            addPending(batch, chunks58.get(index), slow);
        }
        addPending(batch, chunks58.get(3), far);
        addPending(batch, chunks58.get(4), second);
        send(batch, all);
        for (int index = 10; index < 14; index++) {
            addPending(batch, chunks58.get(index), far, second);
        }
        advance(500L);
        receive(batch, 3, far);
        receive(batch, 4, second);
        advance(3_000L);
        send(batch, all);
        assertEquals(chunks58.subList(10, 13), sendManager(far).hashes.subList(1, sendManager(far).hashes.size()));
        send(batch, all);
        assertEquals(Arrays.asList(chunks58.get(4), chunks58.get(13)), sendManager(second).hashes);
        assertEquals(4, sendManager(far).hashes.size());
    }

    @Test
    public void peerBusyWithAnotherResourceDoesntTakeOver() throws Exception {
        service = Service.DOCUMENT;  // So that only this rule applies
        FakePeer slow = addPeer("127.0.0.1");
        FakePeer quick = addPeer("127.0.0.2");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addPending(batch, chunks58.get(1), slow);
        addPending(batch, chunks58.get(2), quick);
        send(batch, slow, quick);
        addPending(batch, chunks58.get(1), slow, quick);
        advance(500L);
        receive(batch, 2, quick);
        for (int i = 0; i < 4; i++) {
            files.recordChunkRequested("other chunk " + i, "other resource", address(quick), 1, NTP.getTime());
        }
        advance(3_000L);
        send(batch, slow, quick);
        assertEquals(1, sendManager(quick).hashes.size());

        files.getChunkRequests().onReceived("other chunk 0", "other resource", address(quick), true, NTP.getTime());
        send(batch, slow, quick);
        assertEquals(chunks58.get(1), sendManager(quick).hashes.get(1));
    }

    @Test
    public void slowPeerIsntMeasuredByTheRequestToAnother() throws Exception {
        FakePeer slow = addPeer("127.0.0.1", null);
        FakePeer quick = addPeer("127.0.0.2", null);
        files.setMetadataHashForSignature(signature, Base58.decode(metadata58)); // So that no DB is needed
        request(slow, chunks58.get(1));
        advance(3_600L);
        request(quick, chunks58.get(1));
        advance(100L);
        files.receivedArbitraryDataFile(slow, new ArbitraryDataFile(chunk(1), signature, false));
        assertEquals(3_700.0, slow.getDownloadSpeedTracker().getLatestRoundTripTime(), 500.0);

        // Its own request was given up, only the other peer's is open
        FakePeer late = addPeer("127.0.0.3", null);
        request(late, chunks58.get(4));
        expireRequests();
        request(quick, chunks58.get(4));
        advance(100L);
        files.receivedArbitraryDataFile(late, new ArbitraryDataFile(chunk(4), signature, false));
        assertNull(late.getDownloadSpeedTracker().getLatestRoundTripTime());

        request(quick, chunks58.get(2));
        advance(700L);
        files.receivedArbitraryDataFile(quick, new ArbitraryDataFile(chunk(2), signature, false));
        assertEquals(700.0, quick.getDownloadSpeedTracker().getLatestRoundTripTime(), 500.0);

        // Nobody else was asked: that was a late answer
        request(slow, chunks58.get(3));
        expireRequests(16_000L);
        assertFalse(files.getChunkRequests().isRequested(chunks58.get(3), address(slow)));
        files.receivedArbitraryDataFile(slow, new ArbitraryDataFile(chunk(3), signature, false));
        assertEquals(0.3 * 16_000 + 0.7 * 3_700, slow.getDownloadSpeedTracker().getLatestRoundTripTime(), 500.0);
    }

    @Test
    public void chunkRequestedAgainWhileALateAnswerArrivesIsntStuck() throws Exception {
        FakePeer late = addPeer("127.0.0.1");
        FakePeer other = addPeer("127.0.0.2");
        String hash58 = chunks58.get(1);
        request(late, hash58);
        expireRequests();

        // The batch asks the other peer right after the mark is gone
        files.arbitraryDataFileRequests = new ConcurrentHashMap<>() {
            @Override
            public Long remove(Object key) {
                Long value = super.remove(key);
                request(other, hash58);
                return value;
            }
        };
        files.receivedArbitraryDataFile(late, new ArbitraryDataFile(chunk(1), signature, false) {
            @Override
            public boolean validateHash(byte[] hash) {
                return false;  // So the chunk is still needed
            }
        });
        assertTrue(files.arbitraryDataFileRequests.containsKey(hash58));
        assertTrue(files.getChunkRequests().isRequested(hash58, address(other)));
    }

    @Test
    public void chunkGivenUpMeanwhileIsNotTakenOver() throws Exception {
        service = Service.DOCUMENT;  // So that only this rule applies
        FakePeer slow = addPeer("127.0.0.1");
        FakePeer quick = addPeer("127.0.0.2");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addPending(batch, chunks58.get(4), quick);
        send(batch, slow, quick);
        for (int index : new int[] {5, 6}) {
            addPending(batch, chunks58.get(index), slow);
        }
        send(batch, slow, quick);
        for (int index : new int[] {5, 6}) {
            addPending(batch, chunks58.get(index), slow, quick);
        }
        advance(3_500L);
        receive(batch, 4, quick);
        advance(100L);

        // The one after it arrives, or is given up, while the first one is queued
        sendManager(quick).whenQueued = hash58 -> files.arbitraryDataFileRequests.remove(chunks58.get(6));
        send(batch, slow, quick);
        assertEquals(Arrays.asList(chunks58.get(4), chunks58.get(5)), sendManager(quick).hashes);
        assertFalse(files.arbitraryDataFileRequests.containsKey(chunks58.get(6)));
    }

    @Test
    public void peerThatSentBadDataDoesntTakeOver() throws Exception {
        service = Service.DOCUMENT;  // So that only this rule applies
        FakePeer slow = addPeer("127.0.0.1");
        FakePeer quick = addPeer("127.0.0.2");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addPending(batch, chunks58.get(4), quick);
        send(batch, slow, quick);
        addPending(batch, chunks58.get(5), slow);
        send(batch, slow, quick);
        addPending(batch, chunks58.get(5), slow, quick);
        receive(batch, 4, quick);
        advance(5_000L);
        ((Map<String, Long>) read(files, "invalidHashCooldowns")).put(signature58 + "|" + address(quick), NTP.getTime());
        send(batch, slow, quick);
        assertEquals(1, sendManager(quick).hashes.size());
    }

    @Test
    public void onlyAnUntriedPeerTakesOver() throws Exception {
        service = Service.DOCUMENT;  // So that only this rule applies
        FakePeer slow = addPeer("127.0.0.1");
        FakePeer quick = addPeer("127.0.0.2");
        FakePeer third = addPeer("127.0.0.3");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addPending(batch, chunks58.get(0), slow, quick, third);
        send(batch, quick);
        expireRequests();
        send(batch, slow);           // Chunk 0 has been asked from quick before
        addPending(batch, chunks58.get(1), quick);
        addPending(batch, chunks58.get(2), third);
        send(batch, quick, third);
        advance(2_000L);
        receive(batch, 1, quick);
        receive(batch, 2, third);
        advance(1_100L);
        send(batch, slow, quick);
        assertEquals(2, sendManager(quick).hashes.size());

        // Another one takes it over once, and again only if it is lost and asked for again
        send(batch, slow, quick, third);
        assertEquals(chunks58.get(0), sendManager(third).hashes.get(1));
        expireRequests(16_000L);
        assertFalse(files.arbitraryDataFileRequests.containsKey(chunks58.get(0)));
        send(batch, slow, quick, third);
        assertTrue(files.arbitraryDataFileRequests.containsKey(chunks58.get(0)));
    }

    @Test
    public void firstRequestsAreLastChunkThenFileOrder() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addChunks(batch, peer);

        send(batch, peer);
        send(batch, peer);   // It has enough to do

        assertEquals(Arrays.asList(chunks58.get(CHUNK_COUNT - 1), chunks58.get(0), chunks58.get(1), chunks58.get(2)),
                sendManager(peer).hashes);
        assertEquals(CHUNK_COUNT, pending(batch).size());

        // Each chunk that comes quickly makes room for two
        advance(500L);
        receive(batch, CHUNK_COUNT - 1, peer);
        receive(batch, 0, peer);
        send(batch, peer);
        assertEquals(chunks58.subList(3, 7), sendManager(peer).hashes.subList(4, 8));
        assertEquals(8, sendManager(peer).hashes.size());
    }

    @Test
    public void whatAPlayerNeedsIsRequestedFirst() throws Exception {
        List<FakePeer> holders = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            holders.add(addPeer("127.0.0." + i));
        }
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        long started = NTP.getTime();
        addChunks(batch, holders.toArray(new FakePeer[0]));

        // It isn't known yet whether the index is at the end: only the first ones are requested
        AtomicInteger wantedEnd = new AtomicInteger(-1);
        streamWants(wantedEnd);
        advance(started - NTP.getTime()); // On a busy computer all this takes seconds
        send(batch, holders.toArray(new FakePeer[0]));
        Set<String> first = new HashSet<>(chunks58.subList(0, 11));
        first.add(chunks58.get(CHUNK_COUNT - 1));
        assertEquals(first, requestedChunks());

        // The first chunk told that it is
        wantedEnd.set(6);
        receive(batch, 0, holders.get(0));
        send(batch, holders.toArray(new FakePeer[0]));
        Set<String> withEnd = new HashSet<>(first);
        withEnd.addAll(chunks58.subList(CHUNK_COUNT - 6, CHUNK_COUNT));
        assertTrue(requestedChunks().containsAll(withEnd));
    }

    @Test
    public void nobodyWaitsLongForTheFirstChunk() throws Exception {
        List<FakePeer> holders = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            holders.add(addPeer("127.0.0." + i));
        }
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addChunks(batch, holders.toArray(new FakePeer[0]));
        streamWants(new AtomicInteger(-1));
        send(batch, holders.toArray(new FakePeer[0]));
        assertEquals(12, requestedChunks().size());
        advance(15_001L);
        send(batch, holders.toArray(new FakePeer[0]));
        assertTrue(requestedChunks().size() > 12);
    }

    @Test
    public void aPlayerWaitsLongerForTheMetadata() throws Exception {
        // Without it any chunk is asked for, and those would keep the peer busy when it comes
        FakePeer peer = addPeer("127.0.0.1");
        streamWants(new AtomicInteger(-1));
        Object batch = batch(transaction(true), NTP.getTime() - 6_000L);
        addChunks(batch, peer);
        addPending(batch, metadata58, peer);
        send(batch, peer);
        assertEquals(Collections.singletonList(metadata58), sendManager(peer).hashes);

        write(batch, "firstSeenTime", NTP.getTime() - 15_001L);
        send(batch, peer);
        assertEquals(WINDOW_FOR_PLAYERS, sendManager(peer).hashes.size());
    }

    @Test
    public void whileAPlayerWaitsForAnotherVideoThisOneGoesOnSlowly() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        FakePeer other = addPeer("127.0.0.2");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addChunks(batch, peer, other);
        AtomicBoolean isOtherAwaited = new AtomicBoolean(true);
        addStream("other", "another", new AtomicInteger(0), isOtherAwaited);
        send(batch, peer, other);
        send(batch, peer, other);
        assertEquals(1, sendManager(peer).hashes.size());
        assertEquals(1, sendManager(other).hashes.size());

        // It never stops
        advance(500L);
        receive(batch, chunks58.indexOf(sendManager(peer).hashes.get(0)), peer);
        send(batch, peer, other);
        assertEquals(2, sendManager(peer).hashes.size());
        assertEquals(1, sendManager(other).hashes.size());

        isOtherAwaited.set(false);
        send(batch, peer, other);
        assertTrue(sendManager(peer).hashes.size() >= 1 + WINDOW);
        assertEquals(WINDOW, sendManager(other).hashes.size());
    }

    @Test
    public void aPeerIsAskedForMoreAtFirstIfAPlayerWaits() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        saveMetadata(metadataBytes);
        addStream("other", "another", new AtomicInteger(0), new AtomicBoolean(true));
        streamWants(new AtomicInteger(0));
        Object batch = batch(transaction(true));
        addChunks(batch, peer);
        send(batch, peer);
        assertEquals(WINDOW_FOR_PLAYERS, sendManager(peer).hashes.size());
    }

    @Test
    public void whereAPlayerJumpedIsRequestedFirst() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        saveMetadata(metadataBytes);
        streamWants(new AtomicInteger(0));
        Object batch = batch(transaction(true));
        addChunks(batch, peer);
        send(batch, peer);
        // In file order while nobody jumps
        assertEquals(chunks58.subList(0, 7), sendManager(peer).hashes.subList(1, WINDOW_FOR_PLAYERS));

        // It has enough to do. What it was asked for can't be called back, and it isn't asked for more than usual
        readChunks = List.of(20);
        send(batch, peer);
        assertEquals(WINDOW_FOR_PLAYERS, sendManager(peer).hashes.size());
        advance(500L);
        receive(batch, 0, peer);
        receive(batch, 1, peer);
        send(batch, peer);
        int size = sendManager(peer).hashes.size();
        assertTrue(size > WINDOW_FOR_PLAYERS && size <= WINDOW_FOR_PLAYERS + 4);
        assertEquals(chunks58.subList(20, 20 + size - WINDOW_FOR_PLAYERS), sendManager(peer).hashes.subList(WINDOW_FOR_PLAYERS, size));

        // It jumps back, and what it doesn't wait for any more isn't requested yet
        readChunks = List.of(12);
        receive(batch, 2, peer);
        send(batch, peer);
        List<String> next = sendManager(peer).hashes.subList(size, sendManager(peer).hashes.size());
        assertTrue(next.size() >= 1);
        assertEquals(chunks58.subList(12, 12 + next.size()), next);

        // It is gone: the rest comes in file order
        int before = sendManager(peer).hashes.size();
        readChunks = Collections.emptyList();
        receive(batch, 3, peer);
        send(batch, peer);
        next = sendManager(peer).hashes.subList(before, sendManager(peer).hashes.size());
        assertTrue(next.size() >= 1);
        assertEquals(chunks58.subList(7, 7 + next.size()), next);
    }

    @Test
    public void otherServicesDoNotWaitForAPlayer() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        service = Service.WEBSITE;
        saveMetadata(metadataBytes);
        addStream("other", "another", new AtomicInteger(0), new AtomicBoolean(true));
        Object batch = batch(transaction(true));
        addChunks(batch, peer);
        send(batch, peer);
        assertEquals(WINDOW, sendManager(peer).hashes.size());
    }

    private Set<String> requestedChunks() {
        return sendManagers.stream().flatMap(manager -> manager.hashes.stream()).collect(Collectors.toSet());
    }

    /** Somebody plays the video. */
    private void streamWants(AtomicInteger endChunkCount) throws Exception {
        addStream("test", signature58, endChunkCount, new AtomicBoolean(true));
    }

    @SuppressWarnings("unchecked")
    private void addStream(String key, String streamSignature58, AtomicInteger endChunkCount, AtomicBoolean isAwaited) throws Exception {
        ArbitraryDataStream stream = mock(ArbitraryDataStream.class, invocation -> {
            switch (invocation.getMethod().getName()) {
                case "getSignature58":
                    return streamSignature58;
                case "getWantedEndChunkCount":
                    return endChunkCount.get();
                case "isActive":
                    return true;
                case "isAwaited":
                    return isAwaited.get();
                case "getLastUsed":
                    return System.currentTimeMillis();
                case "getReadChunks":
                    return readChunks;
                default:
                    return null;
            }
        });
        Map<Object, Object> streams = (Map<Object, Object>) read(ArbitraryDataStreamManager.getInstance(), "streams");
        streams.put(key, stream);
        restore.add(() -> streams.remove(key));
    }

    @Test
    public void lostChunkIsAskedAgainFirst() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addChunks(batch, peer);
        send(batch, peer);
        advance(2_000L);
        receive(batch, CHUNK_COUNT - 1, peer);
        send(batch, peer);   // Chunks 3 and 4
        advance(3_000L);
        receive(batch, 3, peer);
        receive(batch, 1, peer);
        receive(batch, 2, peer);
        advance(1_100L);
        expireRequests(0L);  // Chunk 0 was skipped
        send(batch, peer);

        assertEquals(chunks58.get(0), sendManager(peer).hashes.get(6));
        assertEquals(chunks58.get(5), sendManager(peer).hashes.get(7));
    }

    @Test
    public void onlyHolderIsAskedAgain() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        String chunk = chunks58.get(0);
        addPending(batch, chunk, peer);

        send(batch, peer);
        advance(12_000L);
        send(batch, peer);
        assertEquals(1, sendManager(peer).hashes.size());

        expireRequests(100L);
        send(batch, peer);
        send(batch, peer);
        assertEquals(Arrays.asList(chunk, chunk), sendManager(peer).hashes);
        assertTrue(pending(batch).containsKey(chunk));
    }

    @Test
    public void lostChunkIsAskedFromAnotherHolderFirst() throws Exception {
        FakePeer first = addPeer("127.0.0.1");
        FakePeer second = addPeer("127.0.0.2");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        String chunk = chunks58.get(0);
        addPending(batch, chunk, first, second);
        send(batch, first);
        expireRequests();

        send(batch, first, second);
        assertEquals(1, sendManager(first).hashes.size());
        assertEquals(1, sendManager(second).hashes.size());

        // Then it's the first one's turn again: both didn't answer
        expireRequests();
        send(batch, first, second);
        assertEquals(3, sendManager(first).hashes.size() + sendManager(second).hashes.size());
    }

    @Test
    public void chunkThatAHolderSkippedIsAskedFromAnotherOneFirst() throws Exception {
        FakePeer first = addPeer("127.0.0.1");
        FakePeer second = addPeer("127.0.0.2");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addPending(batch, chunks58.get(0), first, second);
        send(batch, first);
        advance(2_000L);
        addPending(batch, chunks58.get(1), first);
        send(batch, first);
        advance(1_000L);
        receive(batch, 1, first);
        expireRequests(4_000L);

        send(batch, first, second);
        assertEquals(2, sendManager(first).hashes.size());
        assertEquals(Collections.singletonList(chunks58.get(0)), sendManager(second).hashes);
    }

    @Test
    public void offlineHolderDoesntKeepTheOthersFromBeingAskedAgain() throws Exception {
        FakePeer first = addPeer("127.0.0.1");
        FakePeer second = addPeer("127.0.0.2");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addPending(batch, chunks58.get(0), first, second);

        send(batch, first);
        expireRequests();
        send(batch, first);
        assertEquals(2, sendManager(first).hashes.size());
    }

    @Test
    public void lostChunkGoesBeforeTheNextNewOne() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addPending(batch, chunks58.get(20), peer);
        send(batch, peer);
        expireRequests();
        addPending(batch, chunks58.get(10), peer);
        send(batch, peer);  // One at a time now
        assertEquals(Arrays.asList(chunks58.get(20), chunks58.get(20)), sendManager(peer).hashes);
    }

    @Test
    public void firstChunksGoFirstToANewHolder() throws Exception {
        FakePeer dead = addPeer("127.0.0.1");
        FakePeer holder = addPeer("127.0.0.2");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addChunks(batch, dead);
        send(batch, dead);
        expireRequests();
        send(batch, dead);
        List<String> firstChunks = Arrays.asList(chunks58.get(CHUNK_COUNT - 1), chunks58.get(0), chunks58.get(1), chunks58.get(2));
        for (String hash58 : firstChunks) {
            assertEquals(true, read(pending(batch).get(hash58), "isAskedInVain"));
            join(pending(batch).get(hash58), holder);
        }
        for (int index = 3; index < CHUNK_COUNT - 1; index++) {
            join(pending(batch).get(chunks58.get(index)), holder);
        }
        send(batch, dead, holder);
        assertEquals(4, sendManager(holder).hashes.size());
        assertEquals(new HashSet<>(firstChunks), new HashSet<>(sendManager(holder).hashes));

        // The same peer's next offer doesn't change that they were asked for in vain
        write(pending(batch).get(chunks58.get(0)), "isAskedInVain", true);
        join(pending(batch).get(chunks58.get(0)), holder);
        assertEquals(true, read(pending(batch).get(chunks58.get(0)), "isAskedInVain"));
    }

    @Test
    public void quickPeerIsAskedForWhatASlowOneHoldsUp() throws Exception {
        FakePeer slow = addPeer("127.0.0.1");
        FakePeer quick = addPeer("127.0.0.2");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        request(slow, chunks58.get(20));
        advance(7_000L);
        receive(batch, 20, slow);
        request(quick, chunks58.get(21));
        advance(1_000L);
        receive(batch, 21, quick);

        addPending(batch, chunks58.get(5), slow);
        send(batch, slow, quick);
        addPending(batch, chunks58.get(5), quick);
        advance(2_900L);
        send(batch, slow, quick);
        assertTrue(sendManager(quick).hashes.isEmpty());
        advance(200L);
        send(batch, slow, quick);
        assertEquals(Collections.singletonList(chunks58.get(5)), sendManager(quick).hashes);
    }

    @Test
    public void failedSecondRequestLeavesTheFirstOne() throws Exception {
        FakePeer first = addPeer("127.0.0.1");
        FakePeer second = addPeer("127.0.0.2");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addPending(batch, chunks58.get(0), first);
        send(batch, first);
        addPending(batch, chunks58.get(0), second);
        sendManager(second).isFailing = true;
        send(batch, first, second);

        assertEquals(1, sendManager(second).hashes.size());
        assertTrue(files.getChunkRequests().isRequested(chunks58.get(0), address(first)));
        assertFalse(files.getChunkRequests().isRequested(chunks58.get(0), address(second)));
        assertTrue(files.arbitraryDataFileRequests.containsKey(chunks58.get(0)));
        assertFalse(((Map<?, ?>) read(files, "arbitraryDataFileRequestedGuard")).isEmpty());
    }

    @Test
    public void slowMetadataDoublesNothingElse() throws Exception {
        FakePeer first = addPeer("127.0.0.1");
        FakePeer second = addPeer("127.0.0.2");
        Object batch = batch(transaction(true), NTP.getTime() - 6_000L);
        addPending(batch, metadata58, first, second);
        addPending(batch, chunks58.get(0), first, second);
        send(batch, first, second);
        List<String> asked = askedOf(first, second);
        assertEquals(3, asked.size());
        assertEquals(1, Collections.frequency(asked, chunks58.get(0)));
        assertTrue(sendManager(first).ids.stream().allMatch(id -> id > 0));
    }

    @Test
    public void chunksAskedForInVainGetEveryOtherRequest() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addChunks(batch, peer);
        send(batch, peer);          // The last chunk, then 0 to 2
        expireRequests();
        for (int i = 0; i < 3; i++) {
            send(batch, peer);      // One at a time now
            expireRequests();
        }
        String last = chunks58.get(CHUNK_COUNT - 1);
        assertEquals(Arrays.asList(last, chunks58.get(3), last), sendManager(peer).hashes.subList(WINDOW, WINDOW + 3));

        send(batch, peer);
        advance(500L);
        receive(batch, 4, peer);
        send(batch, peer);
        assertEquals(Arrays.asList(chunks58.get(4), last, chunks58.get(5)),
                sendManager(peer).hashes.subList(WINDOW + 3, WINDOW + 6));
    }

    @Test
    public void chunksNobodyCanDeliverDontHoldUpTheOthers() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addChunks(batch, peer);
        Set<String> undeliverable = new HashSet<>(chunks58.subList(0, 6));

        // The peer sends one chunk a second, in the order asked
        int answered = 0;
        for (int second = 0; second < 300; second++) {
            send(batch, peer);
            advance(1_000L);
            List<String> asked = sendManager(peer).hashes;
            while (answered < asked.size() && undeliverable.contains(asked.get(answered))) answered++;
            if (answered < asked.size()) receive(batch, chunks58.indexOf(asked.get(answered++)), peer);
            expireRequests(0L);
        }
        assertEquals(undeliverable, pending(batch).keySet());
    }

    @Test
    public void busyHolderOfOtherChunksDoesntTakeTheTurnOfTheNewOnes() throws Exception {
        FakePeer first = addPeer("127.0.0.1");
        FakePeer second = addPeer("127.0.0.2");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        for (int i = 0; i < 10; i++) addPending(batch, chunks58.get(i), first);
        for (int i = 10; i < CHUNK_COUNT; i++) addPending(batch, chunks58.get(i), second);
        send(batch, first);       // 0 to 3
        expireRequests();
        send(batch, first);       // 0 again
        send(batch, first, second);   // The second one gets new chunks
        expireRequests();
        assertEquals(chunks58.get(0), sendManager(first).hashes.get(WINDOW));
        assertEquals(WINDOW, sendManager(second).hashes.size());

        send(batch, first);
        assertEquals(chunks58.get(4), sendManager(first).hashes.get(WINDOW + 1));
    }

    @Test
    public void chunksARelayCannotDeliverDontHoldUpTheOthers() throws Exception {
        FakePeer relay = addPeer("127.0.0.1");
        prepareNetwork(relay);
        saveMetadata(metadataBytes);
        offer(relay, 2, false, chunks58.subList(0, 5).toArray(new String[0]));
        for (int i = 0; i < 2; i++) {
            expireRequests();
            send(batches().get(signature58), relay);
        }
        assertEquals(chunks58.subList(0, 5), sendManager(relay).hashes);

        String[] offered = chunks58.subList(0, 10).toArray(new String[0]);
        offer(relay, 2, false, offered);     // Also the first five can be asked for again
        expireRequests();
        offer(relay, 2, false, offered);
        assertEquals(Arrays.asList(chunks58.get(0), chunks58.get(5)), sendManager(relay).hashes.subList(5, 7));
    }

    @Test
    public void relayIsAskedOncePerOffer() throws Exception {
        FakePeer relay = addPeer("127.0.0.1");
        prepareNetwork(relay);
        saveMetadata(metadataBytes);
        String chunk = chunks58.get(0);
        offer(relay, 2, false, chunk);
        assertEquals(1, sendManager(relay).hashes.size());
        Object batch = batches().get(signature58);
        expireRequests();
        send(batch, relay);
        send(batch, relay);
        assertEquals(1, sendManager(relay).hashes.size());

        offer(relay, 2, false, chunk);
        assertEquals(2, sendManager(relay).hashes.size());
        offer(relay, 2, false, chunk);   // In flight
        send(batch, relay);
        assertEquals(2, sendManager(relay).hashes.size());
    }

    @Test
    public void holderIsNoRelay() throws Exception {
        FakePeer neighbour = addPeer("127.0.0.1");
        FakePeer direct = addPeer("127.0.0.2");
        FakePeer foundThroughRelays = addPeer("127.0.0.3");
        prepareNetwork(neighbour, direct, foundThroughRelays);
        saveMetadata(metadataBytes);
        offer(neighbour, 0, false, chunks58.get(0));
        offer(direct, 0, true, chunks58.get(1));
        offer(foundThroughRelays, 3, true, chunks58.get(2));

        expireRequests();
        send(batches().get(signature58), neighbour, direct, foundThroughRelays);

        for (FakePeer peer : peers) {
            assertEquals(2, sendManager(peer).hashes.size());
        }
    }

    @Test
    public void relayThatGotTheChunkBecomesAHolder() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        prepareNetwork(peer);
        saveMetadata(metadataBytes);
        offer(peer, 1, false, chunks58.get(0));
        offer(peer, 0, false, chunks58.get(0));
        expireRequests();
        send(batches().get(signature58), peer);
        assertEquals(2, sendManager(peer).hashes.size());
    }

    @Test
    public void holderThatPassesOnOtherOffersStaysAHolder() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        prepareNetwork(peer);
        saveMetadata(metadataBytes);
        offer(peer, 0, false, chunks58.get(0));
        offer(peer, 1, false, chunks58.get(0));
        expireRequests();
        send(batches().get(signature58), peer);
        assertEquals(2, sendManager(peer).hashes.size());
    }

    @Test
    public void holderAndRelayBehindOneAddressAreToldApart() throws Exception {
        FakePeer relay = addPeer("127.0.0.1:12392");
        FakePeer holder = addPeer("127.0.0.1:12393");
        Object batch = batch(transaction(true));
        addPending(batch, chunks58.get(0), holder);
        Object chunk = pending(batch).get(chunks58.get(0));
        Method isRelay = chunk.getClass().getDeclaredMethod("isRelay", Peer.class);
        isRelay.setAccessible(true);
        Method removePeer = chunk.getClass().getDeclaredMethod("removePeer", Peer.class);
        removePeer.setAccessible(true);
        assertEquals(true, isRelay.invoke(chunk, relay));
        removePeer.invoke(chunk, relay);
        assertEquals(false, isRelay.invoke(chunk, holder));
        removePeer.invoke(chunk, holder);
        assertEquals(true, isRelay.invoke(chunk, holder));
    }

    @Test
    public void silentPeerGetsWhatNobodyElseHasRoomFor() throws Exception {
        FakePeer silent = addPeer("127.0.0.1", 100);
        FakePeer slow = addPeer("127.0.0.2", 11_000);
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addChunks(batch, silent, slow);
        request(silent, "unanswered");
        expireRequests();

        send(batch, silent, slow);

        assertEquals(Arrays.asList(chunks58.get(CHUNK_COUNT - 1), chunks58.get(0), chunks58.get(1), chunks58.get(2)),
                sendManager(slow).hashes);
        assertEquals(Collections.singletonList(chunks58.get(3)), sendManager(silent).hashes);
    }

    @Test
    public void lostConnectionFreesItsChunksAtOnce() throws Exception {
        FakePeer first = addPeer("127.0.0.1");
        FakePeer second = addPeer("127.0.0.2");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        for (int i = 0; i < 3; i++) {
            addPending(batch, chunks58.get(i), first);
        }
        addPending(batch, chunks58.get(3), second);
        send(batch, first, second);
        assertEquals(3, sendManager(first).hashes.size());

        files.onPeerDisconnected(first);

        assertEquals(Collections.singleton(chunks58.get(3)), files.arbitraryDataFileRequests.keySet());
        send(batch, second);
        send(batch, first, second);  // It is back
        assertEquals(6, sendManager(first).hashes.size());
        assertEquals(1, sendManager(second).hashes.size());
    }

    @Test
    public void answerDuringQueueingLeavesNothingInFlight() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addPending(batch, chunks58.get(0), peer);
        sendManager(peer).whenQueued = hash58 -> {
            try {
                receive(batch, 0, peer);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        };

        send(batch, peer);

        assertTrue(files.arbitraryDataFileRequests.isEmpty());
        assertFalse(files.getChunkRequests().isRequested(chunks58.get(0), address(peer)));
        assertEquals(WINDOW + 1, files.getChunkRequests().getRoom(signature58, address(peer)));
        assertTrue(files.getTriedPeersForChunk(signature58, chunks58.get(0)).isEmpty());
    }

    @Test
    public void requestThatCannotBeSentLeavesNoMarks() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addPending(batch, chunks58.get(0), peer);
        sendManager(peer).isFailing = true;

        send(batch, peer);

        assertEquals(Collections.singletonList(chunks58.get(0)), sendManager(peer).hashes);
        assertTrue(files.arbitraryDataFileRequests.isEmpty());
        assertEquals(WINDOW, files.getChunkRequests().getRoom(signature58, address(peer)));
        assertTrue(((Map<?, ?>) read(files, "arbitraryDataFileRequestedGuard")).isEmpty());
    }

    @Test
    public void holderThatReconnectsIsStillKnown() throws Exception {
        FakePeer first = addPeer("127.0.0.1");
        FakePeer second = addPeer("127.0.0.2");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addPending(batch, chunks58.get(0), first);
        addPending(batch, chunks58.get(1), second);

        send(batch, second);  // The first holder is offline for this tick
        assertTrue(sendManager(first).hashes.isEmpty());

        send(batch, first, second);
        assertEquals(Collections.singletonList(chunks58.get(0)), sendManager(first).hashes);
    }

    @Test
    public void chunkAlreadyOnDiskIsNotRequested() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addPending(batch, chunks58.get(0), peer);
        addPending(batch, chunks58.get(1), peer);
        saveChunk(0);

        send(batch, peer);

        assertEquals(Collections.singletonList(chunks58.get(1)), sendManager(peer).hashes);
        assertFalse(pending(batch).containsKey(chunks58.get(0)));
    }

    @Test
    public void twoPeersAreAskedForTheFirstChunks() throws Exception {
        FakePeer[] all = {addPeer("127.0.0.1"), addPeer("127.0.0.2"), addPeer("127.0.0.3")};
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addChunks(batch, all);

        send(batch, all);

        List<String> first = Arrays.asList(chunks58.get(CHUNK_COUNT - 1), chunks58.get(0), chunks58.get(1), chunks58.get(2));
        Map<String, Integer> count = new HashMap<>();
        for (FakePeer peer : all) {
            List<String> hashes = sendManager(peer).hashes;
            assertEquals(WINDOW, hashes.size());
            assertEquals(WINDOW, new HashSet<>(hashes).size());  // Nobody is asked twice
            hashes.forEach(hash58 -> count.merge(hash58, 1, Integer::sum));
            // The others come after them
            int firstOther = (int) hashes.stream().filter(first::contains).count();
            assertTrue(first.containsAll(hashes.subList(0, firstOther)));
        }
        Map<String, Integer> expected = new HashMap<>();
        first.forEach(hash58 -> expected.put(hash58, 2));
        chunks58.subList(3, 7).forEach(hash58 -> expected.put(hash58, 1));
        assertEquals(expected, count);

        // As long as these are open nobody else is asked
        FakePeer fourth = addPeer("127.0.0.4");
        addChunks(batch, fourth);
        send(batch, all[0], all[1], all[2], fourth);
        assertEquals(chunks58.subList(7, 11), sendManager(fourth).hashes);
    }

    @Test
    public void otherFilesDoNotWaitForTheirMetadata() throws Exception {
        service = Service.FILE;
        FakePeer peer = addPeer("127.0.0.1");
        addStream("other", "another", new AtomicInteger(0), new AtomicBoolean(false));
        Object batch = batch(transaction(true));
        addPending(batch, metadata58, peer);
        addChunks(batch, peer);
        send(batch, peer);
        assertEquals("Nobody plays it, so nothing waits for the metadata", WINDOW, sendManager(peer).hashes.size());
    }

    @Test
    public void otherFilesAreRequestedInFileOrderIfTheyArePlayed() throws Exception {
        service = Service.FILE;
        FakePeer peer = addPeer("127.0.0.1");
        saveMetadata(metadataBytes);
        addStream("song", signature58, new AtomicInteger(0), new AtomicBoolean(true));
        Object batch = batch(transaction(true));
        addChunks(batch, peer);
        send(batch, peer);
        // Twice as many at once as somebody waits for it
        List<String> expected = new ArrayList<>(chunks58.subList(0, 2 * WINDOW - 1));
        expected.add(0, chunks58.get(CHUNK_COUNT - 1));
        assertEquals(expected, sendManager(peer).hashes);
    }

    @Test
    public void onlyVideoAndAudioAreRequestedInFileOrder() throws Exception {
        for (Service wanted : Arrays.asList(Service.AUDIO, Service.VIDEO)) {
            service = wanted;
            FakePeer peer = addPeer("127.0.1." + wanted.value % 100);
            Object batch = batch(transaction(true));
            addPending(batch, metadata58, peer);
            addChunks(batch, peer);
            send(batch, peer);
            assertEquals(wanted.name(), Collections.singletonList(metadata58), sendManager(peer).hashes);
            files.forgetChunkRequest(metadata58);
        }

        // The others neither wait for the metadata...
        service = Service.WEBSITE;
        FakePeer peer = addPeer("127.0.0.1");
        FakePeer second = addPeer("127.0.0.2");
        Object batch = batch(transaction(true));
        addPending(batch, metadata58, peer, second);
        addChunks(batch, peer, second);
        send(batch, peer, second);
        Set<String> asked = new HashSet<>(sendManager(peer).hashes);
        asked.addAll(sendManager(second).hashes);
        assertEquals(2 * WINDOW, asked.size());  // Each from one peer
        assertTrue(asked.contains(metadata58));

        // ...nor use its order, but it still tells what is part of the resource
        saveMetadata(metadataBytes);
        String foreign58 = Base58.encode(new byte[32]);
        addPending(batch, foreign58, peer);
        FakePeer third = addPeer("127.0.0.3");
        addChunks(batch, third);
        List<String> unrequested = pending(batch).keySet().stream().filter(hash58 -> !asked.contains(hash58) && !hash58.equals(foreign58))
                .collect(Collectors.toList());
        send(batch, peer, second, third);
        assertEquals(unrequested.subList(0, WINDOW), sendManager(third).hashes);
        assertFalse(pending(batch).containsKey(foreign58));
    }

    @Test
    public void overdueChunkIsAskedFromASecondPeer() throws Exception {
        FakePeer slow = addPeer("127.0.0.1");
        FakePeer other = addPeer("127.0.0.2");
        FakePeer third = addPeer("127.0.0.3");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addPending(batch, chunks58.get(10), slow);  // The last one that is needed soon
        addPending(batch, chunks58.get(11), slow);
        send(batch, slow);
        addPending(batch, chunks58.get(10), other, third);
        addPending(batch, chunks58.get(11), other, third);
        advance(2_000L);
        send(batch, slow, other, third);
        assertTrue(sendManager(other).hashes.isEmpty());

        advance(2_000L);
        send(batch, slow, other, third);
        assertEquals(Collections.singletonList(chunks58.get(10)), askedOf(other, third));
        send(batch, slow, other, third);
        assertEquals(Collections.singletonList(chunks58.get(10)), askedOf(other, third));

        advance(2_100L);
        send(batch, slow, other, third);
        assertEquals(Arrays.asList(chunks58.get(10), chunks58.get(11)), askedOf(other, third));
        assertEquals(2, sendManager(slow).hashes.size());

        // The first request is given up before the second one: that leaves room for a third
        expireRequests(6_200L);
        assertFalse(files.getChunkRequests().isRequested(chunks58.get(10), address(slow)));
        assertTrue(files.arbitraryDataFileRequests.containsKey(chunks58.get(10)));
        send(batch, slow, other, third);
        assertEquals(4, askedOf(other, third).size());
        assertEquals(2, sendManager(slow).hashes.size());
    }

    @Test
    public void peerThatStillSendsIsWaitedFor() throws Exception {
        FakePeer slow = addPeer("127.0.0.1");
        FakePeer other = addPeer("127.0.0.2");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        for (int index = 3; index < 6; index++) {
            addPending(batch, chunks58.get(index), slow);
        }
        send(batch, slow);
        for (int index = 3; index < 6; index++) {
            addPending(batch, chunks58.get(index), other);
        }
        advance(2_500L);
        receive(batch, 3, slow);
        advance(3_100L);
        send(batch, slow, other);  // It took 2.5 s for that one, so it may take a little longer again
        assertTrue(sendManager(other).hashes.isEmpty());
        advance(1_000L);
        send(batch, slow, other);
        assertEquals(chunks58.subList(4, 6), sendManager(other).hashes);
    }

    @Test
    public void overdueChunksAreAskedInFileOrderToo() throws Exception {
        FakePeer dead = addPeer("127.0.0.1");
        FakePeer good = addPeer("127.0.0.2");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        for (int index = 11; index < 15; index++) {
            addPending(batch, chunks58.get(index), dead);
        }
        send(batch, dead);
        assertEquals(4, sendManager(dead).hashes.size());

        advance(6_100L);
        for (int index = 0; index < CHUNK_COUNT; index++) {
            FakePeer[] holders = index >= 11 && index < 15 ? new FakePeer[] {dead, good} : new FakePeer[] {good};
            addPending(batch, chunks58.get(index), holders);
        }
        send(batch, dead, good);
        assertEquals(WINDOW, sendManager(good).hashes.size());

        // Nobody was asked for 3 and 4 yet, and they are needed sooner than 11
        advance(500L);
        receive(batch, CHUNK_COUNT - 1, good);
        send(batch, dead, good);
        assertEquals(chunks58.subList(3, 5), sendManager(good).hashes.subList(WINDOW, WINDOW + 2));

        // 11 to 13 are needed sooner than 15, which nobody was asked for
        for (int index = 0; index < 11; index++) {
            advance(100L);
            receive(batch, index, good);
            send(batch, dead, good);
        }
        List<String> asked = sendManager(good).hashes;
        assertInRequestOrder(asked);
        assertTrue(asked.containsAll(chunks58.subList(3, 16)));
    }

    @Test
    public void peerBusyWithOtherResourcesIsNoSecondChoice() throws Exception {
        FakePeer first = addPeer("127.0.0.1");
        FakePeer busy = addPeer("127.0.0.2");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addPending(batch, chunks58.get(0), first);
        send(batch, first);
        addPending(batch, chunks58.get(0), busy);
        for (int i = 0; i < 4; i++) {
            files.recordChunkRequested("other" + i, "other resource", address(busy), 1, NTP.getTime());
        }
        send(batch, first, busy);
        assertTrue(sendManager(busy).hashes.isEmpty());

        // But the first choice if there is no other
        addPending(batch, chunks58.get(1), busy);
        send(batch, first, busy);
        assertEquals(Collections.singletonList(chunks58.get(1)), sendManager(busy).hashes);

        // And once it has less left to do
        files.getChunkRequests().forget("other0");
        send(batch, first, busy);
        assertEquals(Arrays.asList(chunks58.get(1), chunks58.get(0)), sendManager(busy).hashes);
    }

    /** All resources share a peer's queue, and a small file is a single request: it would wait behind all the others. */
    @Test
    public void smallFileIsAskedFromThePeerWithLessToDo() throws Exception {
        service = Service.THUMBNAIL;
        size = 100_000;
        String data58 = Base58.encode(transaction(true).getData());
        FakePeer busy = addPeer("127.0.0.1");
        FakePeer idle = addPeer("127.0.0.2");
        files.recordChunkRequested("other", "other resource", address(busy), 1, NTP.getTime());
        Object batch = batch(transaction(false));
        addPending(batch, data58, busy, idle);
        send(batch, busy, idle);
        assertTrue(sendManager(busy).hashes.isEmpty());
        assertEquals(Collections.singletonList(data58), sendManager(idle).hashes);
    }

    /** One that is quick enough sends the few chunks of others and this one before a slow peer sends this one. */
    @Test
    public void smallFileIsAskedFromAQuickPeerUntilThatHasTooMuchToDo() throws Exception {
        service = Service.THUMBNAIL;
        size = 100_000;
        String data58 = Base58.encode(transaction(true).getData());
        FakePeer quick = addPeer("127.0.0.1", 1_000);
        FakePeer slow = addPeer("127.0.0.2", 4_500);
        for (int open = 1; open <= 4; open++) {
            files.recordChunkRequested("other" + open, "other resource", address(quick), 1, NTP.getTime());
            Object batch = batch(transaction(false));
            addPending(batch, data58, quick, slow);
            send(batch, quick, slow);
            assertEquals(Math.min(open, 3), sendManager(quick).hashes.size());
            assertEquals(open == 4 ? 1 : 0, sendManager(slow).hashes.size());
            files.forgetChunkRequest(data58);
            files.clearTriedPeersForSignature(signature58);
        }
    }

    /** Its round trip time has grown with what it has to do, so that must not count twice. */
    @Test
    public void smallFileIsAskedFromABusyPeerThatIsStillQuicker() throws Exception {
        service = Service.THUMBNAIL;
        size = 100_000;
        String data58 = Base58.encode(transaction(true).getData());
        FakePeer busy = addPeer("127.0.0.1", 4_000);
        FakePeer slow = addPeer("127.0.0.2", 12_000);
        long now = NTP.getTime();
        files.getChunkRequests().onRequested("first", "other resource", address(busy), 1, now - 500);
        files.getChunkRequests().onReceived("first", "other resource", address(busy), true, now);
        for (int i = 0; i < 8; i++) {
            files.recordChunkRequested("other" + i, "other resource", address(busy), 1, now);
        }
        files.recordChunkRequested("another", "another resource", address(slow), 1, now);
        Object batch = batch(transaction(false));
        addPending(batch, data58, busy, slow);
        send(batch, busy, slow);
        assertEquals(Collections.singletonList(data58), sendManager(busy).hashes);
        assertTrue(sendManager(slow).hashes.isEmpty());
    }

    @Test
    public void peerThatWasNotMeasuredYetIsPreferredToASlowOne() throws Exception {
        for (int roundTripTime : new int[] {4_000, 20_000}) {
            FakePeer known = addPeer("127.0.0." + roundTripTime / 4_000, roundTripTime);
            FakePeer unknown = addPeer("127.0.1." + roundTripTime / 4_000, null);
            Object batch = batch(transaction(true));
            addPending(batch, metadata58, known, unknown);
            for (int i = 0; i < 2; i++) {
                addPending(batch, chunks58.get(i), known, unknown);
            }
            service = Service.DOCUMENT;
            write(batch, "transactionData", transaction(true));
            send(batch, known, unknown);
            assertEquals(metadata58, sendManager(roundTripTime > 5_000 ? unknown : known).hashes.get(0));
            files.getChunkRequests().forget(metadata58);
            chunks58.subList(0, 2).forEach(files.getChunkRequests()::forget);
            files.arbitraryDataFileRequests.clear();
            files.clearTriedPeersForSignature(signature58);
        }
    }

    /** The peers without that much to do often offer it only after the busy one was asked. */
    @Test
    public void smallFileThatWaitsBehindOthersIsAskedFromASecondPeer() throws Exception {
        service = Service.THUMBNAIL;
        size = ArbitraryDataFile.CHUNK_SIZE;
        String data58 = Base58.encode(transaction(true).getData());
        FakePeer busy = addPeer("127.0.0.1");
        FakePeer second = addPeer("127.0.0.2");
        FakePeer third = addPeer("127.0.0.3");
        for (int i = 0; i < 4; i++) {
            files.recordChunkRequested("other" + i, "other resource", address(busy), 1, NTP.getTime());
        }
        Object batch = batch(transaction(true));
        addPending(batch, metadata58, busy);
        addPending(batch, data58, busy);
        send(batch, busy);
        assertEquals(Arrays.asList(metadata58, data58), sendManager(busy).hashes);
        for (FakePeer peer : Arrays.asList(second, third)) {
            join(pending(batch).get(metadata58), peer);
            join(pending(batch).get(data58), peer);
        }
        advance(4_000L);
        send(batch, busy, second, third);
        assertTrue(askedOf(second, third).isEmpty());

        advance(2_001L);
        files.getChunkRequests().forget("other0");  // Has only a few left, and what others have to do doesn't count
        files.recordChunkRequested("another", "other resource", "127.0.0.9:12394", 1, NTP.getTime());
        send(batch, busy, second, third);
        assertTrue(askedOf(second, third).isEmpty());
        files.recordChunkRequested("other0", "other resource", address(busy), 1, NTP.getTime());
        write(batch, "transactionData", transaction(true, ArbitraryDataFile.CHUNK_SIZE + 1));  // Not worth it
        send(batch, busy, second, third);
        assertTrue(askedOf(second, third).isEmpty());

        write(batch, "transactionData", transaction(true));
        send(batch, busy, second, third);
        assertEquals(new HashSet<>(Arrays.asList(metadata58, data58)), new HashSet<>(askedOf(second, third)));
        assertEquals(2, askedOf(second, third).size());

        // Two are enough, even if both are busy
        FakePeer fourth = addPeer("127.0.0.4");
        join(pending(batch).get(metadata58), fourth);
        join(pending(batch).get(data58), fourth);
        for (int i = 0; i < 4; i++) {
            files.recordChunkRequested("more" + i, "other resource", address(second), 1, NTP.getTime());
            files.recordChunkRequested("most" + i, "other resource", address(third), 1, NTP.getTime());
        }
        advance(6_001L);
        send(batch, busy, second, third, fourth);
        assertEquals(2, askedOf(second, third).size());
        assertTrue(sendManager(fourth).hashes.isEmpty());
        assertEquals(2, sendManager(busy).hashes.size());
    }

    @Test
    public void thirdPeerIsAskedWhenTwoSendNothing() throws Exception {
        FakePeer first = addPeer("127.0.0.1");
        FakePeer second = addPeer("127.0.0.2");
        FakePeer third = addPeer("127.0.0.3");
        FakePeer[] all = {first, second, third};
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addPending(batch, chunks58.get(0), all);
        send(batch, all);
        assertEquals(2, askedOf(all).size());
        advance(2_000L);
        send(batch, all);
        assertEquals(2, askedOf(all).size());
        advance(1_000L);
        send(batch, all);
        assertEquals(1, sendManager(first).hashes.size());
        assertEquals(1, sendManager(second).hashes.size());
        assertEquals(1, sendManager(third).hashes.size());
    }

    @Test
    public void silentPeerIsNoSecondChoice() throws Exception {
        FakePeer first = addPeer("127.0.0.1");
        FakePeer silent = addPeer("127.0.0.2");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        request(silent, chunks58.get(30));
        expireRequests();
        addPending(batch, chunks58.get(0), first, silent);
        send(batch, first, silent);
        assertEquals(Collections.singletonList(chunks58.get(0)), sendManager(first).hashes);
        assertTrue(sendManager(silent).hashes.isEmpty());
    }

    @Test
    public void loserOfTheRaceIsStillBusy() throws Exception {
        FakePeer quick = addPeer("127.0.0.1");
        FakePeer dead = addPeer("127.0.0.2");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addChunks(batch, quick, dead);
        send(batch, quick, dead);
        assertEquals(WINDOW, sendManager(dead).hashes.size());
        assertEquals(new HashSet<>(sendManager(quick).hashes), new HashSet<>(sendManager(dead).hashes));

        advance(500L);
        for (int index : new int[] {CHUNK_COUNT - 1, 0, 1, 2}) {
            receive(batch, index, quick);
        }
        send(batch, quick, dead);
        assertEquals(chunks58.subList(3, 11), sendManager(quick).hashes.subList(WINDOW, 3 * WINDOW));
        assertEquals(WINDOW, sendManager(dead).hashes.size());

        // It never answers, and nobody waits for that
        expireRequests();
        assertTrue(files.getChunkRequests().isSilent(signature58, address(dead), NTP.getTime()));
        assertEquals(1, files.getChunkRequests().getRoom(signature58, address(dead)));
    }

    @Test
    public void unknownFileIsAskedFromAnotherPeerAtOnce() throws Exception {
        service = Service.DOCUMENT;
        FakePeer first = addPeer("127.0.0.1");
        FakePeer second = addPeer("127.0.0.2");
        prepareNetwork(first, second);
        saveMetadata(metadataBytes);
        String hash58 = chunks58.get(5);
        offer(first, hash58);
        offer(second, hash58);
        Object batch = batches().get(signature58);
        assertEquals(Collections.singletonList(hash58), sendManager(first).hashes);
        assertTrue(sendManager(second).hashes.isEmpty());
        int id = sendManager(first).ids.get(0);
        assertTrue(id > 0);

        // Not an answer to our request
        unknown(second, id);
        unknown(first, id == 1 ? 2 : id - 1);
        assertTrue(files.arbitraryDataFileRequests.containsKey(hash58));

        unknown(first, id);
        assertFalse(files.arbitraryDataFileRequests.containsKey(hash58));
        assertEquals(WINDOW, files.getChunkRequests().getRoom(signature58, address(first)));
        send(batch, first, second);
        assertEquals(Collections.singletonList(hash58), sendManager(second).hashes);

        // Nobody has it: it isn't asked for again and again...
        unknown(second, sendManager(second).ids.get(0));
        send(batch, first, second);
        send(batch, first, second);
        assertEquals(1, sendManager(first).hashes.size());
        assertEquals(1, sendManager(second).hashes.size());

        // ...but once more when it is offered again
        offer(first, hash58);
        assertEquals(Arrays.asList(hash58, hash58), sendManager(first).hashes);

        // Now only as a relay, which isn't asked again without a new offer
        unknown(first, sendManager(first).ids.get(1));
        offer(first, 2, false, hash58);
        assertEquals(3, sendManager(first).hashes.size());
        expireRequests();
        send(batch, first, second);
        send(batch, first, second);
        assertEquals(3, sendManager(first).hashes.size());
    }

    @Test
    public void unknownFileThatAnotherPeerIsAskedForStaysRequested() throws Exception {
        FakePeer first = addPeer("127.0.0.1");
        FakePeer second = addPeer("127.0.0.2");
        prepareNetwork(first, second);
        saveMetadata(metadataBytes);
        String hash58 = chunks58.get(0);
        offer(first, hash58);
        offer(second, hash58);
        assertEquals(Collections.singletonList(hash58), sendManager(second).hashes);
        unknown(first, sendManager(first).ids.get(0));
        assertTrue(files.arbitraryDataFileRequests.containsKey(hash58));
        assertTrue(files.getChunkRequests().isRequested(hash58, address(second)));
        assertFalse(files.getChunkRequests().isRequested(hash58, address(first)));
    }

    @Test
    public void startThatNobodyCanDeliverIsSearchedAgain() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        prepareNetwork(peer);
        saveMetadata(metadataBytes);
        readerSearched();
        for (int index = 1; index < CHUNK_COUNT; index++) {
            saveChunk(index);
        }
        offer(peer, chunks58.get(0));
        tick();
        assertEquals(1, searches());

        // Too early to search again, but it is time to
        expireRequests(12_100L);
        tick();
        assertEquals(1, searches());
        expireRequests(3_000L);
        tick();
        assertEquals(2, searches());
        tick();
        assertEquals(2, searches());

        // Not for ever: the reader does that, as long as there is one
        for (int i = 0; i < 5; i++) {
            expireRequests(15_100L);
            tick();  // Asks the peer again: it may be on its way now
            advance(3_100L);
            tick();
        }
        assertEquals(4, searches());
    }

    @Test
    public void nothingIsSearchedAgainWithoutNeed() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        FakePeer other = addPeer("127.0.0.2");
        prepareNetwork(peer, other);
        saveMetadata(metadataBytes);
        readerSearched();
        advance(20_000L);
        offer(peer, chunks58.toArray(new String[0]));
        tick();  // The first ones are on their way, and the peer has the next ones too
        assertEquals(1, searches());

        advance(2_000L);
        offer(other, chunks58.toArray(new String[0]));
        advance(2_000L);
        tick();  // No sign of the first peer, but the second one was asked later
        assertEquals(1, searches());

        advance(1_100L);
        tick();
        assertEquals(2, searches());
    }

    @Test
    public void silentPeersOfferIsNoReasonToWait() throws Exception {
        FakePeer first = addPeer("127.0.0.1");
        FakePeer silent = addPeer("127.0.0.2");
        prepareNetwork(first, silent);
        saveMetadata(metadataBytes);
        saveChunk(CHUNK_COUNT - 1);
        for (int index = 1; index < 11; index++) {
            saveChunk(index);
        }
        readerSearched();
        request(silent, chunks58.get(30));
        expireRequests();
        advance(5_000L);
        offer(first, chunks58.get(0));
        offer(silent, chunks58.get(0));
        advance(3_100L);
        tick();
        assertTrue(sendManager(silent).hashes.isEmpty());
        assertEquals(2, searches());
    }

    @Test
    public void metadataThatNobodyCanDeliverIsSearchedAgain() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        prepareNetwork(peer);
        readerSearched();
        offer(peer, metadata58, chunks58.get(0));
        tick();
        unknown(peer, sendManager(peer).ids.get(0));
        // Once the replies to the last search are in, then less often
        for (int search = 1; search <= 3; search++) {
            advance(search == 1 ? 4_500L : 9_500L);
            tick();
            assertEquals(search, searches());
            advance(600L);
            tick();
            assertEquals(search + 1, searches());
        }

        // Not if it's no video or audio file
        service = Service.DOCUMENT;
        write(batches().get(signature58), "transactionData", transaction(true));
        write(batches().get(signature58), "earlySearches", 0);
        advance(15_100L);
        tick();
        assertEquals(4, searches());
    }

    @Test
    public void startThatNobodyOfferedIsSearchedAgain() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        prepareNetwork(peer);
        saveMetadata(metadataBytes);
        readerSearched();
        offer(peer, chunks58.get(3));
        Object batch = batches().get(signature58);
        write(batch, "transactionData", transaction(true));
        receive(batch, 3, peer);  // All that was offered
        assertTrue(pending(batch).isEmpty());
        for (int search = 2; search <= 4; search++) {
            advance(15_100L);
            tick();
            assertEquals(search, searches());
        }
        // That's all we can do
        advance(15_100L);
        tick();
        assertEquals(4, searches());
        assertTrue(batches().isEmpty());
    }

    @Test
    public void startIsSearchedAgainAlsoWhenTheMetadataCameLast() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        prepareNetwork(peer);
        readerSearched();
        offer(peer, metadata58, chunks58.get(3));
        Object batch = batches().get(signature58);
        write(batch, "transactionData", transaction(true));
        write(batch, "firstSeenTime", NTP.getTime() - 5_001L);
        tick();  // The metadata is slow, so the chunk doesn't wait for it any longer
        receive(batch, 3, peer);
        saveMetadata(metadataBytes);
        pending(batch).remove(metadata58);
        files.forgetChunkRequest(metadata58);
        assertNull(read(batch, "requestOrder"));

        advance(15_100L);
        write(batch, "lastUpdatedTime", 0L);  // Long idle, so only the search keeps it
        tick();
        assertEquals(2, searches());
        assertTrue(batches().containsKey(signature58));
    }

    @Test
    public void finishedDownloadIsNotSearchedAgain() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        prepareNetwork(peer);
        saveMetadata(metadataBytes);
        readerSearched();
        offer(peer, chunks58.get(3));
        Object batch = batches().get(signature58);
        write(batch, "transactionData", transaction(true));
        receive(batch, 3, peer);
        advance(15_100L);
        Path completeFile = ArbitraryDataFile.getOutputFilePath(Base58.encode(transaction(true).getData()), signature, true);
        Files.write(completeFile, new byte[] {1});
        tick();
        assertEquals(1, searches());

        Files.delete(completeFile);
        batches().put(signature58, batch);
        files.markSignatureCompleted(signature58);
        tick();
        assertEquals(1, searches());

        files.clearSignatureCompleted(signature58);
        batches().put(signature58, batch);
        tick();
        assertEquals(2, searches());
    }

    @Test
    public void earlySearchDoesntHoldBackTheReadersNext() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        prepareNetwork(peer);
        ArbitraryDataFileListManager manager = ArbitraryDataFileListManager.getInstance();
        Method search = ArbitraryDataFileListManager.class.getDeclaredMethod("broadcastFileListRequest", ArbitraryTransactionData.class);
        search.setAccessible(true);
        assertNotNull(search.invoke(manager, transaction(true)));
        advance(14_000L);
        assertFalse(manager.searchEarly(transaction(true), 15_000L));
        advance(1_500L);
        assertTrue(manager.searchEarly(transaction(true), 15_000L));
        assertEquals(2, searches());
        assertEquals(1, readersSearches());

        // The reader's next one goes out as usual, and the next early one has to wait for both
        advance(9_500L);
        assertNotNull(search.invoke(manager, transaction(true)));
        assertEquals(3, searches());
        advance(14_000L);
        assertNull(search.invoke(manager, transaction(true)));
        assertFalse(manager.searchEarly(transaction(true), 15_000L));
        advance(1_500L);
        assertTrue(manager.searchEarly(transaction(true), 15_000L));
        advance(1_000L);
        assertFalse(manager.searchEarly(transaction(true), 15_000L));
        assertEquals(4, searches());
        assertEquals(2, readersSearches());

        // It needs no search before it, and forgets with the others
        manager.removeFromSignatureRequests(signature58);
        assertTrue(manager.searchEarly(transaction(true), 15_000L));
        assertEquals(5, searches());
        assertEquals(0, readersSearches());
        assertNotNull(search.invoke(manager, transaction(true)));
        assertEquals(6, searches());
        assertEquals(1, readersSearches());
    }

    @Test
    public void earlySearchesEndWhenTheReaderSearchedTooOften() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        prepareNetwork(peer);
        ArbitraryDataFileListManager manager = ArbitraryDataFileListManager.getInstance();
        for (int i = 0; i < 11; i++) {
            readerSearched();
        }
        advance(5_100L);
        assertTrue(manager.searchEarly(transaction(true), 5_000L));
        assertEquals(11, readersSearches());

        readerSearched();
        advance(15_100L);
        assertFalse(manager.searchEarly(transaction(true), 5_000L));
        advance(45_000L);
        assertTrue(manager.searchEarly(transaction(true), 5_000L));
    }

    @Test
    public void relayThatHasTheChunkItselfNowIsAskedAgain() throws Exception {
        FakePeer relay = addPeer("127.0.0.1");
        prepareNetwork(relay);
        saveMetadata(metadataBytes);
        offer(relay, 1, false, chunks58.get(0), chunks58.get(1), chunks58.get(2));
        assertEquals(3, sendManager(relay).hashes.size());

        // Its answer may still come
        advance(2_900L);
        offer(relay, chunks58.get(0));
        assertEquals(3, sendManager(relay).hashes.size());

        // It got lost, as we heard nothing for a while
        advance(200L);
        offer(relay, chunks58.get(1));
        assertEquals(Arrays.asList(chunks58.get(1)), sendManager(relay).hashes.subList(3, sendManager(relay).hashes.size()));
    }

    @Test
    public void holderThatOffersAChunkAgainIsAskedAgain() throws Exception {
        FakePeer holder = addPeer("127.0.0.1");
        prepareNetwork(holder);
        saveMetadata(metadataBytes);
        offer(holder, chunks58.get(0), chunks58.get(1));
        assertEquals(2, sendManager(holder).hashes.size());
        advance(1_000L);
        receive(batches().get(signature58), 0, holder);
        advance(2_900L);
        offer(holder, chunks58.get(1));
        assertEquals(2, sendManager(holder).hashes.size());

        // Nothing came for a while. It happens again
        for (int times = 1; times <= 2; times++) {
            advance(3_100L);
            offer(holder, chunks58.get(1));
            assertEquals(2 + times, sendManager(holder).hashes.size());
            assertEquals(chunks58.get(1), sendManager(holder).hashes.get(1 + times));
        }

        // A relay's offer says nothing about our request
        advance(3_100L);
        offer(holder, 1, false, chunks58.get(1));
        assertEquals(4, sendManager(holder).hashes.size());
    }

    @Test
    public void silentRelayIsAskedForWhatItHasItselfNow() throws Exception {
        FakePeer relay = addPeer("127.0.0.1");
        prepareNetwork(relay);
        saveMetadata(metadataBytes);
        String[] first = {chunks58.get(CHUNK_COUNT - 1), chunks58.get(0), chunks58.get(1), chunks58.get(2)};
        offer(relay, 1, false, chunks58.toArray(new String[0]));
        assertEquals(new HashSet<>(Arrays.asList(first)), new HashSet<>(sendManager(relay).hashes));
        expireRequests();
        tick();  // One more, to try
        assertEquals(5, sendManager(relay).hashes.size());

        offer(relay, first);
        List<String> askedAgain = sendManager(relay).hashes.subList(5, sendManager(relay).hashes.size());
        assertEquals(3, askedAgain.size());  // The window is 4 again, one of them is still open
        assertTrue(Arrays.asList(first).containsAll(askedAgain));
    }

    @Test
    public void relayIsTimedFromItsOwnOffer() throws Exception {
        // After its own offer we know that it needed 0.1 s, not 12 s, so we won't wait long for the next chunk
        assertFalse(isWaitedForLong(addPeer("127.0.0.1"), 0));
    }

    @Test
    public void relayIsNotTimedFromAForwardedOffer() throws Exception {
        assertTrue(isWaitedForLong(addPeer("127.0.0.1"), 3));
    }

    private boolean isWaitedForLong(FakePeer relay, int hopsOfTheOffer) throws Exception {
        prepareNetwork(relay);
        saveMetadata(metadataBytes);
        String[] first = {chunks58.get(0), chunks58.get(1), chunks58.get(2)};
        offer(relay, 1, false, first);
        expireRequests();
        offer(relay, hopsOfTheOffer, true, first);
        assertEquals(6, sendManager(relay).hashes.size());

        advance(100L);
        receive(batches().get(signature58), 0, relay);
        advance(5_000L);
        return files.getChunkRequests().isOnItsWay(chunks58.get(1), 3_000L, NTP.getTime());
    }

    @Test
    public void onlyTheStartOfAVideoIsSearchedAgain() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        prepareNetwork(peer);
        saveMetadata(metadataBytes);
        readerSearched();
        advance(20_000L);
        saveChunk(CHUNK_COUNT - 1);
        for (int index = 0; index < 10; index++) {
            saveChunk(index);
        }
        offer(peer, chunks58.get(30));  // 10 is missing, and nobody offered it. It's the last one that counts
        saveChunk(10);
        tick();
        assertEquals(1, searches());
        Files.delete(ArbitraryDataFile.fromHash58(chunks58.get(10), signature).getFilePath());
        tick();
        assertEquals(2, searches());

        service = Service.DOCUMENT;
        batches().clear();
        files.forgetChunkRequest(chunks58.get(30));
        advance(20_000L);
        offer(peer, chunks58.get(30));
        Object batch = batches().get(signature58);
        write(batch, "transactionData", transaction(true));
        tick();
        assertEquals(2, searches());
    }

    @Test
    public void metadataAlreadyOnDiskIsNotRequestedAgain() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addPending(batch, metadata58, peer);
        addChunks(batch, peer);

        send(batch, peer);

        List<String> sent = sendManager(peer).hashes;
        assertFalse(sent.contains(metadata58));
        assertFalse(pending(batch).containsKey(metadata58));
        assertEquals(chunks58.get(CHUNK_COUNT - 1), sent.get(0));
        assertEquals(chunks58.get(0), sent.get(1));
    }

    @Test
    public void metadataThatCameAnotherWayLeavesNoRequest() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        Object batch = batch(transaction(true));
        addPending(batch, metadata58, peer);
        send(batch, peer);
        assertTrue(files.arbitraryDataFileRequests.containsKey(metadata58));

        saveMetadata(metadataBytes);
        addPending(batch, chunks58.get(0), peer);
        expireRequests();
        addPending(batch, metadata58, peer);
        request(peer, metadata58);
        send(batch, peer);
        assertEquals(Collections.singleton(chunks58.get(0)), files.arbitraryDataFileRequests.keySet());
    }

    @Test
    public void onlyFilesOfTheResourceAreRequested() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        String completeFile = Base58.encode(transaction(true).getData());
        addPending(batch, "junk", peer);
        addPending(batch, completeFile, peer);
        addPending(batch, chunks58.get(0), peer);

        send(batch, peer);

        assertEquals(Arrays.asList(chunks58.get(0), completeFile), sendManager(peer).hashes);
        assertEquals(new HashSet<>(sendManager(peer).hashes), pending(batch).keySet());
    }

    @Test
    public void unreadableMetadataFallsBackToUnorderedRequests() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        // Bytes that are not JSON under the metadata's name, as a half-written file would be
        saveMetadata("{\"chunks\":[".getBytes(StandardCharsets.UTF_8));
        Object batch = batch(transaction(true));
        addChunks(batch, peer);

        send(batch, peer);

        assertEquals(WINDOW, sendManager(peer).hashes.size());
    }

    @Test
    public void onlyTheDataFileOfAResourceWithoutMetadataIsRequested() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        Object batch = batch(transaction(false));
        String completeFile = Base58.encode(transaction(false).getData());
        addPending(batch, "junk", peer);
        addPending(batch, completeFile, peer);

        send(batch, peer);

        assertEquals(Collections.singletonList(completeFile), sendManager(peer).hashes);
        assertEquals(Collections.singleton(completeFile), pending(batch).keySet());
    }

    // Offers and the batch tick. These need the (unstarted) network singletons, see prepareNetwork()

    @Test
    public void offerForAChunkInFlightIsKept() throws Exception {
        FakePeer first = addPeer("127.0.0.1");
        FakePeer second = addPeer("127.0.0.2");
        prepareNetwork(first, second);
        saveMetadata(metadataBytes);
        String chunk = chunks58.get(20);
        offer(first, chunk);
        assertEquals(Collections.singletonList(chunk), sendManager(first).hashes);

        offer(second, chunk);
        Object batch = batches().get(signature58);
        send(batch, first, second);
        assertTrue(sendManager(second).hashes.isEmpty());  // It isn't urgent

        offer(first, chunk);   // We are waiting for it already, the other one is next
        assertEquals(Collections.singleton(address(first)), files.getTriedPeersForChunk(signature58, chunk));

        expireRequests();
        send(batch, first, second);
        assertEquals(Collections.singletonList(chunk), sendManager(second).hashes);
        assertEquals(1, sendManager(first).hashes.size());
    }

    @Test
    public void arrivedChunkMakesRoomForTheNextOnes() throws Exception {
        ArbitraryDataFileRequestThread stopped = requests;
        requests = construct(ArbitraryDataFileRequestThread.class);
        ((ScheduledThreadPoolExecutor) read(requests, "batchScheduler")).getQueue().clear();  // No batch runs of its own
        FakePeer peer = addPeer("127.0.0.1");
        prepareNetwork(peer);
        saveMetadata(metadataBytes);
        offer(peer, chunks58.toArray(new String[0]));
        assertEquals(WINDOW, sendManager(peer).hashes.size());
        Object batch = batches().get(signature58);

        advance(500L);
        long now = NTP.getTime();
        for (int index : new int[] {CHUNK_COUNT - 1, 0}) {
            receive(batch, index, peer);
        }
        requests.onChunkReceived(signature58, chunks58.get(CHUNK_COUNT - 1), peer);
        requests.onChunkReceived(signature58, chunks58.get(0), peer);
        assertEquals(WINDOW, sendManager(peer).hashes.size());
        assertTrue((long) read(batch, "lastReceivedTime") >= now);
        for (int i = 0; i < 100 && sendManager(peer).hashes.size() < WINDOW + 4; i++) {
            Thread.sleep(50L);
        }
        assertEquals(chunks58.subList(3, 7), sendManager(peer).hashes.subList(WINDOW, WINDOW + 4));

        // And the next one again
        receive(batch, 1, peer);
        requests.onChunkReceived(signature58, chunks58.get(1), peer);
        for (int i = 0; i < 100 && sendManager(peer).hashes.size() < WINDOW + 6; i++) {
            Thread.sleep(50L);
        }
        assertEquals(WINDOW + 6, sendManager(peer).hashes.size());

        // The peer doesn't have the next one: that makes room too
        files.getChunkRequests().forget(chunks58.get(3));  // As onFileUnknown does
        Thread.sleep(250L);
        requests.onChunkUnknown(chunks58.get(3), peer);
        for (int i = 0; i < 100 && sendManager(peer).hashes.size() < WINDOW + 7; i++) {
            Thread.sleep(50L);
        }
        assertEquals(WINDOW + 7, sendManager(peer).hashes.size());

        // Nothing happens after the shutdown, or without a batch
        stopSchedulers(requests);
        requests.onChunkReceived(signature58, chunks58.get(2), peer);
        requests.onChunkReceived("other", chunks58.get(2), peer);
        requests = stopped;
    }

    @Test
    public void peersOfADownload() throws Exception {
        ((ScheduledThreadPoolExecutor) read(requests, "batchScheduler")).getQueue().clear();  // No batch runs of its own
        FakePeer first = addPeer("127.0.0.1");
        FakePeer second = addPeer("127.0.0.2");
        prepareNetwork(first, second);
        saveMetadata(metadataBytes);
        assertNull(requests.getDetailedPeersForSignature(signature58));
        offer(first, chunks58.toArray(new String[0]));
        offer(second, chunks58.get(0), chunks58.get(1));
        assertEquals(List.of("node-127.0.0.1 " + CHUNK_COUNT + " 0", "node-127.0.0.2 2 0"), describePeers());

        requests.onChunkReceived(signature58, chunks58.get(0), second);
        requests.onChunkReceived(signature58, chunks58.get(0), first);  // Once more: doesn't count
        requests.onChunkReceived(signature58, chunks58.get(1), second);
        requests.onChunkReceived(signature58, chunks58.get(2), first);
        // The second one has sent all it had, and is still listed
        assertEquals(List.of("node-127.0.0.1 " + (CHUNK_COUNT - 3) + " 1", "node-127.0.0.2 0 2"), describePeers());

        // But not when it is gone, until it comes back
        NetworkData.getInstance().removeHandshakedPeer(second);
        assertEquals(List.of("node-127.0.0.1 " + (CHUNK_COUNT - 3) + " 1"), describePeers());
        NetworkData.getInstance().addHandshakedPeer(second);
        assertEquals(2, describePeers().size());
    }

    private List<String> describePeers() {
        return requests.getDetailedPeersForSignature(signature58).stream()
                .map(details -> details.peer.getPeersNodeId() + " " + details.chunksAvailable + " " + details.chunksReceived)
                .sorted()
                .collect(Collectors.toList());
    }

    @Test
    public void laterOfferIsAskedAtOnce() throws Exception {
        FakePeer first = addPeer("127.0.0.1");
        FakePeer second = addPeer("127.0.0.2");
        prepareNetwork(first, second);
        saveMetadata(metadataBytes);
        offer(first, chunks58.toArray(new String[0]));
        offer(second, chunks58.toArray(new String[0]));
        assertEquals(sendManager(first).hashes, sendManager(second).hashes);  // The first ones, from both

        FakePeer third = addPeer("127.0.0.3");
        NetworkData.getInstance().addConnectedPeer(third);
        NetworkData.getInstance().addHandshakedPeer(third);
        restore.add(() -> NetworkData.getInstance().removeConnectedPeer(third));
        offer(third, chunks58.toArray(new String[0]));
        assertEquals(chunks58.subList(3, 7), sendManager(third).hashes);
    }

    @Test
    public void metadataIsAskedFromTwoPeersThenFromTheNext() throws Exception {
        FakePeer first = addPeer("127.0.0.1");
        FakePeer second = addPeer("127.0.0.2");
        FakePeer third = addPeer("127.0.0.3");
        prepareNetwork(first, second, third);
        for (FakePeer peer : new FakePeer[] {first, second, third}) {
            offer(peer, metadata58, chunks58.get(0));
        }
        assertEquals(Collections.singletonList(metadata58), sendManager(first).hashes);
        assertEquals(Collections.singletonList(metadata58), sendManager(second).hashes);
        assertTrue(sendManager(first).ids.get(0) > 0);
        assertTrue(sendManager(third).hashes.isEmpty());

        expireRequests();
        tick();
        assertEquals(metadata58, sendManager(third).hashes.get(0));
    }

    @Test
    public void lostMetadataRequestIsRepeated() throws Exception {
        service = Service.DOCUMENT;
        FakePeer first = addPeer("127.0.0.1");
        FakePeer second = addPeer("127.0.0.2");
        prepareNetwork(first, second);
        offer(first, metadata58, chunks58.get(0));
        offer(second, metadata58, chunks58.get(0));
        assertEquals(Arrays.asList(metadata58, chunks58.get(0)), sendManager(first).hashes);
        assertTrue(sendManager(second).hashes.isEmpty());

        expireRequests();
        tick();
        assertEquals(metadata58, sendManager(second).hashes.get(0));
    }

    @Test
    public void downloadIsKeptWhileChunksArrive() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        prepareNetwork(peer);
        saveMetadata(metadataBytes);
        long now = NTP.getTime();
        Object batch = batch(transaction(true), now - 900_000L);
        addPending(batch, chunks58.get(0), peer);
        batches().put(signature58, batch);

        write(batch, "lastReceivedTime", now - 290_000L);
        tick();
        assertTrue(batches().containsKey(signature58));
        assertFalse(files.getTriedPeersForChunk(signature58, chunks58.get(0)).isEmpty());

        write(batch, "lastReceivedTime", now - 300_001L);
        advance(500L);
        receive(batch, 0, peer);
        assertEquals(WINDOW + 1, files.getChunkRequests().getRoom(signature58, address(peer)));
        addPending(batch, chunks58.get(1), peer);
        request(peer, chunks58.get(1));
        tick();
        assertFalse(batches().containsKey(signature58));
        assertTrue(files.getTriedPeersForChunk(signature58, chunks58.get(1)).isEmpty());
        files.forgetChunkRequest(chunks58.get(1));
        assertEquals(WINDOW, files.getChunkRequests().getRoom(signature58, address(peer)));  // Forgotten too
    }

    @Test
    public void cancelledDownloadBringsNothingBack() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        prepareNetwork(peer);
        saveMetadata(metadataBytes);
        offer(peer, chunks58.toArray(new String[0]));
        assertEquals(WINDOW, sendManager(peer).hashes.size());

        requests.cancelDownload(signature58);

        assertTrue(batches().isEmpty());
        assertTrue(files.arbitraryDataFileRequests.isEmpty());
        assertTrue(((Map<?, ?>) read(files, "arbitraryDataFileRequestedGuard")).isEmpty());
        assertTrue(files.getTriedPeersForChunk(signature58, chunks58.get(0)).isEmpty());
        files.setMetadataHashForSignature(signature, Base58.decode(metadata58));
        files.receivedArbitraryDataFile(peer, new ArbitraryDataFile("chunk 0".getBytes(StandardCharsets.UTF_8), signature, false));
        assertFalse(ArbitraryDataFile.fromHash58(chunks58.get(0), signature).exists());
        offer(peer, chunks58.get(0));   // A late reply
        tick();
        assertTrue(batches().isEmpty());
        assertEquals(WINDOW, sendManager(peer).hashes.size());
    }

    /** The user deletes it when the offers were let in already, but have no batch yet or aren't asked for yet. */
    @Test
    public void downloadCancelledWhileOffersAreProcessedBringsNothingBack() throws Exception {
        service = Service.DOCUMENT;
        FakePeer peer = addPeer("127.0.0.1");
        prepareNetwork(peer);
        saveMetadata(metadataBytes);
        for (boolean hasBatch : new boolean[] {false, true}) {
            files.clearSignatureCompleted(signature58);
            AtomicBoolean isCancelled = new AtomicBoolean(false);
            Step cancel = () -> {
                assertEquals(hasBatch, requests.isDownloading(signature58));
                requests.cancelDownload(signature58);
                isCancelled.set(true);
            };
            ArbitraryDataFileManager files = spy(this.files);
            if (hasBatch) {
                whenReadFromRepository = () -> {};
                doAnswer(call -> {
                    if (!isCancelled.get()) cancel.run();
                    return null;
                }).when(files).loadFromRelayCache(anyString());
            } else {
                whenReadFromRepository = cancel;
            }
            List<ArbitraryFileListResponseInfo> offers = chunks58.subList(0, 10).stream()
                    .map(hash58 -> new ArbitraryFileListResponseInfo(hash58, signature58, peer, "node", NTP.getTime(), NTP.getTime(), 0, false))
                    .collect(Collectors.toList());
            requests.processFileHashes(NTP.getTime(), offers, files);
            assertTrue(isCancelled.get());
            assertFalse(requests.isDownloading(signature58));
            assertTrue(sendManager(peer).hashes.isEmpty());
        }

        // The metadata is asked for before that
        Files.delete(ArbitraryDataFile.getOutputFilePath(metadata58, signature, false));
        files.clearSignatureCompleted(signature58);
        whenReadFromRepository = () -> requests.cancelDownload(signature58);
        offer(peer, metadata58, chunks58.get(0));
        assertEquals(Collections.singletonList(metadata58), sendManager(peer).hashes);
        assertFalse(files.getChunkRequests().isRequested(metadata58));
        assertTrue(files.arbitraryDataFileRequests.isEmpty());
        files.setMetadataHashForSignature(signature, Base58.decode(metadata58));
        files.receivedArbitraryDataFile(peer, new ArbitraryDataFile(metadataBytes, signature, false));
        assertFalse(ArbitraryDataFile.fromHash58(metadata58, signature).exists());
    }

    /** It counts as completed too, but its metadata may still be missing. */
    @Test
    public void smallFileThatArrivesWhileOffersAreProcessedStillGetsItsMetadata() throws Exception {
        service = Service.THUMBNAIL;
        size = 100_000;
        String data58 = Base58.encode(transaction(true).getData());
        FakePeer first = addPeer("127.0.0.1");
        FakePeer second = addPeer("127.0.0.2");
        prepareNetwork(first, second);
        offer(first, metadata58, data58);
        assertTrue(sendManager(first).hashes.contains(metadata58));
        whenReadFromRepository = () -> {
            Files.write(ArbitraryDataFile.getOutputFilePath(data58, signature, true), new byte[] {1});
            files.clearChunkReceived(data58, signature58);
            requests.onChunkReceived(signature58, data58, first);
            files.markSignatureCompleted(signature58);
        };
        offer(second, metadata58, data58);
        assertTrue(requests.isDownloading(signature58));

        // The first peer's answer is lost
        for (int i = 0; i < 4; i++) {
            expireRequests();
            tick();
        }
        assertTrue(sendManager(second).hashes.contains(metadata58));
    }

    /** E.g. on a disk that can only be read. It would be downloaded again and again, from everybody who has it. */
    @Test
    public void chunkThatCannotBeSavedIsAskedOncePerOffer() throws Exception {
        service = Service.DOCUMENT;
        FakePeer first = addPeer("127.0.0.1");
        FakePeer second = addPeer("127.0.0.2");
        prepareNetwork(first, second);
        files.setMetadataHashForSignature(signature, Base58.decode(metadata58));  // So that no DB is needed
        String hash58 = chunks58.get(0);
        Path folder = ArbitraryDataFile.getOutputFilePath(hash58, signature, false).getParent();
        Files.createDirectories(folder.getParent());
        Files.createFile(folder);  // So it can't be created
        offer(first, hash58);
        offer(second, hash58);
        for (int i = 0; i < 6; i++) {
            deliver(hash58, first);
            deliver(hash58, second);
            advance(2_000L);
            tick();
        }
        assertEquals(1, sendManager(first).hashes.size());
        assertEquals(1, sendManager(second).hashes.size());

        Files.delete(folder);
        offer(second, hash58);
        assertEquals(2, sendManager(second).hashes.size());
        deliver(hash58, second);
        assertTrue(ArbitraryDataFile.fromHash58(hash58, signature).exists());
        assertTrue(pending(batches().get(signature58)).isEmpty());
    }

    /** The peer sends the first chunk, if it was asked for it. */
    private void deliver(String hash58, FakePeer peer) throws Exception {
        if (files.getChunkRequests().isRequested(hash58, address(peer))) {
            runWithLiveBatches(() -> files.receivedArbitraryDataFile(peer,
                    new ArbitraryDataFile(chunk(chunks58.indexOf(hash58)), signature, false)));
        }
    }

    @Test
    public void cancelledDownloadIsNotSearchedAgain() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        prepareNetwork(peer);
        saveMetadata(metadataBytes);
        ArbitraryDataFileListManager manager = ArbitraryDataFileListManager.getInstance();
        readerSearched();
        offer(peer, chunks58.get(0));
        Object batch = batches().get(signature58);
        write(batch, "transactionData", transaction(true));
        advance(15_100L);

        // Cancelled while the batch run is busy with it
        Thread cancel = new Thread(() -> requests.cancelDownload(signature58));
        synchronized (batch) {
            cancel.start();
            for (int i = 0; i < 100 && !batches().isEmpty(); i++) {
                Thread.sleep(20L);
            }
            assertTrue(files.isSignatureRecentlyCompleted(signature58));  // Late replies are ignored already
            assertTrue(manager.searchEarly(transaction(true), 15_000L));  // Sent just before
            assertFalse(files.isSignatureRecentlyCompleted(signature58));
        }
        cancel.join(5_000L);
        assertTrue(files.isSignatureRecentlyCompleted(signature58));
        Map<?, ?> openSearches = (Map<?, ?>) read(manager, "arbitraryDataFileListRequests");
        assertTrue(openSearches.values().stream().noneMatch(search -> signature58.equals(((Triple<?, ?, ?>) search).getA())));

        // Or just after
        files.clearSignatureCompleted(signature58);
        advance(15_100L);
        Method method = ArbitraryDataFileRequestThread.class.getDeclaredMethod("searchAgainIfStuck",
                batch.getClass(), ArbitraryDataFileManager.class, PeerList.class, long.class);
        method.setAccessible(true);
        PeerList connected = new PeerList(new ArrayList<Peer>(Collections.singletonList(peer)));
        assertEquals(false, method.invoke(requests, batch, files, connected, NTP.getTime()));
        assertEquals(2, searches());
        batches().put(signature58, batch);
        Object order = read(batch, "requestOrder");
        write(batch, "transactionData", transaction(false));  // Nor one that has no metadata to wait for
        write(batch, "requestOrder", null);
        assertEquals(false, method.invoke(requests, batch, files, connected, NTP.getTime()));
        write(batch, "transactionData", transaction(true));
        write(batch, "requestOrder", order);
        assertEquals(true, method.invoke(requests, batch, files, connected, NTP.getTime()));
        assertEquals(3, searches());
    }

    @Test
    public void newSearchAfterCancellingIsAnswered() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        prepareNetwork(peer);
        saveMetadata(metadataBytes);
        requests.cancelDownload(signature58);

        Thread.currentThread().interrupt();   // Don't wait for replies
        ArbitraryDataFileListManager.getInstance().fetchArbitraryDataFileList(transaction(true));
        assertFalse(files.isSignatureRecentlyCompleted(signature58));
        offer(peer, chunks58.get(0));
        assertTrue(sendManager(peer).hashes.contains(chunks58.get(0)));
    }

    @Test
    public void requestsToASinglePeerDontHoldBackTheNextSearch() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        prepareNetwork(peer);
        ArbitraryDataFileListManager lists = ArbitraryDataFileListManager.getInstance();
        lists.addToSignatureRequests(signature58, true, false);
        long firstSearch = lists.lastRequestForSignature(signature);

        advance(10_000);
        lists.addToSignatureRequests(signature58, false, true);
        assertTrue(lists.lastRequestForSignature(signature) >= firstSearch + 10_000);
        assertTrue(lists.isSignatureRateLimited(signature));   // Neither kind so soon

        advance(6_000);
        assertFalse(lists.isSignatureRateLimited(signature));  // 16 s after the search, 6 s after the other one
        Thread.currentThread().interrupt();   // Don't wait for replies
        lists.fetchArbitraryDataFileList(transaction(true));
        assertTrue(lists.lastRequestForSignature(signature) >= firstSearch + 16_000);

        advance(9_000);
        assertTrue(lists.isSignatureRateLimited(signature));   // A search holds back the direct ones
        advance(2_000);
        assertFalse(lists.isSignatureRateLimited(signature));

        lists.removeFromSignatureRequests(signature58);
        assertEquals(0, lists.lastRequestForSignature(signature));
    }

    @Test
    public void oldSearchTimesAreForgotten() throws Exception {
        ArbitraryDataFileListManager lists = ArbitraryDataFileListManager.getInstance();
        lists.addToSignatureRequests(signature58, true, false);
        advance(23 * 60 * 60 * 1000L);
        lists.addToSignatureRequests(signature58, false, true);
        advance(2 * 60 * 60 * 1000L);
        lists.cleanupRequestCache(NTP.getTime());
        assertTrue(lists.lastRequestForSignature(signature) > 0);   // Asked a peer 2 hours ago

        ((Map<String, Long>) read(lists, "lastEarlySearches")).put(signature58, NTP.getTime());
        lists.cleanupRequestCache(NTP.getTime());
        assertEquals(1, ((Map<?, ?>) read(lists, "lastEarlySearches")).size());

        advance(25 * 60 * 60 * 1000L);
        lists.cleanupRequestCache(NTP.getTime());
        assertEquals(0, lists.lastRequestForSignature(signature));
        assertTrue(((Map<?, ?>) read(lists, "lastEarlySearches")).isEmpty());
    }

    @Test
    public void blockingTheNameStopsTheDownload() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        prepareNetwork(peer);
        saveMetadata(metadataBytes);
        offer(peer, chunks58.toArray(new String[0]));
        tick();
        assertTrue(batches().containsKey(signature58));

        ResourceListManager.getInstance().addToList("blockedNames", "order-test", false);
        tick();
        assertTrue(batches().isEmpty());
        assertTrue(files.arbitraryDataFileRequests.isEmpty());
    }

    @Test
    public void deletingAResourceStopsItsDownload() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        prepareNetwork(peer);
        Map<String, Object> live = batches(ArbitraryDataFileRequestThread.getInstance());
        live.put(signature58, batch(transaction(true)));
        restore.add(() -> live.remove(signature58));

        ArbitraryTransactionUtils.deleteCompleteFileAndChunks(transaction(true));

        assertFalse(live.containsKey(signature58));
    }

    @Test
    public void lostRequestsFollowNetworkTime() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        prepareNetwork(peer);
        advance(-60_000L);   // This PC's clock is a minute fast
        request(peer, "a");

        files.cleanupRequestCache(System.currentTimeMillis());
        assertEquals(1, files.arbitraryDataFileRequests.size());

        advance(12_100L);
        files.cleanupRequestCache(System.currentTimeMillis());
        assertTrue(files.arbitraryDataFileRequests.isEmpty());
        assertFalse(files.getChunkRequests().isRequested("a", address(peer)));
    }

    // Helpers

    /**
     * Makes the given peers the connected data peers, and the resource's transaction the only one in the
     * repository. Nothing is started: no sockets, no Core, no DB.
     */
    private void prepareNetwork(FakePeer... connected) throws Exception {
        restoreLater(BlockChain.class, "instance");
        restoreLater(GenesisBlock.class, "genesisBlockData");
        restoreLater(GenesisBlock.class, "transactionsData");
        restoreLater(GenesisBlock.class, "initialAssets");
        restoreLater(Controller.class, "instance");
        restoreLater(ResourceListManager.class, "instance");
        restoreLater(ArbitraryDataFileListManager.class, "instance");
        RepositoryFactory oldFactory = RepositoryManager.getRepositoryFactory();
        restore.add(() -> RepositoryManager.setRepositoryFactory(oldFactory));
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
            restore.add(() -> Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME));
        }
        if (BlockChain.getInstance() == null) BlockChain.fileInstance("", null);

        write(Settings.getInstance(), "listsPath", temporaryFolder.newFolder("lists").getAbsolutePath());
        write(ResourceListManager.class, "instance", null);
        write(ArbitraryDataFileListManager.class, "instance", null);
        stopSchedulers(ArbitraryDataFileListManager.getInstance());

        TransactionRepository transactions = proxy(TransactionRepository.class, (p, method, args) -> {
            if (method.getName().equals("fromSignatures")) {
                whenReadFromRepository.run();
                return new ArrayList<>(Collections.singletonList(transaction(true)));
            }
            throw new AssertionError("Unexpected transaction repository call: " + method);
        });
        Repository repository = proxy(Repository.class, (p, method, args) -> {
            if (method.getName().equals("getTransactionRepository")) return transactions;
            if (method.getName().equals("close")) return null;
            throw new AssertionError("Unexpected repository call: " + method);
        });
        RepositoryManager.setRepositoryFactory(proxy(RepositoryFactory.class, (p, method, args) -> {
            if (method.getName().equals("getRepository")) return repository;
            throw new AssertionError("Unexpected factory call: " + method);
        }));

        for (FakePeer peer : connected) {
            NetworkData.getInstance().addConnectedPeer(peer);
            NetworkData.getInstance().addHandshakedPeer(peer);
            restore.add(() -> NetworkData.getInstance().removeConnectedPeer(peer));
        }
    }

    private void restoreLater(Class<?> type, String field) throws Exception {
        Object value = read(type, field);
        restore.add(() -> {
            try {
                write(type, field, value);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }

    /** Hands these offers to the request thread, as after a search. */
    private void offer(FakePeer peer, String... hashes58) throws Exception {
        offer(peer, 0, false, hashes58);
    }

    private void offer(FakePeer peer, int hops, boolean isDirect, String... hashes58) throws Exception {
        List<ArbitraryFileListResponseInfo> offers = new ArrayList<>();
        for (String hash58 : hashes58) {
            offers.add(new ArbitraryFileListResponseInfo(hash58, signature58, peer, "node-" + peer.host,
                    NTP.getTime(), NTP.getTime(), hops, isDirect));
        }
        requests.processFileHashes(NTP.getTime(), offers, files);
    }

    private void tick() throws Exception {
        Method method = ArbitraryDataFileRequestThread.class.getDeclaredMethod("processAllBatches");
        method.setAccessible(true);
        method.invoke(requests);
    }

    private Map<String, Object> batches() throws Exception {
        return batches(requests);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> batches(ArbitraryDataFileRequestThread thread) throws Exception {
        return (Map<String, Object>) read(thread, "signatureBatches");
    }

    /** Moves network time on. */
    private void advance(long milliseconds) {
        offset += milliseconds;
        NTP.setFixedOffset(offset);
    }

    /** Moves network time past the request timeout and lets the requests expire. */
    private void expireRequests() {
        expireRequests(12_100L);
    }

    private void expireRequests(long milliseconds) {
        advance(milliseconds);
        files.getChunkRequests().removeLostRequests(NTP.getTime()).forEach(files.arbitraryDataFileRequests::remove);
    }

    /** Chunk requests as sendBatchForSignature records them. */
    private void request(FakePeer peer, String... hashes58) {
        for (String hash58 : hashes58) {
            files.arbitraryDataFileRequests.put(hash58, NTP.getTime());
            files.addGuardTracking(hash58);
            files.recordChunkRequested(hash58, signature58, address(peer), 1, NTP.getTime());
        }
    }

    /** The peer sends this chunk. */
    private void receive(Object batch, int index, FakePeer peer) throws Exception {
        files.setMetadataHashForSignature(signature, Base58.decode(metadata58)); // So that no DB is needed
        files.receivedArbitraryDataFile(peer,
                new ArbitraryDataFile(chunk(index), signature, false));
        assertTrue(ArbitraryDataFile.fromHash58(chunks58.get(index), signature).exists());
        pending(batch).remove(chunks58.get(index)); // As onChunkReceived does in the live singleton
    }

    /** The peer answers that it doesn't have the file. */
    private void unknown(FakePeer peer, int id) throws Exception {
        GenericUnknownMessage message = new GenericUnknownMessage();
        message.setId(id);
        runWithLiveBatches(() -> NetworkData.getInstance().onMessage(peer, message));
    }

    /** Core tells the live singleton what arrived, so lend it our batches. */
    private void runWithLiveBatches(Step step) throws Exception {
        Map<String, Object> live = batches(ArbitraryDataFileRequestThread.getInstance());
        live.putAll(batches());
        try {
            step.run();
        } finally {
            live.keySet().removeAll(batches().keySet());
        }
    }

    /** Notes a search as the reader does, without sending it. */
    private void readerSearched() {
        ArbitraryDataFileListManager.getInstance().addToSignatureRequests(signature58, true, false);
        unsentSearches++;
    }

    /** How often anybody searched for the resource. */
    private int searches() {
        return unsentSearches + sendManager(peers.get(0)).searches.size();
    }

    /** How many of the reader's limited number of searches are used up. */
    private int readersSearches() throws Exception {
        Map<?, ?> searches = (Map<?, ?>) read(ArbitraryDataFileListManager.getInstance(), "arbitraryDataSignatureRequests");
        Triple<Integer, Integer, Long> request = (Triple<Integer, Integer, Long>) searches.get(signature58);
        return request != null ? request.getA() : 0;
    }

    private List<String> askedOf(FakePeer... some) {
        return Arrays.stream(some).flatMap(peer -> sendManager(peer).hashes.stream())
                .sorted(java.util.Comparator.comparingInt(chunks58::indexOf)).collect(Collectors.toList());
    }

    private void assertInRequestOrder(List<String> hashes) {
        // Last chunk first, then rising file index
        List<Integer> ranks = hashes.stream().map(h -> {
            int index = chunks58.indexOf(h);
            return index == CHUNK_COUNT - 1 ? -1 : index;
        }).collect(Collectors.toList());
        List<Integer> sorted = new ArrayList<>(ranks);
        Collections.sort(sorted);
        assertEquals(sorted, ranks);
    }

    private ArbitraryTransactionData transaction(boolean withMetadata) {
        return transaction(withMetadata, size);
    }

    private ArbitraryTransactionData transaction(boolean withMetadata, int size) {
        BaseTransactionData base = new BaseTransactionData(NTP.getTime(), 0, new byte[64], new byte[32], 0L, signature);
        return new ArbitraryTransactionData(base, 5, service.value, 0, size,
                "order-test", "order-test", ArbitraryTransactionData.Method.PUT, new byte[32],
                ArbitraryTransactionData.Compression.ZIP, Crypto.digest(new byte[] {1}),
                ArbitraryTransactionData.DataType.DATA_HASH,
                withMetadata ? Base58.decode(metadata58) : null, Collections.emptyList());
    }

    private void saveMetadata(byte[] bytes) throws Exception {
        Path path = ArbitraryDataFile.getOutputFilePath(metadata58, signature, true);
        Files.write(path, bytes);
    }

    private void saveChunk(int index) throws Exception {
        Path path = ArbitraryDataFile.getOutputFilePath(chunks58.get(index), signature, true);
        Files.write(path, chunk(index));
    }

    private static byte[] chunk(int index) {
        byte[] bytes = new byte[ArbitraryDataFile.CHUNK_SIZE];
        bytes[0] = (byte) index;
        return bytes;
    }

    /** A peer that answered before, in a second. */
    private FakePeer addPeer(String host) throws Exception {
        return addPeer(host, 1000);
    }

    private FakePeer addPeer(String host, Integer roundTripTime) throws Exception {
        FakePeer peer = new FakePeer(host);
        if (roundTripTime != null) {
            measure(peer, roundTripTime);
        }
        RecordingSendManager manager = new RecordingSendManager(peer);
        @SuppressWarnings("unchecked")
        Map<String, PeerSendManager> managers = (Map<String, PeerSendManager>) read(PeerSendManagement.getInstance(), "peerSendManagers");
        managers.put(peer.toString(), manager);
        peers.add(peer);
        sendManagers.add(manager);
        return peer;
    }

    private static void measure(FakePeer peer, int roundTripTime) {
        peer.getDownloadSpeedTracker().addNewTimeMetric(512 * 1024, roundTripTime);
    }

    private static String address(FakePeer peer) {
        return peer.getPeerData().getAddress().toString();
    }

    private RecordingSendManager sendManager(FakePeer peer) {
        return sendManagers.get(peers.indexOf(peer));
    }

    /** Another peer offers this chunk too. */
    private static void join(Object pendingChunk, FakePeer peer) throws Exception {
        Method method = pendingChunk.getClass().getDeclaredMethod("addPeer", Peer.class, boolean.class);
        method.setAccessible(true);
        method.invoke(pendingChunk, peer, false);
    }

    private Object batch(ArbitraryTransactionData transactionData) throws Exception {
        return batch(transactionData, NTP.getTime());
    }

    private Object batch(ArbitraryTransactionData transactionData, long firstSeenTime) throws Exception {
        Class<?> type = Class.forName(ArbitraryDataFileRequestThread.class.getName() + "$SignatureBatch");
        Constructor<?> constructor = type.getDeclaredConstructor(String.class, long.class);
        constructor.setAccessible(true);
        Object batch = constructor.newInstance(signature58, firstSeenTime);
        write(batch, "transactionData", transactionData);
        return batch;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> pending(Object batch) throws Exception {
        return (Map<String, Object>) read(batch, "pendingChunks");
    }

    /** All chunks, offered by every given peer, added in an order unrelated to the file. */
    private void addChunks(Object batch, FakePeer... offeredBy) throws Exception {
        List<Integer> order = IntStream.range(0, CHUNK_COUNT).boxed().collect(Collectors.toList());
        Collections.shuffle(order, new Random(7));
        for (int index : order) {
            addPending(batch, chunks58.get(index), offeredBy);
        }
    }

    private void addPending(Object batch, String hash58, FakePeer... offeredBy) throws Exception {
        Class<?> type = Class.forName(ArbitraryDataFileRequestThread.class.getName() + "$PendingChunk");
        Constructor<?> constructor = type.getDeclaredConstructor(ArbitraryFileListResponseInfo.class);
        constructor.setAccessible(true);
        ArbitraryFileListResponseInfo info = new ArbitraryFileListResponseInfo(hash58, signature58, offeredBy[0],
                "node-" + offeredBy[0].host, NTP.getTime(), NTP.getTime(), 0, false);
        Object chunk = constructor.newInstance(info);
        Method addPeer = type.getDeclaredMethod("addPeer", Peer.class, boolean.class);
        addPeer.setAccessible(true);
        for (FakePeer peer : offeredBy) {
            addPeer.invoke(chunk, peer, false);
        }
        pending(batch).put(hash58, chunk);
    }

    private void send(Object batch, FakePeer... connected) throws Exception {
        Method method = ArbitraryDataFileRequestThread.class.getDeclaredMethod("sendBatchForSignature",
                batch.getClass(), ArbitraryDataFileManager.class, PeerList.class);
        method.setAccessible(true);
        method.invoke(requests, batch, files, new PeerList(new ArrayList<Peer>(Arrays.asList(connected))));
    }

    private static <T> T construct(Class<T> type) throws Exception {
        Constructor<T> constructor = type.getDeclaredConstructor();
        constructor.setAccessible(true);
        return constructor.newInstance();
    }

    private static Object read(Object target, String name) throws Exception {
        Class<?> type = target instanceof Class ? (Class<?>) target : target.getClass();
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target instanceof Class ? null : target);
    }

    private static void write(Object target, String name, Object value) throws Exception {
        Class<?> type = target instanceof Class ? (Class<?>) target : target.getClass();
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target instanceof Class ? null : target, value);
    }

    private static void stopSchedulers(Object manager) throws Exception {
        for (Field field : manager.getClass().getDeclaredFields()) {
            if (ScheduledExecutorService.class.isAssignableFrom(field.getType())) {
                field.setAccessible(true);
                ((ScheduledExecutorService) field.get(manager)).shutdownNow();
            }
        }
    }

    /** An unconnected data peer. Its send manager's threads stop at once: it has no socket. */
    private static class FakePeer extends Peer {
        final String host;

        FakePeer(String host) {
            super(new PeerData(PeerAddress.fromString(host.contains(":") ? host : host + ":12392"), 0L, "order-test"), Peer.NETWORKDATA);
            this.host = host;
        }

        @Override
        public Handshake getHandshakeStatus() {
            return Handshake.COMPLETED;
        }

        @Override
        public String getPeersNodeId() {
            return "node-" + host;
        }

        @Override
        public InetSocketAddress getResolvedAddress() {
            return new InetSocketAddress(host, 12392);
        }
    }

    /** Records the hash of every chunk request queued, in queue order. Sends nothing. */
    private static class RecordingSendManager extends PeerSendManager {
        final List<String> hashes = new CopyOnWriteArrayList<>();
        final List<Integer> ids = new CopyOnWriteArrayList<>();
        final List<Message> searches = new CopyOnWriteArrayList<>();
        Consumer<String> whenQueued = hash58 -> { };
        boolean isFailing = false;

        RecordingSendManager(Peer peer) {
            super(peer, true);
        }

        @Override
        public void queueMessageWithPriority(int priority, Message message, String hash58) throws MessageException {
            hashes.add(hash58);
            ids.add(message.getId());
            if (isFailing) throw new MessageException("test");
            whenQueued.accept(hash58);
        }

        @Override
        public void queueMessageFactoryWithPriority(int priority, MessageFactory messageFactory, int estimatedSize, String hash58) throws MessageException {
            Message message = messageFactory.createMessage();
            assertEquals(MessageType.GET_ARBITRARY_DATA_FILE_LIST, message.getType());
            searches.add(message);
        }
    }
}
