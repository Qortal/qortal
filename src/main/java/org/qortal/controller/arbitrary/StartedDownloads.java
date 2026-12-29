package org.qortal.controller.arbitrary;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.qortal.arbitrary.ArbitraryDataFile;
import org.qortal.data.transaction.ArbitraryTransactionData;
import org.qortal.repository.DataException;
import org.qortal.utils.ArbitraryTransactionUtils;
import org.qortal.utils.Base58;

import java.io.File;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * The videos and audio files that somebody started to play here. They are fetched to their end, also while the player has
 * enough for a while, or is gone.
 * <p>
 * A download asks the peers that offered the chunks, and searches for others only a few times. When those peers are gone,
 * it is over, and only a player that waits would search again. So once no chunk has arrived for a while, this searches:
 * less and less often if that doesn't help, as each search goes through the whole network.
 */
class StartedDownloads {

    private static final Logger LOGGER = LogManager.getLogger(StartedDownloads.class);

    /** Until then, the download goes on by itself, or there may be replies to the last search. */
    private static final long QUIET_TIME = 30 * 1000L;
    /** After the first search. Each pause is twice as long as the one before it, until something arrives. */
    private static final long MIN_PAUSE = 30 * 1000L;
    private static final long MAX_PAUSE = 60 * 60 * 1000L;
    /** The same as long as its player or page is open, or something arrives now and then. */
    private static final long MAX_PAUSE_IF_ALIVE = 5 * 60 * 1000L;
    /** If so many chunks came after a search, or half of all that were missing, it helped: the next one doesn't have to wait. */
    private static final int ENOUGH_CHUNKS = 32;
    /** After so many searches without a chunk it is given up. That takes about a day. */
    private static final int MAX_SEARCHES_IN_VAIN = 30;
    /** One without a chunk is forgotten after this time, unless somebody asks for it. */
    private static final long MAX_TIME_WITHOUT_CHUNK = 60 * 60 * 1000L;
    /** The oldest one makes room for a new one. */
    private static final int MAX_DOWNLOADS = 100;

    private static class Download {
        final ArbitraryTransactionData transactionData;
        final String signature58;
        final File folder;
        volatile long lastWanted;
        // Only the thread that calls continueAll() uses these
        long lastWantedThen;
        long lastArrival;
        long lastSearch = 0;
        long pause = 0;
        int fileCount = -1;
        int fileCountAtSearch = 0;
        int searchesInVain = 0;
        /** With its lock, as a search would bring back data that is deleted right now. */
        boolean isRemoved = false;

        Download(ArbitraryTransactionData transactionData, String signature58, long now) throws DataException {
            this.transactionData = transactionData;
            this.signature58 = signature58;
            String hash58 = Base58.encode(transactionData.getData());
            this.folder = ArbitraryDataFile.getOutputFilePath(hash58, transactionData.getSignature(), false).getParent().toFile();
            this.lastWanted = now;
            this.lastArrival = now;
        }

        /** The list of chunks is one of the files. */
        void look(long now) {
            this.lastWantedThen = this.lastWanted;
            String[] files = this.folder.list((folder, name) -> !name.equals(".original"));
            int count = files != null ? files.length : 0;
            if (count > this.fileCount) {
                this.lastArrival = now;
            }
            this.fileCount = count;
            // Some may have been deleted to make room
            this.fileCountAtSearch = Math.min(this.fileCountAtSearch, count);
        }

        boolean goesOn(long now) {
            return now - Math.max(this.lastArrival, this.lastSearch) < QUIET_TIME;
        }

        boolean isSearchDue(long now, boolean isOpen) {
            return this.hasChunk() && now - this.lastSearch >= Math.min(this.pause, isOpen ? MAX_PAUSE_IF_ALIVE : MAX_PAUSE);
        }

        /** Without one nobody may have it at all: only a player that waits searches. */
        boolean hasChunk() {
            return this.fileCount >= 2;
        }

        /** Otherwise files would be deleted to make room for it, maybe its own. */
        boolean isRoomForRest() {
            ArbitraryDataStorageManager storageManager = ArbitraryDataStorageManager.getInstance();
            long missing = this.transactionData.getSize() - (this.fileCount - 1L) * ArbitraryDataFile.CHUNK_SIZE;
            return !storageManager.isStorageCapacityCalculated() || storageManager.getTotalDirectorySize() + missing
                    < storageManager.getStorageCapacityIncludingThreshold(ArbitraryDataStorageManager.DELETION_THRESHOLD);
        }

        /** Whether the next search has to wait for as long as the last ones made it. */
        void noteArrivals(boolean isOpen) {
            int arrived = this.fileCount - this.fileCountAtSearch;
            if (arrived > 0) {
                long chunkCount = (this.transactionData.getSize() + ArbitraryDataFile.CHUNK_SIZE - 1) / ArbitraryDataFile.CHUNK_SIZE;
                long missingAtSearch = chunkCount + 1 - this.fileCountAtSearch;
                boolean isEnough = arrived >= Math.min(ENOUGH_CHUNKS, missingAtSearch / 2);
                this.pause = isEnough ? 0 : Math.min(this.pause, MAX_PAUSE_IF_ALIVE);
            }
            if (arrived > 0 || isOpen) {
                this.searchesInVain = 0;
            }
        }

