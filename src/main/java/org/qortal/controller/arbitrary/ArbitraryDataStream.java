package org.qortal.controller.arbitrary;

import org.apache.commons.io.FileUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.qortal.arbitrary.ArbitraryDataFile;
import org.qortal.arbitrary.ArbitraryDataReader;
import org.qortal.arbitrary.exception.MissingDataException;
import org.qortal.arbitrary.metadata.ArbitraryDataTransactionMetadata;
import org.qortal.arbitrary.stream.ChunkFiles;
import org.qortal.arbitrary.stream.MediaFormat;
import org.qortal.arbitrary.stream.NotStreamableException;
import org.qortal.arbitrary.stream.ZipChunkDecoder;
import org.qortal.arbitrary.stream.ZipDirectory;
import org.qortal.arbitrary.stream.ZipEndDecoder;
import org.qortal.arbitrary.stream.ZipMediaDecoder;
import org.qortal.data.arbitrary.ArbitraryResourceStatus.LoadedPart;
import org.qortal.data.transaction.ArbitraryTransactionData;
import org.qortal.repository.DataException;
import org.qortal.utils.Base58;
import org.qortal.utils.NTP;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

/**
 * A video or audio file that can be played while its chunks are still being downloaded. It has no thread of
 * its own: a request that needs more bytes decodes the next chunk if it is there, and otherwise waits for it.
 * The bytes go into one growing file that all requests read, and that the build takes in the end.
 * <p>
 * If the file is in the zip as it is, a request for a later part only needs the chunks that have it. They are decoded
 * out of their turn, and once more in their turn, as only that checks the complete file.
 */
public class ArbitraryDataStream {

    public enum State {
        /** Size, name and first bytes aren't known yet. */
        OPENING,
        RUNNING,
        /** The build has the file now. */
        TAKEN,
        /** Refused, failed or not used any more: the normal build takes care of it. */
        ENDED,
        /** The data isn't wanted any more: it was deleted, its name is blocked, or Core is stopping. */
        CANCELLED
    }

    private static final Logger LOGGER = LogManager.getLogger(ArbitraryDataStream.class);

    private static final long POLL_INTERVAL_MS = 100L;
    /** A damaged chunk is deleted after 5 seconds. The build would delete all chunks for it. */
    private static final int MAX_BUILD_POLLS = 70;
    private static final long DOWNLOAD_CHECK_INTERVAL_NS = TimeUnit.SECONDS.toNanos(1);
    private static final long DIRECT_REQUEST_INTERVAL_NS = TimeUnit.SECONDS.toNanos(15);
    /** A request for the status doesn't decode longer than this. The next one goes on. */
    private static final long MAX_STATUS_TIME_NS = TimeUnit.SECONDS.toNanos(1);
    /** Requests for the status repeat an unanswered search this often, for this long after the reader's last one. */
    private static final long REPEAT_INTERVAL_MS = 15 * 1000L;
    private static final long MAX_REPEAT_TIME_MS = 4 * 60 * 1000L;
    /** A page that waits asks for the status every second or two, if the node isn't busy. */
    private static final long AWAITED_TIME_MS = 5 * 1000L;
    /** A player asks for the next part of the file sooner than this, unless it has enough for a while, or is gone. */
    private static final long READING_TIME_NS = TimeUnit.SECONDS.toNanos(2);
    private static final long MIN_FREE_SPACE = 1024 * 1024 * 1024L;

    private final ArbitraryTransactionData transactionData;
    private final String signature58;
    private final ArbitraryDataReader reader;
    private final Path folder;

    private volatile State state = State.OPENING;
    /** See isMedia(). */
    private volatile boolean isMedia = false;
    private volatile long lastUsed = System.currentTimeMillis();
    private volatile long lastChecked = System.currentTimeMillis();
    /** Network time when somebody last asked for the data, not only for the status. */
    private volatile long lastWanted = 0;
    /** When a player last had to wait, to start or to go on. */
    private volatile long lastAwaited = 0;

