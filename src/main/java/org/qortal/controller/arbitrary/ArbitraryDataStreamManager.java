package org.qortal.controller.arbitrary;

import org.apache.commons.io.FileUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.qortal.arbitrary.ArbitraryDataBuildQueueItem;
import org.qortal.arbitrary.ArbitraryDataFile;
import org.qortal.arbitrary.ArbitraryDataFile.ResourceIdType;
import org.qortal.arbitrary.ArbitraryDataReader;
import org.qortal.arbitrary.exception.MissingDataException;
import org.qortal.arbitrary.misc.Service;
import org.qortal.controller.arbitrary.ArbitraryDataStream.State;
import org.qortal.data.transaction.ArbitraryTransactionData;
import org.qortal.data.transaction.ArbitraryTransactionData.Compression;
import org.qortal.data.transaction.ArbitraryTransactionData.DataType;
import org.qortal.data.transaction.ArbitraryTransactionData.Method;
import org.qortal.repository.DataException;
import org.qortal.repository.Repository;
import org.qortal.repository.RepositoryManager;
import org.qortal.settings.Settings;
import org.qortal.transform.Transformer;
import org.qortal.utils.ArbitraryTransactionUtils;
import org.qortal.utils.Base58;
import org.qortal.utils.DaemonThreadFactory;
import org.qortal.utils.NTP;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Finds or starts the stream of a video or audio file that is played while it is still being downloaded.
 * No method of a stream that takes the stream's lock may be called with the manager's lock.
 */
public class ArbitraryDataStreamManager {

    private static final Logger LOGGER = LogManager.getLogger(ArbitraryDataStreamManager.class);

    private static final ArbitraryDataStreamManager INSTANCE = new ArbitraryDataStreamManager();

    private static final int MAX_STREAMS = 32;
    /** If there are too many, one that nobody asked for in this time makes room for a new one. */
    private static final long IDLE_TIME = 60 * 1000L;
    /** How often the database is asked for the latest version. */
    private static final long CHECK_INTERVAL = 10 * 1000L;
    private static final long EXPIRY = 10 * 60 * 1000L;
    /** The player of a video that nobody asked for in this time is probably closed. */
    private static final long LEFT_TIME = 15 * 1000L;
    /** What arrives is decoded, and searched for more often, until nobody has asked for it in this time. */
    private static final long OPEN_TIME = 60 * 1000L;
    /** So many requests keep a peer busy, but the next video that somebody opens doesn't wait for long. */
    private static final int MAX_REQUESTS_IF_LEFT = 4;
    /** All of those together, as far as each can have one. */
    private static final int MAX_REQUESTS_OF_ALL_LEFT = 8;
    /** Long enough that a player which asks again doesn't bring back what was deleted just now. */
    private static final long CANCELLED_EXPIRY = 30 * 1000L;

    /** By service, name and identifier. */
    private final Map<List<Object>, ArbitraryDataStream> streams = new HashMap<>();
    private int startedCount = 0;
    private boolean isStopping = false;

    private final StartedDownloads startedDownloads = new StartedDownloads();
    private ScheduledExecutorService scheduler = null;

    private ArbitraryDataStreamManager() {
    }

    public static ArbitraryDataStreamManager getInstance() {
        return INSTANCE;
    }

    /** Deletes what the last run left behind, if it didn't get to it. */
    public void start() {
        try {
            FileUtils.deleteDirectory(getStreamsPath().toFile());
        } catch (IOException e) {
            LOGGER.debug("Unable to delete old streams: {}", e.getMessage());
        }
        if (Settings.getInstance().isQdnStreamingEnabled()) {
            this.scheduler = Executors.newSingleThreadScheduledExecutor(new DaemonThreadFactory("QDN streams", Thread.NORM_PRIORITY));
            this.scheduler.scheduleWithFixedDelay(() -> runSafely(this::decodeArrived), 1, 1, TimeUnit.SECONDS);
            this.scheduler.scheduleWithFixedDelay(() -> runSafely(this::continueDownloads), 10, 10, TimeUnit.SECONDS);
        }
    }

    private static void runSafely(Runnable task) {
        try {
            task.run();
        } catch (Throwable e) {
            // The scheduler never runs it again after one that gets out
            LOGGER.error("Error in the streams of videos: {}", e.getMessage(), e);
        }
    }

