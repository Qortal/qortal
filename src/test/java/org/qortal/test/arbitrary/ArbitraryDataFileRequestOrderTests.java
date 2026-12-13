package org.qortal.test.arbitrary;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.qortal.arbitrary.ArbitraryDataFile;
import org.qortal.arbitrary.misc.Service;
import org.qortal.controller.arbitrary.ArbitraryDataFileManager;
import org.qortal.controller.arbitrary.ArbitraryDataFileRequestThread;
import org.qortal.crypto.Crypto;
import org.qortal.data.arbitrary.ArbitraryFileListResponseInfo;
import org.qortal.data.network.PeerData;
import org.qortal.data.transaction.ArbitraryTransactionData;
import org.qortal.data.transaction.BaseTransactionData;
import org.qortal.network.Peer;
import org.qortal.network.PeerAddress;
import org.qortal.network.PeerList;
import org.qortal.network.PeerSendManagement;
import org.qortal.network.PeerSendManager;
import org.qortal.network.message.Message;
import org.qortal.settings.Settings;
import org.qortal.utils.Base58;
import org.qortal.utils.NTP;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Which chunk requests ArbitraryDataFileRequestThread.sendBatchForSignature sends in one tick, and in
 * what order: nothing but the metadata until the metadata file is on disk, then the last chunk, then
 * the others in file order.
 *
 * No Core, no DB, no network: the request thread and the file manager are fresh instances with their
 * schedulers stopped, the batch holds the transaction data, and each fake peer has a recording
 * PeerSendManager in PeerSendManagement's map.
 */
public class ArbitraryDataFileRequestOrderTests {

    private static final int CHUNK_COUNT = 40;
    private static final int LIMIT = 10;

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private Object oldSettings;
    private Object oldFileManager;
    private Object oldOffset;
    private Object oldOffsetSet;

    private ArbitraryDataFileRequestThread requests;
    private ArbitraryDataFileManager files;
    private final List<FakePeer> peers = new ArrayList<>();
    private final List<RecordingSendManager> sendManagers = new ArrayList<>();

    private final byte[] signature = new byte[64];
    private String signature58;
    private final List<String> chunks58 = new ArrayList<>();  // file order
    private byte[] metadataBytes;
    private String metadata58;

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
        for (int i = 0; i < CHUNK_COUNT; i++) {
            chunks58.add(Base58.encode(Crypto.digest(("chunk " + i).getBytes(StandardCharsets.UTF_8))));
        }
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
    public void firstRequestsAreLastChunkThenFileOrder() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addChunks(batch, peer);

        send(batch, peer);