    // Set once, before the first bytes are available
    private ZipDirectory directory;
    private Path file;
    private volatile long available = 0;
    /** What a player needs to start, as far as the available bytes tell. */
    private volatile MediaFormat.Needed needed;
    /** From here on everything is available too: players look for an index at the end before they start. */
    private volatile long availableEnd = Long.MAX_VALUE;
    /** How many of the last chunks that takes, 0 if it doesn't work, -1 if it wasn't tried yet. */
    private volatile int endChunkCount = -1;
    /** Where the requests read. Each has a thread of its own as long as it lasts. */
    private final Map<Thread, Reader> readers = new ConcurrentHashMap<>();

    /** For everything below, and to change the state. Fair, or requests would wait until the build has decoded all the rest. */
    private final ReentrantLock lock = new ReentrantLock(true);
    private volatile ChunkFiles chunks;
    private ZipMediaDecoder decoder;
    private ZipEndDecoder endDecoder;
    /** Only if the file is in the zip as it is, and once the first chunk is decoded. */
    private volatile ZipChunkDecoder chunkDecoder;
    private MessageDigest completeHash;
    private OutputStream output;
    /** Those before it are decoded. */
    private volatile int nextChunk = 0;
    /** How many chunks there are per byte of the file, going by those that are decoded. */
    private volatile double chunksPerByte = 0;
    private boolean isComplete = false;
    private long nextDownloadCheck = System.nanoTime();
    private long nextDirectRequest = System.nanoTime();

    private static class Reader {
        final long position;
        final long asked;
        final long lastUsed = System.nanoTime();

        Reader(long position, long asked) {
            this.position = position;
            this.asked = asked;
        }
    }

    /** @param folder only for this stream */
    ArbitraryDataStream(ArbitraryTransactionData transactionData, ArbitraryDataReader reader, Path folder) {
        this.transactionData = transactionData;
        this.signature58 = Base58.encode(transactionData.getSignature());
        this.reader = reader;
        this.folder = folder;
    }

    /**
     * Waits until size, name and the first bytes are known.
     *
     * @param searchTimeoutMillis how long to wait for the metadata: without it, probably nobody has the data
     * @return false if they didn't come in time, or the stream has ended
     */
    public boolean awaitOpen(long searchTimeoutMillis, long timeoutMillis, WaitingRequests waitingRequests) throws InterruptedException {
        this.keepDownloading(false);
        return this.awaitBytes(0, searchTimeoutMillis, timeoutMillis, waitingRequests) > 0;
    }

    /** @return how many bytes can be read from this position on, 0 if none came in time, -1 if the stream has ended */
    public long awaitBytes(long position, long timeoutMillis, WaitingRequests waitingRequests) throws InterruptedException {
        return this.awaitBytes(position, timeoutMillis, timeoutMillis, waitingRequests);
    }

    private long awaitBytes(long position, long searchTimeoutMillis, long timeoutMillis, WaitingRequests waitingRequests)
            throws InterruptedException {
        long started = System.nanoTime();
        Object place = null;
        try {
            while (true) {
                this.noteUse();
                if (this.hasEnded()) {
                    return -1;
                }
                long available = this.available;
                if (available > position) {
                    return available - position;
                }
                if (position >= this.availableEnd) {
                    return this.getSize() - position;
                }
                ZipChunkDecoder chunkDecoder = this.chunkDecoder;
                if (chunkDecoder != null) {
                    this.readers.put(Thread.currentThread(), new Reader(position, started));
                    long availableAhead = chunkDecoder.getAvailable(position);
                    if (availableAhead > 0) {
                        return availableAhead;
                    }
                }
                boolean isFound = this.state != State.OPENING || this.chunks != null;
                if (System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(isFound ? timeoutMillis : searchTimeoutMillis)
                        || (place != null && !waitingRequests.mayStay(place))) {
                    return 0;
                }
                MediaFormat.Needed needed = this.needed;
                boolean isAtEnd = needed != null && position >= needed.end;
                // After a jump, the next chunk of the front doesn't help, and there may be many to decode before we would wait
                boolean isNextWanted = chunkDecoder == null || !chunkDecoder.isInLaterChunk(position, available);
                if (!this.decodeAhead(position) && !(isAtEnd && this.decodeEnd(needed.end))
                        && !(isNextWanted && this.decodeNextChunk(available))) {
                    this.lastAwaited = System.currentTimeMillis();
                    this.keepDownloading(true);
                    if (place == null) {
                        place = waitingRequests.enter();
                    }
                    Thread.sleep(POLL_INTERVAL_MS);
                }
            }
        } finally {
            waitingRequests.leave(place);
        }
    }