    /** For the videos that are open now: see ArbitraryDataStream.decodeArrived. */
    void decodeArrived() {
        List<ArbitraryDataStream> open;
        long now = System.currentTimeMillis();
        synchronized (this) {
            open = this.streams.values().stream()
                    .filter(stream -> now - stream.getLastUsed() < OPEN_TIME)
                    .collect(Collectors.toList());
        }
        open.forEach(ArbitraryDataStream::decodeArrived);
    }

    /** See StartedDownloads. */
    void continueDownloads() {
        this.forgetOtherFiles();
        Long now = NTP.getTime();
        if (now != null) {
            this.startedDownloads.continueAll(now, signature58 -> {
                ArbitraryDataStream stream = this.find(signature58);
                return stream != null && System.currentTimeMillis() - stream.getLastUsed() < OPEN_TIME;
            }, this.isAnyAwaited());
        }
    }

    /** Those that turned out to be no video or audio, or never told, are fetched like any other file. */
    private void forgetOtherFiles() {
        List<String> others;
        synchronized (this) {
            others = this.streams.values().stream()
                    .filter(stream -> stream.getState() == State.ENDED && isOther(stream))
                    .map(ArbitraryDataStream::getSignature58)
                    .collect(Collectors.toList());
        }
        others.forEach(this.startedDownloads::remove);
    }

    private static boolean isOther(ArbitraryDataStream stream) {
        return isStreamedIfPlayed(stream.getTransactionData().getService()) && !stream.isMedia();
    }

    /** Ends all streams, so that no decoded data stays on the disk. */
    public void shutdown() {
        List<ArbitraryDataStream> all;
        synchronized (this) {
            this.isStopping = true;
            all = new ArrayList<>(this.streams.values());
            this.streams.clear();
        }
        if (this.scheduler != null) {
            this.scheduler.shutdownNow();
        }
        this.startedDownloads.clear();
        for (ArbitraryDataStream stream : all) {
            // Not ENDED: a build that is running would start again without the stream, and be cut off by the exit
            stream.end(State.CANCELLED);
        }
    }

    private static Path getStreamsPath() {
        // Next to the built resources, so that the build can rename the finished folder
        return Paths.get(Settings.getInstance().getTempDataPath(), "reader", "STREAM");
    }

    private static List<Object> createKey(Service service, String name, String identifier) {
        boolean isDefault = identifier == null || identifier.isEmpty() || identifier.equals("default");
        return Arrays.asList(service, name.toLowerCase(), isDefault ? null : identifier);
    }

    /**
     * @return null if there is no stream and none can be started: then the resource has to be built. The
     * stream may have ended (which means the same), or be cancelled (then the resource isn't available)
     */
    public ArbitraryDataStream getOrStart(Service service, String name, String identifier) throws DataException {
        return this.getOrStart(service, name, identifier, false);
    }

    /** @param isPlayer whether a player starts it: then a FILE is streamed too, if it is video or audio */
    public ArbitraryDataStream getOrStart(Service service, String name, String identifier, boolean isPlayer) throws DataException {
        boolean isStreamed = ArbitraryDataFileRequestThread.isFileOrderWanted(service)
                || (isStreamedIfPlayed(service) && (isPlayer || this.isStarted(service, name, identifier)));
        if (!Settings.getInstance().isQdnStreamingEnabled() || !isStreamed) {
            return null;
        }
        ArbitraryDataStream stream = this.getStream(service, name, identifier, true);
        Long now = NTP.getTime();
        if (stream != null && now != null) {
            stream.setLastWanted(now);
            if (stream.isActive()) {
                this.startedDownloads.add(stream.getTransactionData(), now);
                if (stream.getState() == State.CANCELLED) {
                    // In the meantime
                    this.startedDownloads.remove(stream.getSignature58());
                }
            }
        }
        return stream;
    }

    /** Whether resources of this service are streamed once a player asks for them. Most of them are no video or audio. */
    static boolean isStreamedIfPlayed(Service service) {
        return service == Service.FILE;
    }

    private boolean isStarted(Service service, String name, String identifier) {
        List<Object> key = createKey(service, name, identifier);
        return this.startedDownloads.containsAny(transactionData -> key.equals(
                createKey(transactionData.getService(), transactionData.getName(), transactionData.getIdentifier())));
    }

    /** Whether somebody plays it, or has started to. */
    boolean isPlayed(String signature58) {
        ArbitraryDataStream stream = this.find(signature58);
        return stream != null ? stream.isActive() : this.startedDownloads.contains(signature58);
    }