        List<String> expected = new ArrayList<>();
        expected.add(chunks58.get(CHUNK_COUNT - 1));
        expected.addAll(chunks58.subList(0, LIMIT - 1));
        assertEquals(expected, sendManager(peer).hashes);
    }

    @Test
    public void twoPeersShareTheFrontOfTheFile() throws Exception {
        FakePeer first = addPeer("127.0.0.1");
        FakePeer second = addPeer("127.0.0.2");
        saveMetadata(metadataBytes);
        Object batch = batch(transaction(true));
        addChunks(batch, first, second);

        send(batch, first, second);

        List<String> fromFirst = sendManager(first).hashes;
        List<String> fromSecond = sendManager(second).hashes;
        assertEquals(LIMIT, fromFirst.size());
        assertEquals(LIMIT, fromSecond.size());

        Set<String> sent = new HashSet<>(fromFirst);
        sent.addAll(fromSecond);
        Set<String> expected = new HashSet<>(chunks58.subList(0, 2 * LIMIT - 1));
        expected.add(chunks58.get(CHUNK_COUNT - 1));
        assertEquals(expected, sent);

        assertInRequestOrder(fromFirst);
        assertInRequestOrder(fromSecond);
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
    public void unreadableMetadataFallsBackToUnorderedRequests() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        // Bytes that are not JSON under the metadata's name, as a half-written file would be
        saveMetadata("{\"chunks\":[".getBytes(StandardCharsets.UTF_8));
        Object batch = batch(transaction(true));
        addChunks(batch, peer);

        send(batch, peer);

        assertEquals(LIMIT, sendManager(peer).hashes.size());
    }

    @Test
    public void resourceWithoutMetadataIsUnchanged() throws Exception {
        FakePeer peer = addPeer("127.0.0.1");
        Object batch = batch(transaction(false));
        addChunks(batch, peer);

        send(batch, peer);

        assertEquals(LIMIT, sendManager(peer).hashes.size());
    }

    // Helpers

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
        BaseTransactionData base = new BaseTransactionData(NTP.getTime(), 0, new byte[64], new byte[32], 0L, signature);
        return new ArbitraryTransactionData(base, 5, Service.VIDEO.value, 0, CHUNK_COUNT * 512 * 1024,
                "order-test", "order-test", ArbitraryTransactionData.Method.PUT, new byte[32],
                ArbitraryTransactionData.Compression.ZIP, Crypto.digest(new byte[] {1}),
                ArbitraryTransactionData.DataType.DATA_HASH,
                withMetadata ? Base58.decode(metadata58) : null, Collections.emptyList());
    }

    private void saveMetadata(byte[] bytes) throws Exception {
        Path path = ArbitraryDataFile.getOutputFilePath(metadata58, signature, true);
        Files.write(path, bytes);
    }

    private FakePeer addPeer(String host) throws Exception {
        FakePeer peer = new FakePeer(host);
        RecordingSendManager manager = new RecordingSendManager(peer);
        @SuppressWarnings("unchecked")
        Map<String, PeerSendManager> managers = (Map<String, PeerSendManager>) read(PeerSendManagement.getInstance(), "peerSendManagers");
        managers.put(peer.toString(), manager);
        peers.add(peer);
        sendManagers.add(manager);
        return peer;
    }

    private RecordingSendManager sendManager(FakePeer peer) {
        return sendManagers.get(peers.indexOf(peer));
    }

    private Object batch(ArbitraryTransactionData transactionData) throws Exception {
        Class<?> type = Class.forName(ArbitraryDataFileRequestThread.class.getName() + "$SignatureBatch");
        Constructor<?> constructor = type.getDeclaredConstructor(String.class, long.class);
        constructor.setAccessible(true);
        Object batch = constructor.newInstance(signature58, NTP.getTime());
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
        Method addPeer = type.getDeclaredMethod("addPeer", Peer.class);
        addPeer.setAccessible(true);
        for (FakePeer peer : offeredBy) {
            addPeer.invoke(chunk, peer);
        }
        pending(batch).put(hash58, chunk);
    }

    private void send(Object batch, FakePeer... connected) throws Exception {
        Method method = ArbitraryDataFileRequestThread.class.getDeclaredMethod("sendBatchForSignature",
                batch.getClass(), int.class, ArbitraryDataFileManager.class, boolean.class, PeerList.class);
        method.setAccessible(true);
        method.invoke(requests, batch, LIMIT, files, false, new PeerList(new ArrayList<Peer>(Arrays.asList(connected))));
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
            super(new PeerData(PeerAddress.fromString(host + ":12392"), 0L, "order-test"), Peer.NETWORKDATA);
            this.host = host;
        }

        @Override
        public InetSocketAddress getResolvedAddress() {
            return new InetSocketAddress(host, 12392);
        }
    }

    /** Records the hash of every message queued, in queue order, and sends nothing. */
    private static class RecordingSendManager extends PeerSendManager {
        final List<String> hashes = new CopyOnWriteArrayList<>();

        RecordingSendManager(Peer peer) {
            super(peer, true);
        }

        @Override
        public void queueMessageWithPriority(int priority, Message message, String hash58) {
            hashes.add(hash58);
        }
    }
}