    /** Whether a player has what it needs to start. Decodes that much if it is there, and searches if nothing is. */
    public boolean canStart() {
        long started = System.nanoTime();
        long available;
        do {
            this.noteUse();
            if (this.hasEnded()) {
                return false;
            }
            available = this.available;
            if (available > 0) {
                long size = this.getSize();
                long availableEnd = Math.min(this.availableEnd, size);
                MediaFormat.Needed needed;
                try {
                    needed = this.getNeeded(available, availableEnd);
                } catch (IOException e) {
                    return this.state == State.TAKEN;
                }
                this.needed = needed;
                if (available == size || (available >= needed.start && availableEnd <= needed.end)) {
                    return true;
                }
            }
        } while (System.nanoTime() - started < MAX_STATUS_TIME_NS && this.decodeForStart(available));
        this.lastAwaited = System.currentTimeMillis();
        this.repeatSearch();
        return false;
    }

    private MediaFormat.Needed getNeeded(long available, long availableEnd) throws IOException {
        long size = this.getSize();
        MediaFormat.Needed needed;
        try (SeekableByteChannel channel = this.open()) {
            needed = MediaFormat.neededToStart(channel, available, availableEnd, size);
        }
        // An end that can't be unpacked alone, or that we have come to already, is decoded in its turn
        boolean isEndMissing = needed.end < availableEnd;
        return isEndMissing && (this.endChunkCount == 0 || available > needed.end) ? MediaFormat.Needed.all(size) : needed;
    }

    private boolean decodeForStart(long available) {
        MediaFormat.Needed needed = this.needed;
        return (needed == null || available < needed.start) && this.decodeNextChunk(available)
                || needed != null && needed.end < this.getSize() && this.decodeEnd(needed.end);
    }

    /**
     * How many of the last chunks should be requested before the others, for an index at the end.
     *
     * @return -1 if that isn't known yet
     */
    public int getWantedEndChunkCount() {
        // Not later, when somebody asks for more: until then, many others would be requested
        if (this.state == State.OPENING && this.lock.tryLock()) {
            try {
                this.decodeNextChunk(0);
            } finally {
                this.lock.unlock();
            }
        }
        if (this.state == State.OPENING) {
            return -1;
        }
        MediaFormat.Needed needed = this.needed;
        if (this.state != State.RUNNING || needed == null || needed.end == this.getSize() || this.availableEnd <= needed.end) {
            return 0;
        }
        return this.getEndChunkCount(needed);
    }

    private int getEndChunkCount(MediaFormat.Needed needed) {
        if (needed.end == this.getSize()) {
            return 0;
        }
        ZipChunkDecoder chunkDecoder = this.chunkDecoder;
        if (chunkDecoder != null) {
            return chunkDecoder.getEndChunkCount(needed.end);
        }
        return this.endChunkCount >= 0 ? this.endChunkCount : ZipEndDecoder.getUsualChunkCount(this.getSize() - needed.end);
    }