        void noteSearch(long now) {
            boolean isInVain = this.fileCount <= this.fileCountAtSearch;
            this.pause = Math.min(Math.max(this.pause * 2, MIN_PAUSE), isInVain ? MAX_PAUSE : MAX_PAUSE_IF_ALIVE);
            this.fileCountAtSearch = this.fileCount;
            this.searchesInVain++;
            this.lastSearch = now;
        }
    }

    /** By signature. */
    private final Map<String, Download> downloads = new ConcurrentHashMap<>();
    private volatile int leftCount = 0;

    /** Somebody asked for the data. */
    void add(ArbitraryTransactionData transactionData, long now) throws DataException {
        String signature58 = Base58.encode(transactionData.getSignature());
        Download download = this.downloads.get(signature58);
        if (download != null) {
            download.lastWanted = now;
            return;
        }
        this.downloads.putIfAbsent(signature58, new Download(transactionData, signature58, now));
        if (this.downloads.size() > MAX_DOWNLOADS) {
            this.downloads.values().stream().min(Comparator.comparingLong(oldest -> oldest.lastWanted)).ifPresent(this::remove);
        }
    }

    boolean contains(String signature58) {
        return this.downloads.containsKey(signature58);
    }

    boolean containsAny(Predicate<ArbitraryTransactionData> isMeant) {
        return this.downloads.values().stream().anyMatch(download -> isMeant.test(download.transactionData));
    }

    /** How many go on right now that nobody has open. */
    int getLeftCount() {
        return this.leftCount;
    }

    /** The data isn't wanted any more. When this returns, no search for it is sent. */
    void remove(String signature58) {
        Download download = this.downloads.get(signature58);
        if (download != null) {
            this.remove(download);
        }
    }

    private void remove(Download download) {
        synchronized (download) {
            download.isRemoved = true;
        }
        this.downloads.remove(download.signature58, download);
    }

    void clear() {
        this.downloads.values().forEach(this::remove);
        this.leftCount = 0;
    }

    /**
     * Searches for those that have stopped, and only for one at a time that nobody has open: the one whose last search is
     * the longest ago. Not to be called by two threads at a time.
     *
     * @param isOpen whether its player or page is open, by signature
     * @param isAnyAwaited whether a player waits for its video: then nothing is searched that nobody has open
     */
    void continueAll(long now, Predicate<String> isOpen, boolean isAnyAwaited) {
        List<Download> all = new ArrayList<>(this.downloads.values());
        all.forEach(download -> download.look(now));
        all.sort(Comparator.comparingLong((Download download) -> download.lastSearch)
                .thenComparingLong(download -> -download.lastWantedThen));
        boolean mayLeftSearch = !isAnyAwaited;
        int leftCount = 0;

        for (Download download : all) {
            boolean isThisOpen = isOpen.test(download.signature58);
            if (download.goesOn(now)) {
                leftCount += isThisOpen ? 0 : 1;
                continue;
            }
            if (!isThisOpen && !mayLeftSearch) {
                continue;
            }
            try {
                if (this.continueOne(download, now, isThisOpen) && !isThisOpen) {
                    leftCount++;
                    mayLeftSearch = false;
                }
            } catch (DataException e) {
                LOGGER.debug("Unable to continue the download of {}: {}", download.signature58, e.getMessage());
            } catch (RuntimeException e) {
                // One that fails doesn't stop the others
                LOGGER.debug("Unable to continue the download of {}, giving up: {}", download.signature58, e.toString());
                this.remove(download);
            }
        }
        this.leftCount = leftCount;
    }

    /** @return whether it is searched now */
    private boolean continueOne(Download download, long now, boolean isOpen) throws DataException {
        if (!download.hasChunk() && !isOpen && now - download.lastWantedThen > MAX_TIME_WITHOUT_CHUNK) {
            this.remove(download);
            return false;
        }
        download.noteArrivals(isOpen);
        if (!download.isSearchDue(now, isOpen)) {
            return false;
        }
        ArbitraryTransactionData transactionData = download.transactionData;
        if (download.searchesInVain >= MAX_SEARCHES_IN_VAIN
                || ArbitraryTransactionUtils.completeFileExists(transactionData)
                || ArbitraryTransactionUtils.allChunksExist(transactionData)
                || !ArbitraryDataStreamManager.isWanted(transactionData)) {
            this.remove(download);
            return false;
        }
        if (!download.isRoomForRest()) {
            return false;
        }

        synchronized (download) {
            if (download.isRemoved || !ArbitraryDataFileListManager.getInstance().searchToContinue(transactionData)) {
                return false;
            }
        }
        LOGGER.debug("Nothing arrives of {}, searching again", download.signature58);
        download.noteSearch(now);
        return true;
    }

}