    /** Like getOrStart(), but doesn't start one. */
    public ArbitraryDataStream getRunning(Service service, String name, String identifier) throws DataException {
        return this.getStream(service, name, identifier, false);
    }

    private ArbitraryDataStream getStream(Service service, String name, String identifier, boolean mayStart) throws DataException {
        List<Object> key = createKey(service, name, identifier);
        ArbitraryDataStream stream;
        synchronized (this) {
            stream = this.streams.get(key);
        }
        if (stream == null && !mayStart) {
            return null;
        }
        ArbitraryDataReader reader = new ArbitraryDataReader(name, ResourceIdType.NAME, service, identifier);
        // Looked at before the built file, which is there when the build has finished
        boolean isBuilt = stream != null && stream.isMoved() && !reader.isLoading() && !reader.isBuilding();
        if (reader.isCachedDataAvailable() || (isBuilt && !mayStart)) {
            return null;
        }
        long now = System.currentTimeMillis();
        if (stream != null && !isBuilt && now - stream.getLastChecked() < CHECK_INTERVAL) {
            return stream;
        }

        ArbitraryTransactionData transactionData = getLatestTransaction(service, name, identifier);
        if (transactionData == null) {
            return null;
        }
        if (!ArbitraryDataStorageManager.getInstance().canStoreData(transactionData)) {
            if (stream != null) {
                stream.end(State.CANCELLED);
            }
            return stream;
        }
        if (stream != null) {
            if (!isBuilt && stream.getSignature58().equals(Base58.encode(transactionData.getSignature()))) {
                stream.setLastChecked(now);
                return stream;
            }
            // There is a new version, or the built file was deleted
            stream.end(State.ENDED);
        }
        if (!mayStart) {
            return null;
        }
        ArbitraryDataBuildQueueItem queueItem = new ArbitraryDataBuildQueueItem(name, ResourceIdType.NAME, service, identifier);
        if (!isStreamable(transactionData) || ArbitraryDataBuildManager.getInstance().isInFailedBuildsList(queueItem)) {
            return null;
        }
        return this.startStream(key, stream, transactionData, reader, now);
    }

    private static ArbitraryTransactionData getLatestTransaction(Service service, String name, String identifier) throws DataException {
        // As in ArbitraryDataBuilder
        try (final Repository repository = RepositoryManager.getRepository()) {
            byte[] latestSignature = repository.getArbitraryRepository().getLatestSignature(service, name, identifier);
            return latestSignature != null ? repository.getArbitraryRepository().getSingleTransactionBySignature(latestSignature) : null;
        }
    }

    /** Whether it may still be stored, and is the latest version. */
    static boolean isWanted(ArbitraryTransactionData transactionData) throws DataException {
        if (!ArbitraryDataStorageManager.getInstance().canStoreData(transactionData)) {
            return false;
        }
        ArbitraryTransactionData latest = getLatestTransaction(transactionData.getService(), transactionData.getName(), transactionData.getIdentifier());
        return latest != null && Arrays.equals(latest.getSignature(), transactionData.getSignature());
    }

    private static boolean isStreamable(ArbitraryTransactionData transactionData) throws DataException {
        byte[] secret = transactionData.getSecret();
        return Settings.getInstance().isQdnEnabled()
                && NTP.getTime() != null
                && transactionData.getMethod() == Method.PUT
                && transactionData.getDataType() == DataType.DATA_HASH
                && transactionData.getCompression() == Compression.ZIP
                && secret != null && secret.length == Transformer.AES256_LENGTH
                && transactionData.getMetadataHash() != null
                && transactionData.getSize() > ArbitraryDataFile.CHUNK_SIZE
                && transactionData.getSize() % 16 == 0
                // With the complete file the build is quick
                && !ArbitraryTransactionUtils.completeFileExists(transactionData);
    }