    /**
     * Where players read, if one of them has jumped ahead of the download and can go on there.
     *
     * @return the chunk that each of them needs next, that of the latest request first. None if nobody has jumped: then
     * the chunks are needed in file order
     */
    public List<Integer> getReadChunks() {
        ZipChunkDecoder chunkDecoder = this.chunkDecoder;
        MediaFormat.Needed needed = this.needed;
        if (chunkDecoder == null || needed == null) {
            return Collections.emptyList();
        }
        long now = System.nanoTime();
        this.readers.values().removeIf(reader -> now - reader.lastUsed > READING_TIME_NS);
        List<Integer> readChunks = this.readers.values().stream()
                // An index at the end has its own place in the order
                .filter(reader -> reader.position < needed.end)
                .sorted(Comparator.comparingLong((Reader reader) -> reader.asked - now).reversed())
                .map(reader -> chunkDecoder.getNeededChunk(reader.position))
                .distinct()
                .collect(Collectors.toList());
        int nextChunk = chunkDecoder.getNeededChunk(this.available);
        return readChunks.stream().anyMatch(chunk -> chunk > nextChunk) ? readChunks : Collections.emptyList();
    }

    /**
     * How far the download is for a player that waits until it can start.
     *
     * @return how many of the chunks that it needs are there, and about how many it needs; null if that isn't known yet
     */
    public int[] getStartChunkCounts() {
        ChunkFiles chunks = this.chunks;
        MediaFormat.Needed needed = this.needed;
        if (chunks == null || needed == null || this.available == 0) {
            return null;
        }
        // As much smaller in the zip as what we have
        int first = (int) Math.min(Math.ceil(needed.start * this.chunksPerByte), chunks.getCount());
        int last = Math.min(this.getEndChunkCount(needed), chunks.getCount() - first);
        int local = 0;
        for (int i = 0; i < first + last; i++) {
            if (chunks.isThere(i < first ? i : chunks.getCount() - 1 - (i - first))) {
                local++;
            }
        }
        // It isn't enough yet, or nobody would ask
        return new int[] {local, Math.max(first + last, local + 1)};
    }

    /**
     * Where a player can go without waiting for the download, in file order. A deflated file can only be read as far as
     * nothing is missing before it: see decodeArrived().
     *
     * @return null if that isn't known yet, or the stream has ended
     */
    public List<LoadedPart> getLoadedParts() {
        if (this.state == State.TAKEN) {
            return Collections.singletonList(new LoadedPart(0, 100));
        }
        ChunkFiles chunks = this.chunks;
        if (chunks == null || this.hasEnded()) {
            return null;
        }
        if (this.chunkDecoder == null) {
            long available = this.available;
            return available > 0 ? Collections.singletonList(new LoadedPart(0, 100f * available / this.getSize())) : Collections.emptyList();
        }

        List<LoadedPart> parts = new ArrayList<>();
        int count = chunks.getCount();
        for (int first = 0, next; first < count; first = next + 1) {
            next = first;
            while (next < count && (next < this.nextChunk || chunks.isThere(next))) {
                next++;
            }
            if (next > first) {
                float percentPerChunk = 100f * ArbitraryDataFile.CHUNK_SIZE / chunks.getSize();
                parts.add(new LoadedPart(first * percentPerChunk, Math.min(next * percentPerChunk, 100)));
            }
        }
        return parts;
    }

    /**
     * Decodes what has arrived, while a player or page is open: somebody may go there any moment, and in a deflated file
     * that takes all that is before it. The build needs it as well.
     */
    void decodeArrived() {
        long started = System.nanoTime();
        // Leaves room for the missing chunks, as a stream ends when there is too little
        long neededSpace = MIN_FREE_SPACE + this.transactionData.getSize();
        while (this.state == State.RUNNING && System.nanoTime() - started < MAX_STATUS_TIME_NS
                && this.folder.toFile().getUsableSpace() > neededSpace && this.decodeNextChunk(this.available)) {
            // Requests get their turn after each chunk
        }
    }

    /**
     * Searches again if nobody has answered yet: Q-Tube only asks for the download again when something has arrived.
     * Once somebody has, the download itself searches when it gets stuck.
     * But a page may go on asking for the status for hours. So only for some minutes after the reader's last search,
     * and not counted as one of these, which are limited.
     */
    private void repeatSearch() {
        // With the lock, as in keepDownloading()
        this.lock.lock();
        try {
            Long now = NTP.getTime();
            if (!this.isActive() || now == null || ArbitraryDataFileRequestThread.getInstance().isDownloading(this.signature58)
                    || (this.chunks != null && this.chunks.areThereFrom(0))) {
                return;
            }
            ArbitraryDataFileListManager fileListManager = ArbitraryDataFileListManager.getInstance();
            long lastSearch = fileListManager.lastRequestForSignature(this.transactionData.getSignature());
            if (now - lastSearch < MAX_REPEAT_TIME_MS) {
                fileListManager.searchEarly(this.transactionData, REPEAT_INTERVAL_MS);
            } else if (lastSearch < this.lastWanted && now - this.lastWanted > REPEAT_INTERVAL_MS) {
                // The build, whose reader searches first, still waits in the queue, or was dropped there
                fileListManager.broadcastFileListRequest(this.transactionData);
            }
        } finally {
            this.lock.unlock();
        }
    }

    /**
     * Opens the file, which stays readable when the build moves it. Like size and name only after awaitOpen().
     *
     * @throws java.nio.file.NoSuchFileException if the build has moved it already, or the stream has ended
     */
    public SeekableByteChannel open() throws IOException {
        return Files.newByteChannel(this.file);
    }

    public long getSize() {
        return this.directory.getSize();
    }

    public String getFilename() {
        return this.file.getFileName().toString();
    }

    public State getState() {
        return this.state;
    }

    /** Whether there may be more to decode, or to give to the build. */
    boolean isActive() {
        return this.state == State.OPENING || this.state == State.RUNNING;
    }

    /** Whether a player waits for it right now. Not a page that is left open for hours, and only asks for the status. */
    public boolean isAwaited() {
        Long now = NTP.getTime();
        return this.isActive() && System.currentTimeMillis() - this.lastAwaited < AWAITED_TIME_MS
                && now != null && now - this.lastWanted < MAX_REPEAT_TIME_MS;
    }

    /** Whether the build has moved the file away. */
    boolean isMoved() {
        return this.state == State.TAKEN && !Files.exists(this.file);
    }

    /** If it has ended, whoever asks waits for the complete file. */
    private void noteUse() {
        if (this.state != State.CANCELLED) {
            this.lastUsed = System.currentTimeMillis();
        }
    }

    private boolean hasEnded() {
        return this.state == State.ENDED || this.state == State.CANCELLED;
    }

    ArbitraryTransactionData getTransactionData() {
        return this.transactionData;
    }

    String getSignature58() {
        return this.signature58;
    }

    /** When it was last asked for something, was taken or has ended. */
    long getLastUsed() {
        return this.lastUsed;
    }

    /** When it was last checked that this is the latest version and may be stored. */
    long getLastChecked() {
        return this.lastChecked;
    }

    void setLastChecked(long lastChecked) {
        this.lastChecked = lastChecked;
    }

    void setLastWanted(long lastWanted) {
        this.lastWanted = lastWanted;
    }