    /** @param old what was there when the caller looked: the stream of an old version, or null */
    private ArbitraryDataStream startStream(List<Object> key, ArbitraryDataStream old, ArbitraryTransactionData transactionData,
                                            ArbitraryDataReader reader, long now) {
        ArbitraryDataStream stream;
        ArbitraryDataStream idle = null;
        synchronized (this) {
            if (this.isStopping) {
                return null;
            }
            if (this.streams.get(key) != old) {
                // Another request was faster
                return this.streams.get(key);
            }
            List<ArbitraryDataStream> active = this.streams.values().stream()
                    .filter(ArbitraryDataStream::isActive).collect(Collectors.toList());
            if (active.size() >= MAX_STREAMS) {
                idle = Collections.min(active, Comparator.comparingLong(ArbitraryDataStream::getLastUsed));
                if (now - idle.getLastUsed() < IDLE_TIME) {
                    return null;
                }
                this.streams.values().remove(idle);
            }

            // Each has its own folder, so that an ended stream never deletes the file of another one
            String folder = Base58.encode(transactionData.getSignature()) + "-" + ++this.startedCount;
            stream = new ArbitraryDataStream(transactionData, reader, getStreamsPath().resolve(folder));
            this.streams.put(key, stream);
        }
        if (idle != null) {
            idle.end(State.ENDED);
            this.forgetIfOther(idle);
        }
        return stream;
    }

    /** Before its stream is gone, which knows that. */
    private void forgetIfOther(ArbitraryDataStream stream) {
        if (isOther(stream)) {
            this.startedDownloads.remove(stream.getSignature58());
        }
    }

    /** The data isn't wanted any more. */
    public void cancel(String signature58) {
        ArbitraryDataStream stream = this.find(signature58);
        if (stream != null) {
            stream.end(State.CANCELLED);
        }
        // Not before the stream has ended: a request may add it as long as that runs
        this.startedDownloads.remove(signature58);
    }

    /** See ArbitraryDataStream.takeOutput. */
    public Path takeOutput(byte[] signature) throws MissingDataException {
        ArbitraryDataStream stream = this.find(Base58.encode(signature));
        return stream != null ? stream.takeOutput() : null;
    }

    /** See ArbitraryDataStream.getWantedEndChunkCount. 0 also if nobody plays it. */
    int getWantedEndChunkCount(String signature58) {
        ArbitraryDataStream stream = this.find(signature58);
        return stream != null ? stream.getWantedEndChunkCount() : 0;
    }

    /** See ArbitraryDataStream.getReadChunks. */
    public List<Integer> getReadChunks(String signature58) {
        ArbitraryDataStream stream = this.find(signature58);
        return stream != null ? stream.getReadChunks() : Collections.emptyList();
    }

    /**
     * How many chunks of this video or audio file a peer may be asked for at a time, if its window is larger.
     * <p>
     * All resources share a peer's queue, and what we asked for can't be called back. So as long as a player waits
     * for a video, the others go on slowly, most often the one that was opened before. That one mustn't fill the
     * queues either once its player is gone: the next one would wait for all of that.
     */
    public int getMaxRequestsPerPeer(String signature58) {
        if (this.isAwaited(signature58)) {
            return Integer.MAX_VALUE;
        }
        if (this.isAnyAwaited()) {
            return 1;
        }
        ArbitraryDataStream stream = this.find(signature58);
        // Its download may take longer than the stream is kept
        boolean isLeft = stream != null ? System.currentTimeMillis() - stream.getLastUsed() > LEFT_TIME
                : this.startedDownloads.contains(signature58);
        int share = MAX_REQUESTS_OF_ALL_LEFT / Math.max(this.startedDownloads.getLeftCount(), 1);
        return isLeft ? Math.max(Math.min(share, MAX_REQUESTS_IF_LEFT), 1) : Integer.MAX_VALUE;
    }

    /** Whether a player waits for this video or audio file right now. */
    public synchronized boolean isAwaited(String signature58) {
        return this.streams.values().stream()
                .anyMatch(stream -> stream.getSignature58().equals(signature58) && stream.isAwaited());
    }

    private synchronized boolean isAnyAwaited() {
        return this.streams.values().stream().anyMatch(ArbitraryDataStream::isAwaited);
    }

    private synchronized ArbitraryDataStream find(String signature58) {
        return this.streams.values().stream()
                .filter(stream -> stream.getSignature58().equals(signature58))
                .findAny().orElse(null);
    }

    /** Forgets the streams that nobody asked for in a long time, and their files. Has the complete ones built. */
    public void cleanup(long now) {
        List<ArbitraryDataStream> all;
        synchronized (this) {
            all = new ArrayList<>(this.streams.values());
        }
        for (ArbitraryDataStream stream : all) {
            stream.buildIfComplete();
            if (stream.expire(now - (stream.getState() == State.CANCELLED ? CANCELLED_EXPIRY : EXPIRY))) {
                this.forgetIfOther(stream);
                synchronized (this) {
                    this.streams.values().remove(stream);
                }
            }
        }
    }

}