    /**
     * For the build: decodes the rest if all chunks are there.
     *
     * @return the "data" folder, which belongs to the caller then, or null if the build has to do it all
     * @throws MissingDataException if the data was deleted meanwhile (the build would download it again), or Core is stopping
     */
    Path takeOutput() throws MissingDataException {
        if (!this.isActive()) {
            return null;
        }
        try {
            for (int i = 0; i < MAX_BUILD_POLLS && this.areChunksThere(); i++) {
                while (this.decodeNextChunk(this.available)) {
                    // Requests get their turn after each chunk
                }
                if (this.take()) {
                    return this.file.getParent();
                }
                Thread.sleep(POLL_INTERVAL_MS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (this.state == State.CANCELLED) {
            throw new MissingDataException("Deleted or stopped while it was built");
        }
        return null;
    }

    private boolean take() {
        this.lock.lock();
        try {
            if (!this.isActive() || !this.isComplete) {
                return false;
            }
            this.state = State.TAKEN;
            this.lastUsed = System.currentTimeMillis();
            this.release();
            return true;
        } finally {
            this.lock.unlock();
        }
    }

    /** Whether its start has arrived, and is that of a video or audio file. */
    boolean isMedia() {
        return this.isMedia;
    }

    /** Ends it for all requests, unless it has ended already. */
    void end(State state) {
        this.lock.lock();
        try {
            if (this.hasEnded()) {
                return;
            }
            boolean isFolderTaken = this.state == State.TAKEN;
            this.state = state;
            this.lastUsed = System.currentTimeMillis();
            this.release();
            if (!isFolderTaken) {
                this.deleteFolder();
            }
        } finally {
            this.lock.unlock();
        }
    }

    /**
     * Ends it and deletes its files, also what a failed build left behind.
     *
     * @return false if it was used after this time, or is in use right now
     */
    boolean expire(long time) {
        if (!this.lock.tryLock()) {
            return false;
        }
        try {
            if (this.lastUsed > time) {
                return false;
            }
            this.end(State.ENDED);
            this.deleteFolder();
            return true;
        } finally {
            this.lock.unlock();
        }
    }

    private void deleteFolder() {
        try {
            FileUtils.deleteDirectory(this.folder.toFile());
        } catch (IOException e) {
            // It is deleted at the next start
            LOGGER.debug("Unable to delete {}: {}", this.folder, e.getMessage());
        }
    }

    private void release() {
        try {
            if (this.output != null) {
                this.output.close();
            }
        } catch (IOException e) {
            LOGGER.debug("Unable to close {}: {}", this.file, e.getMessage());
        }
        if (this.decoder != null) {
            this.decoder.close();
        }
        this.output = null;
        this.decoder = null;
        this.endDecoder = null;
        this.chunkDecoder = null;
        this.readers.clear();
        this.completeHash = null;
        this.chunks = null;
    }

    private void fail(Exception e) {
        // Not at a higher level, so that the log doesn't tell what was played
        LOGGER.debug("Not streaming {} {} {}: {}", this.transactionData.getService(), this.transactionData.getName(),
                this.transactionData.getIdentifier(), e.toString());
        this.end(State.ENDED);
    }

    /**
     * @param knownAvailable if more is available by now, another thread was faster
     * @return false if the chunk isn't there, or nothing is left to do
     */
    private boolean decodeNextChunk(long knownAvailable) {
        this.lock.lock();
        try {
            if (this.available > knownAvailable) {
                return true;
            }
            if (!this.isActive() || this.isComplete) {
                return false;
            }
            if (this.decoder == null && !this.openFile()) {
                return false;
            }
            byte[] chunk = this.chunks.read(this.nextChunk, System.currentTimeMillis());
            if (chunk == null) {
                return false;
            }
            this.checkFreeSpace(0);
            this.completeHash.update(chunk);
            this.decoder.decode(chunk, this.output);
            this.nextChunk++;

            if (this.state == State.OPENING) {
                this.checkStart();
                if (this.directory.isStored()) {
                    this.chunkDecoder = new ZipChunkDecoder(this.chunks, this.getKey(), this.decoder.getFileStart(), this.getSize(), this.file);
                }
            }
            if (this.nextChunk == this.chunks.getCount()) {
                this.finish();
            }
            this.state = State.RUNNING;
            this.chunksPerByte = (double) this.nextChunk / this.decoder.getWritten();
            this.available = this.decoder.getWritten();
            return true;
        } catch (Exception e) {
            this.fail(e);
            return false;
        } catch (Error e) {
            // Out of memory in the middle of a chunk, which can't be decoded again
            this.end(State.ENDED);
            throw e;
        } finally {
            this.lock.unlock();
        }
    }

    /**
     * Decodes the chunk with this position without those before it. Later it is decoded once more in its turn.
     *
     * @return false if that doesn't work, it isn't there, or it is its turn anyway
     */
    private boolean decodeAhead(long position) {
        if (this.chunkDecoder == null) {
            return false;
        }
        this.lock.lock();
        try {
            if (this.state != State.RUNNING || position >= this.getSize()
                    || this.chunkDecoder.getNeededChunk(position) <= this.nextChunk) {
                return false;
            }
            if (this.chunkDecoder.getAvailable(position) > 0) {
                return true; // Another thread was faster
            }
            this.checkFreeSpace(0);
            return this.chunkDecoder.decode(position, System.currentTimeMillis());
        } catch (Exception e) {
            this.fail(e);
            return false;
        } finally {
            this.lock.unlock();
        }
    }

    /**
     * Decodes the file from this position to the end, without what comes before it. Later it is decoded once more in its turn.
     *
     * @return false if not enough of the last chunks are there, or some of it is available already
     */
    private boolean decodeEnd(long position) {
        this.lock.lock();
        try {
            // What is decoded in its turn already stays as it is: only that is checked
            if (this.state != State.RUNNING || this.isComplete || this.availableEnd <= position || this.available > position) {
                return false;
            }
            this.checkFreeSpace(0);
            if (this.chunkDecoder != null) {
                boolean isDecoded = this.chunkDecoder.decodeEnd(position, System.currentTimeMillis());
                if (isDecoded) {
                    this.availableEnd = position;
                }
                return isDecoded;
            }
            if (this.endDecoder == null) {
                this.endDecoder = new ZipEndDecoder(this.directory, this.getKey(), position);
            }
            int count = this.endDecoder.decode(this.chunks, this.file, System.currentTimeMillis());
            this.endChunkCount = count > 0 ? count : this.endDecoder.getWantedChunkCount();
            if (count > 0) {
                this.availableEnd = position;
            }
            return count > 0;
        } catch (Exception e) {
            this.fail(e);
            return false;
        } finally {
            this.lock.unlock();
        }
    }

    private SecretKey getKey() {
        return new SecretKeySpec(this.transactionData.getSecret(), "AES");
    }

    /** @return false if a chunk that is needed for size and name isn't there */
    private boolean openFile() throws IOException, DataException, GeneralSecurityException, NotStreamableException {
        if (!this.readChunkList()) {
            return false;
        }
        ZipDirectory directory = ZipDirectory.read(this.chunks, this.getKey(), System.currentTimeMillis());
        if (directory == null) {
            return false;
        }
        this.directory = directory;
        this.file = directory.getFile(this.folder.toFile()).toPath();
        Files.createDirectories(this.file.getParent());
        this.checkFreeSpace(directory.getSize());
        // Sparse for decodeEnd(), or Windows would fill all that is missing before the end with zeros
        this.output = Files.newOutputStream(this.file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, StandardOpenOption.SPARSE);
        this.completeHash = MessageDigest.getInstance("SHA-256");
        this.decoder = new ZipMediaDecoder(directory, this.getKey());
        return true;
    }

    /** @return false if the metadata isn't there */
    private boolean readChunkList() throws IOException, DataException, NotStreamableException {
        if (this.chunks == null) {
            byte[] metadataHash = this.transactionData.getMetadataHash();
            ArbitraryDataFile metadataFile = ArbitraryDataFile.fromHash(metadataHash, this.transactionData.getSignature());
            if (!metadataFile.validateHash(metadataHash)) {
                return false;
            }
            ArbitraryDataTransactionMetadata metadata = new ArbitraryDataTransactionMetadata(metadataFile.getFilePath());
            metadata.read();
            this.chunks = new ChunkFiles(this.transactionData.getSignature(), metadata.getChunks(), this.transactionData.getSize());
        }
        return true;
    }

    private void checkFreeSpace(long needed) throws IOException {
        if (this.folder.toFile().getUsableSpace() < needed + MIN_FREE_SPACE) {
            throw new IOException("Not enough free space");
        }
    }

    private void checkStart() throws IOException, NotStreamableException {
        byte[] firstBytes;
        try (InputStream input = Files.newInputStream(this.file)) {
            firstBytes = input.readNBytes(16);
        }
        if (!MediaFormat.isMedia(firstBytes)) {
            throw new NotStreamableException("Not video or audio, or encrypted by an app");
        }
        this.isMedia = true;
        this.needed = this.getNeeded(this.decoder.getWritten(), this.getSize());
    }

    private void finish() throws IOException, NotStreamableException {
        this.decoder.finish();
        this.output.close();
        if (!Arrays.equals(this.completeHash.digest(), this.transactionData.getData())) {
            throw new NotStreamableException("Wrong hash of the complete file");
        }
        this.isComplete = true;
    }

    /** Whether the files of all chunks that aren't decoded yet are there. */
    public boolean areChunksThere() {
        this.lock.lock();
        try {
            return this.isActive() && this.readChunkList() && this.chunks.areThereFrom(this.nextChunk);
        } catch (Exception e) {
            this.fail(e);
            return false;
        } finally {
            this.lock.unlock();
        }
    }

    /** Searches for missing chunks, or starts the build if none is missing: nobody else does while we answer the requests. */
    private void keepDownloading(boolean isNextChunkMissing) {
        this.lock.lock();
        try {
            long now = System.nanoTime();
            if (!this.isActive() || now - this.nextDownloadCheck < 0) {
                return;
            }
            this.nextDownloadCheck = now + DOWNLOAD_CHECK_INTERVAL_NS;

            if (!this.areChunksThere()) {
                // With the lock, or it could bring back data that is deleted right now
                if (!this.isActive() || ArbitraryDataFileListManager.getInstance().broadcastFileListRequest(this.transactionData) != null
                        || !isNextChunkMissing || now - this.nextDirectRequest < 0) {
                    return;
                }
                // It is too early to search again, but the build's reader can ask peers directly
                this.nextDirectRequest = now + DIRECT_REQUEST_INTERVAL_NS;
            }
        } finally {
            this.lock.unlock();
        }

        this.startBuild();
    }

    /**
     * For the time after the last request, which often gets the last bytes before the build can start. After a jump it gets
     * them without all that is before them, so then the chunks tell. Doesn't wait for the requests.
     */
    void buildIfComplete() {
        if (this.state != State.RUNNING) {
            return;
        }
        boolean isComplete = this.available == this.getSize();
        if (!isComplete && this.isPlayedToEnd() && this.lock.tryLock()) {
            try {
                isComplete = this.areChunksThere();
            } finally {
                this.lock.unlock();
            }
        }
        if (isComplete) {
            this.startBuild();
        }
    }

    /**
     * Whether a player has jumped ahead and read on to the end. Not if it only looked into the middle, or for an index or
     * tags at the end: what nobody wants isn't decoded.
     */
    private boolean isPlayedToEnd() {
        ZipChunkDecoder chunkDecoder = this.chunkDecoder;
        MediaFormat.Needed needed = this.needed;
        if (chunkDecoder == null || needed == null) {
            return false;
        }
        long last = needed.end - 1;
        long before = Math.max(last - ArbitraryDataFile.CHUNK_SIZE, 0);
        return (last < this.available || chunkDecoder.getAvailable(last) > 0)
                && (before < this.available || chunkDecoder.getAvailable(before) > 0);
    }

    private void startBuild() {
        if (!this.reader.isBuilding() && !this.reader.isLoading()) {
            this.reader.loadAsynchronously(false, 1);
        }
    }

}
