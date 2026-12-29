package org.qortal.controller.arbitrary;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.function.Function;
import java.util.function.Predicate;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.qortal.arbitrary.ArbitraryDataFile;
import org.qortal.arbitrary.metadata.ArbitraryDataTransactionMetadata;
import org.qortal.arbitrary.misc.Service;
import org.qortal.controller.Controller;
import org.qortal.data.arbitrary.ArbitraryFileListResponseInfo;
import org.qortal.data.network.PeerData;
import org.qortal.data.transaction.ArbitraryTransactionData;
import org.qortal.network.NetworkData;
import org.qortal.network.Peer;
import org.qortal.network.PeerAddress;
import org.qortal.network.PeerList;
import org.qortal.network.PeerSendManagement;
import org.qortal.network.PeerSendManager;
import org.qortal.network.message.GetArbitraryDataFileMessage;
import org.qortal.network.message.MessageException;
import org.qortal.network.message.MessageType;
import org.qortal.repository.DataException;
import org.qortal.repository.Repository;
import org.qortal.repository.RepositoryManager;
import org.qortal.settings.Settings;
import org.qortal.utils.ArbitraryTransactionUtils;
import org.qortal.utils.Base58;
import org.qortal.utils.ListUtils;
import org.qortal.utils.NTP;

public class ArbitraryDataFileRequestThread {

    private static final Logger LOGGER = LogManager.getLogger(ArbitraryDataFileRequestThread.class);

    // Batching configuration
    private static final long BATCH_INTERVAL_MS = 2000L;  // Interval between batches
    private static final long REFILL_DELAY_MS = 200L;     // Time from a chunk's arrival to the next requests
    private static final long METADATA_WAIT_MS = 5000L;   // How long the other chunks wait for the metadata, and most of them for the first one
    private static final long PLAYER_METADATA_WAIT_MS = 15000L; // The same if a player waits: without the metadata they are no use to it
    private static final int MAX_EARLY_SEARCHES = 3;      // Per batch, for peers that have the start of the file
    private static final long SEARCH_REPLIES_MS = 5000L;  // Few peers reply later to a search
    private static final long STUCK_MS = 3000L;           // A peer that sent nothing for so long may not have it
    private static final long SMALL_FILE_WAIT_MS = 6000L; // How long one waits behind the peer's other chunks before another peer is asked
    private static final long STALE_BATCH_TIMEOUT_MS = 300000L; // 5 minutes - remove batches that no chunk arrives for

    // Inner class to track pending chunks with their available peers
    // Store PeerData instead of Peer to prevent memory leaks from stale Peer objects
    private static class PendingChunk {
        final ArbitraryFileListResponseInfo responseInfo;
        final List<PeerData> availablePeers;  // Store lightweight PeerData instead of heavy Peer objects
        private final Set<String> holders = new HashSet<>();  // The peers that have it themselves, by getPeerKey(). The others are relays
        volatile boolean isAskedInVain = false;  // From all connected peers that offered it
        volatile boolean isUnsaved = false;  // It arrived, but can't be written

        PendingChunk(ArbitraryFileListResponseInfo responseInfo) {
            this.responseInfo = responseInfo;
            this.availablePeers = new ArrayList<>();
            // Use getPeerData() directly instead of getPeer().getPeerData() to avoid null pointer
            this.availablePeers.add(responseInfo.getPeerData());
        }

        /** @return whether it offered the chunk as a relay before, and has it itself now */
        synchronized boolean addPeer(Peer peer, boolean isRelay) {
            PeerData peerData = peer.getPeerData();
            boolean isNewHolder = !isRelay && holders.add(getPeerKey(peer));
            // Check if peer is already in the list (by PeerData)
            boolean alreadyAdded = availablePeers.stream()
                    .anyMatch(pd -> pd.equals(peerData));
            if (!alreadyAdded) {
                availablePeers.add(peerData);
            }
            if (!alreadyAdded || isNewHolder) {
                isAskedInVain = false;  // Not from this one yet, or not since it has the chunk
            }
            return alreadyAdded && isNewHolder;
        }

        /** It doesn't have the chunk after all. It may offer it again. */
        synchronized void removePeer(Peer peer) {
            PeerData peerData = peer.getPeerData();
            holders.remove(getPeerKey(peer));
            availablePeers.removeIf(pd -> pd.equals(peerData));
        }

        synchronized List<PeerData> getAvailablePeerData() {
            return new ArrayList<>(availablePeers);
        }

        synchronized boolean isRelay(Peer peer) {
            return !holders.contains(getPeerKey(peer));
        }

        // Resolve Peer objects on-demand from connected peers
        // Filters out disconnected peers, but keeps their (lightweight) data as they may come back
        synchronized List<Peer> getAvailablePeers(PeerList connectedPeers) {
            return availablePeers.stream()
                    .map(peerData -> connectedPeers.get(peerData))
                    .filter(peer -> peer != null)
                    .distinct()  // A peer that came back may be listed with both its ports
                    .collect(Collectors.toList());
        }
    }

    // What a peer has sent. Without the Peer, which may be gone long before the download ends
    private static class Sender {
        final boolean isDirect;
        final int chunksReceived;

        Sender(boolean isDirect, int chunksReceived) {
            this.isDirect = isDirect;
            this.chunksReceived = chunksReceived;
        }
    }

    // Inner class to track batches per signature
    private static class SignatureBatch {
        final String signature58;
        final long firstSeenTime;
        final Map<String, PendingChunk> pendingChunks = new ConcurrentHashMap<>();
        final Map<String, Sender> senders = new ConcurrentHashMap<>();  // Who sent chunks, by getPeerKey()
        final AtomicBoolean isRefillScheduled = new AtomicBoolean(false);
        boolean isRepeatNext = true;  // Whether the next request may be for a chunk that was asked for in vain
        int earlySearches = 0;  // Only the batch scheduler uses it
        volatile ArbitraryTransactionData transactionData = null;  // Cached transaction data to avoid repeated DB fetches
        volatile ArbitraryDataChunkRequestOrder requestOrder = null;  // File order of the chunks, read once the metadata file is on disk
        volatile long lastUpdatedTime;  // Track when chunks were last added/modified
        volatile long lastReceivedTime;  // When the last chunk arrived, or the batch was created

        SignatureBatch(String signature58, long firstSeenTime) {
            this.signature58 = signature58;
            this.firstSeenTime = firstSeenTime;
            this.lastUpdatedTime = firstSeenTime;  // Initialize to creation time
            this.lastReceivedTime = firstSeenTime;
        }
    }

    // Map to track batches by signature
    private final ConcurrentHashMap<String, SignatureBatch> signatureBatches = new ConcurrentHashMap<>();

    // Scheduler for batch processing
    private final ScheduledExecutorService batchScheduler = Executors.newScheduledThreadPool(2);

    // Thread-safe singleton using eager initialization
    // Static final fields are initialized during class loading, which is thread-safe
    private static final ArbitraryDataFileRequestThread INSTANCE = new ArbitraryDataFileRequestThread();

    private ArbitraryDataFileRequestThread() {
        // Start single scheduled task to process all batches every 2 seconds
        // Use scheduleWithFixedDelay to prevent overlapping executions if processing takes longer than interval
        batchScheduler.scheduleWithFixedDelay(this::processAllBatches, 1000, BATCH_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    public static ArbitraryDataFileRequestThread getInstance() {
        return INSTANCE;
    }

    /** Whether peers have offered chunks of it, and we are asking them. */
    public boolean isDownloading(String signature58) {
        return signatureBatches.containsKey(signature58);
    }

    /** Whether a chunk of it has arrived since then, or its download has begun. */
    public boolean hasReceivedSince(String signature58, long time) {
        SignatureBatch batch = signatureBatches.get(signature58);
        return batch != null && batch.lastReceivedTime > time;
    }

    /**
     * Called when a chunk is successfully received and saved. Removes the chunk from the batch's
     * pending set so it is no longer retried, and asks for the next ones soon.
     * Called from ArbitraryDataFileManager.receivedArbitraryDataFile.
     */
    public void onChunkReceived(String signature58, String hash58, Peer peer) {
        SignatureBatch batch = signatureBatches.get(signature58);
        if (batch != null) {
            PendingChunk chunk = batch.pendingChunks.remove(hash58);
            if (chunk != null) {
                batch.senders.merge(getPeerKey(peer), new Sender(!chunk.isRelay(peer), 1), (sender, last) ->
                        new Sender(sender.isDirect || last.isDirect, sender.chunksReceived + 1));
            }
            Long now = NTP.getTime();
            if (now != null) {
                batch.lastReceivedTime = now;
            }
            scheduleRefill(batch);
        }
    }

    /**
     * Called when a peer answered that it doesn't have a chunk it had offered: it isn't asked for that
     * one again unless it offers it again, and another peer is asked soon.
     */
    public void onChunkUnknown(String hash58, Peer peer) {
        for (SignatureBatch batch : signatureBatches.values()) {
            PendingChunk chunk = batch.pendingChunks.get(hash58);
            if (chunk != null) {
                chunk.removePeer(peer);
                scheduleRefill(batch);
            }
        }
    }

    /** Called when a chunk arrived but can't be saved: each peer sends it at most once more for each offer. */
    public void onChunkUnsaved(String signature58, String hash58) {
        SignatureBatch batch = signatureBatches.get(signature58);
        PendingChunk chunk = batch != null ? batch.pendingChunks.get(hash58) : null;
        if (chunk != null) {
            chunk.isUnsaved = true;
        }
    }

    /** The peer that sent a chunk can take another request: don't let it wait for the next batch run. */
    private void scheduleRefill(SignatureBatch batch) {
        if (batch.pendingChunks.isEmpty() || !batch.isRefillScheduled.compareAndSet(false, true)) {
            return;
        }
        try {
            batchScheduler.schedule(() -> {
                batch.isRefillScheduled.set(false);
                try {
                    if (signatureBatches.get(batch.signature58) == batch) {
                        sendBatchForSignature(batch, ArbitraryDataFileManager.getInstance(), null);
                    }
                } catch (Exception e) {
                    LOGGER.error("Error requesting more chunks of {}: {}", batch.signature58, e.getMessage(), e);
                }
            }, REFILL_DELAY_MS, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            LOGGER.debug("Not requesting more chunks of {}: shutting down", batch.signature58);
        }
    }

    /**
     * Stops a download whose data isn't wanted any more (deleted, or its name is blocked): what we
     * already asked for isn't saved.
     */
    public void cancelDownload(String signature58) {
        ArbitraryDataStreamManager.getInstance().cancel(signature58);  // First, as it searches for missing chunks

        ArbitraryDataFileManager adfm = ArbitraryDataFileManager.getInstance();
        ArbitraryDataFileListManager.getInstance().deleteFileListRequestsForSignature(signature58);
        adfm.markSignatureCompleted(signature58);  // So that late replies don't start it again

        SignatureBatch batch = signatureBatches.remove(signature58);
        if (batch != null) {
            synchronized (batch) {
                forgetRequests(batch, adfm);
                // It may have searched again until just now
                ArbitraryDataFileListManager.getInstance().deleteFileListRequestsForSignature(signature58);
                adfm.markSignatureCompleted(signature58);
            }
            adfm.clearTriedPeersForSignature(signature58);
        }
    }

    /** What was asked for already isn't saved then. */
    private static void forgetRequests(SignatureBatch batch, ArbitraryDataFileManager adfm) {
        synchronized (batch) {
            batch.pendingChunks.keySet().forEach(adfm::forgetChunkRequest);
            batch.pendingChunks.clear();
        }
    }

    public void processFileHashes(Long now, List<ArbitraryFileListResponseInfo> responseInfos, ArbitraryDataFileManager arbitraryDataFileManager) throws InterruptedException, MessageException {
        if (Controller.isStopping()) {
            shutdownFileFetcherPool();
            return;
        }

        Map<String, byte[]> signatureBySignature58 = new HashMap<>(responseInfos.size());
        Map<String, List<ArbitraryFileListResponseInfo>> responseInfoBySignature58 = new HashMap<>();

        PeerList completeConnectedPeers = NetworkData.getInstance().getImmutableHandshakedPeers();

        // Single snapshot of connected peers and nodeId->Peer map so we don't call getImmutableConnectedPeers() per response
        PeerList connectedPeersForNodeId = NetworkData.getInstance().getImmutableConnectedPeers();
        Map<String, Peer> nodeIdToPeer = connectedPeersForNodeId.stream()
                .filter(p -> p.getPeersNodeId() != null)
                .collect(Collectors.toMap(Peer::getPeersNodeId, Function.identity(), (existing, replacement) -> existing));

        // Remove any pending direct connects that have exceeded the timeout, increment others
        for (Map.Entry<String, Integer> peerTimeLapse : arbitraryDataFileManager.getPeerTimeOuts().entrySet()) {
            // ... (Peer Timeout Logic) ...
            String peer = peerTimeLapse.getKey();
            Integer elapsedSeconds = peerTimeLapse.getValue();

            if (elapsedSeconds > 12 ) {  // stale, drop list and counter
                arbitraryDataFileManager.removePeerTimeOut(peer);
                LOGGER.debug("Removing Peer: {} for time out greater than 8", peer);
            }
        }

        // Add +1 to all peers pending connection
        arbitraryDataFileManager.incrementTimeOuts();

        // If we have some held hashes waiting for a peer connection
        LOGGER.trace("Do we have pending chunks?: {}", arbitraryDataFileManager.pendingPeersAndChunks());
        if (arbitraryDataFileManager.pendingPeersAndChunks()) {
            for (Map.Entry<String, List<ArbitraryFileListResponseInfo>> peerWithInfos: arbitraryDataFileManager.getPendingPeerAndChunks().entrySet()) {

                String peerString = peerWithInfos.getKey();
                PeerAddress peerAddress = new PeerAddress(peerString);
                // We need to check by IP/Host here, and then put in the proper peer object

                LOGGER.trace("We are going to look for: {}",peerString);
                Peer connectedPeer = NetworkData.getInstance().getPeerByPeerAddress( peerAddress );

                if (connectedPeer == null)
                    LOGGER.debug("connectedPeer is null, not connected, {}", peerString);
                //if (connectedPeer != null && completeConnectedPeers.contains(connectedPeer)) {            // If the peer is now connected
                if (connectedPeer != null ) {            // If the peer is now connected
                    LOGGER.trace("We are adding responseInfos from the queue");
                    responseInfos.addAll(peerWithInfos.getValue());     // add all responseInfos for this peer to the list
                    arbitraryDataFileManager.removePeerTimeOut(peerString);
                    arbitraryDataFileManager.setIsConnecting(peerString, false);
                }
            }
        }

        if (responseInfos.isEmpty())
            return;

        // Decode each unique signature58 once (shared across many responses) instead of per response
        Map<String, byte[]> decodedSignatureBySignature58 = new HashMap<>();

        for( ArbitraryFileListResponseInfo responseInfo : responseInfos) {

            if( responseInfo == null ) continue;

            if (Controller.isStopping()) {
                return;
            }

            // Skip if we recently finished fetching this resource (avoids work for late file_list responses)
            if (arbitraryDataFileManager.isSignatureRecentlyCompleted(responseInfo.getSignature58())) {
                continue;
            }

            Boolean isDirectlyConnectable = responseInfo.isDirectConnectable();
            LOGGER.trace("Is Directly Connectable: {}", isDirectlyConnectable);

            // Direct: we're connected to the content holder — resolve by nodeId (from single snapshot map).
            // Relay: we're connected to the sender (relay) — resolve by PeerData using handshaked snapshot.
            Peer connectedPeer = null;
            if (Boolean.TRUE.equals(isDirectlyConnectable)) {
                String nodeId = responseInfo.getNodeId();
                if (nodeId != null) {
                    connectedPeer = nodeIdToPeer.get(nodeId);
                }
            } else {
                PeerData peerData = responseInfo.getPeerData();
                if (peerData != null) {
                    connectedPeer = completeConnectedPeers.get(peerData);
                    if (connectedPeer != null) {
                        LOGGER.trace("Relay: resolved peer by PeerData: {}", peerData.getAddress());
                    }
                }
            }


            if (Boolean.TRUE.equals(isDirectlyConnectable)) {
                if (connectedPeer == null) {
                    // Peer not connected - create Peer from PeerData if needed for pending/connect
                    Peer peer;
                    PeerData peerData = responseInfo.getPeerData();
                    if (peerData != null) {
                        peer = new Peer(peerData, Peer.NETWORKDATA);
                    } else {
                        LOGGER.warn("Cannot create Peer: PeerData is null for responseInfo with hash {}", responseInfo.getHash58());
                        continue;
                    }
                    arbitraryDataFileManager.addResponseToPending(peer, responseInfo);
                    if (!arbitraryDataFileManager.getIsConnectingPeer(peer.toString())) {
                        LOGGER.trace("Forcing Connect for QDN to: {}", peer);
                        arbitraryDataFileManager.setIsConnecting(peer.toString(), true);
                        NetworkData.getInstance().forceConnectPeerAsync(peer);
                    }
                    continue;
                }
                if (now - responseInfo.getTimestamp() >= ArbitraryDataManager.ARBITRARY_RELAY_TIMEOUT || responseInfo.getSignature58() == null) {
                    LOGGER.trace("TIMED OUT in ArbitraryDataFileRequestThread");
                    continue;
                }
            }

             // Decode signature once per unique signature58 (many responses share the same signature)
             byte[] signature = decodedSignatureBySignature58.computeIfAbsent(responseInfo.getSignature58(), k -> Base58.decode(k));

            // We resolve by nodeId only; nodeId is always present, so we need connectedPeer to fetch
            if (signature == null || connectedPeer == null) {
                LOGGER.trace("Signature was null or hash was null or no connected peer for fetch (by nodeId)");
                continue;
            }

            // Store responseInfo that carries the nodeId-resolved peer so getPeer/getAvailablePeers use the same connection
            ArbitraryFileListResponseInfo infoToAdd = new ArbitraryFileListResponseInfo(
                    responseInfo.getHash58(),
                    responseInfo.getSignature58(),
                    connectedPeer,
                    responseInfo.getNodeId(),
                    responseInfo.getTimestamp(),
                    responseInfo.getRequestTime(),
                    responseInfo.getRequestHops(),
                    responseInfo.isDirectConnectable());

            // We want to process this file, store and map data to process later
            signatureBySignature58.put(responseInfo.getSignature58(), signature);
            responseInfoBySignature58 // Can contain different peers
                    .computeIfAbsent(responseInfo.getSignature58(), signature58 -> new ArrayList<>())
                    .add(infoToAdd);
        }

        // if there are no signatures, then there is nothing to process and nothing query the database
        if( signatureBySignature58.isEmpty() ) return;

        List<ArbitraryTransactionData> arbitraryTransactionDataList = new ArrayList<>();

        // Fetch the transaction data
        try (final Repository repository = RepositoryManager.getRepository()) {
            arbitraryTransactionDataList.addAll(
                    ArbitraryTransactionUtils.fetchTransactionDataList(repository, new ArrayList<>(signatureBySignature58.values())));
        } catch (DataException e) {
            LOGGER.warn("Unable to fetch transaction data from DB: {}", e.getMessage());
        }

        if( !arbitraryTransactionDataList.isEmpty() ) {
            LOGGER.trace("List of files is not empty, adding to batch system");

            // PHASE 2: Send immediate metadata requests before batching
            // OPTIMIZATION: Metadata is ALWAYS the first element in response lists that contain it
            // (see ArbitraryDataFileListManager line 876 and shuffle exclusion line 963)
            for(ArbitraryTransactionData data : arbitraryTransactionDataList) {
                byte[] metadataHash = data.getMetadataHash();
                
                if (metadataHash == null) {
                    continue; // No metadata for this resource
                }
                
                String signature58 = Base58.encode(data.getSignature());
                String metadataHash58 = Base58.encode(metadataHash);
                // Cache metadata hash so receivedArbitraryDataFile can skip DB fetch for non-metadata chunks
                arbitraryDataFileManager.setMetadataHashForSignature(data.getSignature(), metadataHash);
                List<ArbitraryFileListResponseInfo> responseInfoList = responseInfoBySignature58.get(signature58);
                
                if (responseInfoList == null || responseInfoList.isEmpty()) {
                    continue;
                }
                
                // Check if first element is metadata (it should be if peer has it)
                ArbitraryFileListResponseInfo firstResponse = responseInfoList.get(0);
                
                // If first element isn't metadata, peer probably doesn't have it - skip
                if (!metadataHash58.equals(firstResponse.getHash58())) {
                    LOGGER.trace("First hash for {} is not metadata - peer may not have metadata yet", signature58);
                    continue; // Don't process this response list for immediate metadata
                }
                
                // First element IS metadata - process immediately
                try {
                    // Check if metadata already exists on disk
                    ArbitraryDataFile metadataFile = ArbitraryDataFile.fromHash(metadataHash, data.getSignature());
                    
                    if (!metadataFile.exists()) {
                        // Metadata doesn't exist - check if we're already requesting it
                        if (!arbitraryDataFileManager.arbitraryDataFileRequests.containsKey(metadataHash58)) {
                            // Resolve peer from connected peers
                            Peer peer = firstResponse.getPeer(completeConnectedPeers);
                            if (peer == null) {
                                peer = completeConnectedPeers.get(firstResponse.getPeerData());
                            }
                            
                            if (peer != null) {
                                // Mark as requesting atomically
                                String peerAddress = peer.getPeerData().getAddress().toString();
                                Long prev = arbitraryDataFileManager.arbitraryDataFileRequests.putIfAbsent(metadataHash58, now);
                                
                                if (prev == null) {
                                    // We won the race - send request NOW
                                    arbitraryDataFileManager.addGuardTracking(metadataHash58);
                                    // So a retry from the batch asks another peer
                                    int messageId = newMessageId();
                                    arbitraryDataFileManager.recordChunkRequested(metadataHash58, signature58, peerAddress, messageId, now);
                                    
                                    try {
                                        GetArbitraryDataFileMessage message = new GetArbitraryDataFileMessage(
                                            data.getSignature(), metadataHash);
                                        message.setId(messageId);
                                        // Queue message through PeerSendManager (same as batch system)
                                        PeerSendManagement.getInstance().getOrCreateSendManager(peer, true)
                                            .queueMessage(message, metadataHash58);
                                    } catch (MessageException e) {
                                        LOGGER.error("Failed to queue immediate metadata request for hash {}: {}", 
                                            metadataHash58, e.getMessage());
                                        // Remove from request tracking since we failed to send
                                        arbitraryDataFileManager.forgetChunkRequest(metadataHash58, peerAddress);
                                    }
                                }
                            }
                        }
                    }
                    
                    // The metadata stays in the response list: the batch keeps it with every peer that
                    // offered it, so a lost reply is asked again from another peer. The chunks of
                    // a video or audio file wait for it (see applyRequestOrder).

                } catch (DataException e) {
                    LOGGER.warn("Error checking/requesting metadata file for {}: {}", signature58, e.getMessage());
                    // Continue anyway - let it go through normal batching if immediate send failed
                }
            }

            // Instead of sending immediately, add chunks to batching system
            for(ArbitraryTransactionData data : arbitraryTransactionDataList ) {  // a file
                String signature58 = Base58.encode(data.getSignature());
                List<ArbitraryFileListResponseInfo> responseInfoList = responseInfoBySignature58.get(signature58);
                
                if (responseInfoList == null || responseInfoList.isEmpty()) {
                    continue;
                }

                // Get or create batch for this signature
                SignatureBatch batch = signatureBatches.computeIfAbsent(signature58, sig -> {
                    SignatureBatch newBatch = new SignatureBatch(sig, now);
                    LOGGER.trace("Created new batch for signature {}", sig);
                    return newBatch;
                });
                
                // Cache transaction data if we have it and batch doesn't have it yet
                if (batch.transactionData == null && data != null) {
                    batch.transactionData = data;
                }

                // Add chunks to batch, tracking peer availability
                for( ArbitraryFileListResponseInfo responseInfo : responseInfoList) {
                    // Resolve Peer from connected peers using stored PeerData
                    Peer peer = responseInfo.getPeer(completeConnectedPeers);
                    if (peer == null) {
                        // Try via PeerData directly
                        peer = completeConnectedPeers.get(responseInfo.getPeerData());
                    }
                    LOGGER.trace("ResponseInfo peer: {}", peer);

                    // Use the PeerList snapshot for a host/IP-only lookup to ensure we have
                    // the *current* connected Peer object for messaging.
                    Peer connectedPeer = peer;

                    if (connectedPeer == null) {
                        // Peer is no longer connected/handshaked in the snapshot. Skip processing this request.
                        LOGGER.trace("Peer {} for hash {} is no longer handshaked/connected. Skipping.", responseInfo.getPeerData(), responseInfo.getHash58());
                        continue;
                    }

                    // Update the 'peer' variable to the connected one
                    peer = connectedPeer;
                    LOGGER.trace("We set peer to: {}", peer);
                    
                    // Store as final for lambda usage
                    final Peer finalPeer = peer;

                    String fileHash = responseInfo.getHash58();
                    String peerAddress = finalPeer.getPeerData().getAddress().toString();
                    // It doesn't have the chunk itself (or we can't connect to the peer that does)
                    boolean isRelay = !Boolean.TRUE.equals(responseInfo.isDirectConnectable())
                            && responseInfo.getRequestHops() != null && responseInfo.getRequestHops() > 0;
                    
                    // IMPORTANT: Check if hash is already in batch FIRST - this allows adding multiple peers
                    // to chunks that are waiting to be sent, even if they're also being requested
                    if (batch.pendingChunks.containsKey(fileHash)) {
                        // Hash is already in batch - add this peer as available source, but don't process it again
                        PendingChunk existingChunk = batch.pendingChunks.get(fileHash);
                        boolean wasRelay = existingChunk != null && existingChunk.addPeer(finalPeer, isRelay);
                        if (!isRelay) {
                            boolean isForwarded = responseInfo.getRequestHops() == null || responseInfo.getRequestHops() > 0;
                            arbitraryDataFileManager.onChunkOffered(fileHash, signature58, peerAddress, wasRelay, isForwarded, now);
                        }
                        // It offers the chunk (again), so it can be asked (again), unless we are waiting for its answer
                        if (!arbitraryDataFileManager.getChunkRequests().isRequested(fileHash, peerAddress)) {
                            arbitraryDataFileManager.clearTriedPeerForChunk(signature58, fileHash, peerAddress);
                        }
                        batch.lastUpdatedTime = System.currentTimeMillis();  // Update timestamp
                     
                        continue; // Skip - don't let it get sent again
                    }
                    
                    // Skip if file already exists on disk - no need to request it
                    try {
                        byte[] fileHashBytes = Base58.decode(fileHash);
                        ArbitraryDataFile existingFile = ArbitraryDataFile.fromHash(fileHashBytes, data.getSignature());
                        if (existingFile.exists()) {
                            LOGGER.trace("Skipping hash {} - file already exists on disk", fileHash);
                            continue;
                        }
                        
                        // Check relay cache before network request
                        byte[] cachedChunk = arbitraryDataFileManager.loadFromRelayCache(fileHash);
                        if (cachedChunk != null) {
                            LOGGER.debug("Hash {} found in relay cache, skipping network request (cache hit!)", fileHash);
                            // Save from cache to permanent storage
                            try {
                                ArbitraryDataFile cachedFile = new ArbitraryDataFile(cachedChunk, data.getSignature(), false);
                                if (cachedFile.validateHash(fileHashBytes)) {
                                    cachedFile.save();
                                    if (data.getMetadataHash() != null && Arrays.equals(data.getMetadataHash(), fileHashBytes)) {
                                        ArbitraryDataCacheManager.getInstance().addToUpdateQueue(data);
                                    }
                                    LOGGER.trace("Saved chunk {} from relay cache to permanent storage", fileHash);
                                    continue; // Skip adding to batch
                                } else {
                                    LOGGER.warn("Cached chunk {} failed hash validation, removing from cache and will re-request", fileHash);
                                    // Let it fall through to network request
                                }
                            } catch (Exception e) {
                                LOGGER.warn("Failed to save chunk {} from relay cache: {}", fileHash, e.getMessage());
                                // Fall through to network request
                            }
                        }
                        
                    } catch (DataException e) {
                        LOGGER.warn("Error checking if file exists for hash {}: {}", fileHash, e.getMessage());
                        // Continue anyway - better to request than to skip on error
                    }

                    // Hash is NOT in batch yet - add it normally
                    // Add chunk to batch with peer availability info
                    PendingChunk pendingChunk = batch.pendingChunks.computeIfAbsent(fileHash, h -> {
                        // Update timestamp when adding new chunk
                        batch.lastUpdatedTime = System.currentTimeMillis();
                        
                        // Create a new pending chunk with updated peer reference
                        ArbitraryFileListResponseInfo updatedInfo = new ArbitraryFileListResponseInfo(
                            responseInfo.getHash58(),
                            responseInfo.getSignature58(),
                            finalPeer,  // Use the final connected peer
                            responseInfo.getNodeId(),
                            responseInfo.getTimestamp(),
                            responseInfo.getRequestTime(),
                            responseInfo.getRequestHops(),
                            responseInfo.isDirectConnectable()
                        );
                        return new PendingChunk(updatedInfo);
                    });
                    
                    // Add this peer as an available source for this chunk
                    pendingChunk.addPeer(finalPeer, isRelay);
                    
                    LOGGER.trace("[PEER_ADD_NEW] Added hash {} to batch for signature {} with peer {} (new chunk)", fileHash, signature58, peer);
                }

                if (arbitraryDataFileManager.isSignatureRecentlyCompleted(signature58)
                        && !isOnDisk(Base58.encode(data.getData()), data.getSignature())) {
                    // Deleted or blocked meanwhile: cancelDownload() may have come before there was a batch
                    signatureBatches.remove(signature58, batch);
                    forgetRequests(batch, arbitraryDataFileManager);
                    arbitraryDataFileManager.clearTriedPeersForSignature(signature58);
                    continue;
                }

                // Ask at once, the global scheduler handles the rest
                sendBatchForSignature(batch, arbitraryDataFileManager, null);
              
            }

        }
    }

    public void shutdownFileFetcherPool() {
        // Shutdown batch scheduler
        batchScheduler.shutdown();
        try {
            if (!batchScheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                batchScheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            batchScheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Get unique peer count for a file request by signature.
     * @param signature58 Base58-encoded transaction signature
     * @return Number of unique peers available, or null if no active batch
     */
    public Integer getPeerCountForSignature(String signature58) {
        SignatureBatch batch = signatureBatches.get(signature58);
        if (batch == null) {
            return null; // No active batch for this signature
        }
        
        PeerList connectedPeers = NetworkData.getInstance().getImmutableHandshakedPeers();
        
        // Count unique peers across all chunks
        Map<PeerData, PeerData> uniquePeers = new HashMap<>();
        
        for (PendingChunk chunk : batch.pendingChunks.values()) {
            List<Peer> availablePeers = chunk.getAvailablePeers(connectedPeers);
            for (Peer peer : availablePeers) {
                uniquePeers.put(peer.getPeerData(), peer.getPeerData());
            }
        }
        
        return uniquePeers.size();
    }

    /**
     * Helper class to store peer details during processing.
     */
    public static class PeerDetails {
        public final Peer peer;
        public final boolean isDirect;
        /** Number of chunks this peer has available for this request. */
        public final int chunksAvailable;
        /** Number of chunks this peer has sent for this request. */
        public final int chunksReceived;
        
        public PeerDetails(Peer peer, boolean isDirect, int chunksAvailable, int chunksReceived) {
            this.peer = peer;
            this.isDirect = isDirect;
            this.chunksAvailable = chunksAvailable;
            this.chunksReceived = chunksReceived;
        }
    }

    /**
     * Get detailed peer information for a file request by signature.
     * @param signature58 Base58-encoded transaction signature
     * @return Details of the unique peers, or null if no active batch
     */
    public Collection<PeerDetails> getDetailedPeersForSignature(String signature58) {
        SignatureBatch batch = signatureBatches.get(signature58);
        if (batch == null) {
            return null; // No active batch for this signature
        }
        
        PeerList connectedPeers = NetworkData.getInstance().getImmutableHandshakedPeers();
        
        // Track unique peers with their details, also those that have sent all they had
        Map<String, PeerDetails> peerDetailsMap = new HashMap<>();
        for (Peer peer : connectedPeers) {
            Sender sender = batch.senders.get(getPeerKey(peer));
            if (sender != null) {
                peerDetailsMap.put(getPeerKey(peer), new PeerDetails(peer, sender.isDirect, 0, sender.chunksReceived));
            }
        }
        
        for (PendingChunk chunk : batch.pendingChunks.values()) {
            for (Peer peer : chunk.getAvailablePeers(connectedPeers)) {
                boolean isDirect = !chunk.isRelay(peer);
                peerDetailsMap.merge(getPeerKey(peer), new PeerDetails(peer, isDirect, 1, 0),
                        // If ANY chunk is direct, mark as direct; sum chunk count
                        (existing, more) -> new PeerDetails(peer, existing.isDirect || more.isDirect,
                                existing.chunksAvailable + 1, existing.chunksReceived));
            }
        }
        
        return peerDetailsMap.values();
    }

    /** The same after a peer came back. */
    private static String getPeerKey(Peer peer) {
        String nodeId = peer.getPeersNodeId();
        return nodeId != null ? nodeId : peer.toString();
    }

    /**
     * Process all active batches. Called by scheduler every 2 seconds.
     * Sends incremental batches and removes batches when all chunks are requested.
     */
    private void processAllBatches() {
        try {
            Long now = NTP.getTime();
            if (now == null) {
                LOGGER.warn("NTP time is null, skipping batch processing");
                return;
            }


            // One snapshot per run so sendBatchForSignature does not take N snapshots (one per batch)
            PeerList connectedPeers = NetworkData.getInstance().getImmutableHandshakedPeers();

            // Process each active batch
            Iterator<Map.Entry<String, SignatureBatch>> iterator = signatureBatches.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<String, SignatureBatch> entry = iterator.next();
                SignatureBatch batch = entry.getValue();
                
                if (batch.transactionData != null && ListUtils.isNameBlocked(batch.transactionData.getName())) {
                    cancelDownload(batch.signature58);
                    continue;
                }

                long elapsed = now - batch.lastReceivedTime;
                
                // Remove stale batches that no chunk arrived for in a long time (prevents memory leak from stuck chunks)
                if (elapsed > STALE_BATCH_TIMEOUT_MS) {
                    int remainingChunks = batch.pendingChunks.size();
                    ArbitraryDataFileManager.getInstance().clearTriedPeersForSignature(batch.signature58);
                    iterator.remove();
                    LOGGER.debug("Removed stale batch for signature {} (last chunk: {}s ago, {} chunks remaining)",
                                batch.signature58, elapsed / 1000, remainingChunks);
                    continue;
                }
                
                // Count remaining chunks (chunks removed on receive via onChunkReceived)
                int remainingChunks = batch.pendingChunks.size();
                
                LOGGER.trace("Signature {}: {} chunks remaining (last chunk: {}s ago)",
                            batch.signature58, remainingChunks, elapsed / 1000);
                
                if (remainingChunks == 0) {
                    // Only remove if batch has been idle for at least 5 seconds
                    // This prevents race condition where chunks are added right after we check
                    long idleTime = now - batch.lastUpdatedTime;
                    if (batch.requestOrder == null) {
                        // The metadata came last: this reads the order, to see what nobody offered yet
                        sendBatchForSignature(batch, ArbitraryDataFileManager.getInstance(), connectedPeers);
                    }
                    boolean isStuck = searchAgainIfStuck(batch, ArbitraryDataFileManager.getInstance(), connectedPeers, now);
                    if (idleTime > 5000 && !isStuck) {  // 5 seconds
                        ArbitraryDataFileManager.getInstance().clearTriedPeersForSignature(batch.signature58);
                        iterator.remove();
                        LOGGER.trace("Removed completed batch for signature {} (all chunks requested, idle for {}ms)", 
                                    batch.signature58, idleTime);
                    } else {
                        LOGGER.trace("Batch for signature {} is empty but not idle yet (idle: {}ms), keeping for next check", 
                                     batch.signature58, idleTime);
                    }
                } else {
                    sendBatchForSignature(batch, ArbitraryDataFileManager.getInstance(), connectedPeers);
                    searchAgainIfStuck(batch, ArbitraryDataFileManager.getInstance(), connectedPeers, now);
                }
            }
        } catch (Throwable e) {
            // Also when out of memory: the scheduler never runs it again after one that gets out
            LOGGER.error("Error in batch processing: {}", e.getMessage(), e);
        }
    }

    /**
     * Selects a peer for a chunk using tier-based load balancing with capacity-proportional distribution.
     * 
     * Selection strategy:
     * 1. Categorize peers by tier (based on hop count):
     *    - Tier 1: Hops 0-1 (BEST - directly connected)
     *    - Tier 2: Hops 2-3 (MEDIUM)
     *    - Tier 3: Hops 4+ (WORST)
     * 
     * 2. Always select from best available tier (quality-first prioritization)
     * 
     * 3. Within tier, sort by CAPACITY-WEIGHTED load (not raw load):
     *    - Fast peers can handle more chunks before being deprioritized
     *    - Capacity = 1000.0 / RTT (chunks per second)
     *    - Weighted load = currentLoad / capacity (normalized workload)
     *    - Then RTT with what it has left to send of other resources, queue size as tie-breakers
     * 
     * 4. A peer only gets as many chunks as it may have open requests (see ArbitraryDataChunkRequestTracker),
     *    and one that left our requests unanswered lately only gets what no other peer has room for
     * 
     * This ensures:
     * - Fast peers get proportionally more work than slow peers
     * - Better quality peers always preferred over worse ones
     * - Slow peers aren't excluded, just get less work
     * - Load is balanced proportionally within each quality tier
     * 
     * @param chunk the chunk to assign
     * @param peerSnapshots map of chunks to their available peers
     * @param availablePeersMap map of PeerData to connected Peer objects
     * @param chunksByPeer current assignment of chunks to peers (for load tracking)
     * @param signature58 the file signature (for cooldown checking)
     * @param adfm the ArbitraryDataFileManager instance
     * @param now current timestamp
     * @param roomByPeer how many more chunks each peer may be asked for in this batch
     * @return selected peer, or null if no peer available
     */
    private Peer selectPeerWithLoadBalancing(
            PendingChunk chunk,
            Map<PendingChunk, List<Peer>> peerSnapshots,
            Map<PeerData, Peer> availablePeersMap,
            Map<Peer, List<PendingChunk>> chunksByPeer,
            String signature58,
            ArbitraryDataFileManager adfm,
            long now,
            Map<Peer, Integer> roomByPeer,
            Map<String, Integer> openForOthers,
            Set<String> excludedPeers) {
        
        // Get chunk's hop count to determine preferred quality
        Integer chunkHops = chunk.responseInfo.getRequestHops();
        int hopCount = (chunkHops != null) ? chunkHops : 100; // Treat null as high hops
        
        // Collect all available peers for this chunk with their tier and metrics
        List<PeerCandidate> tier1 = new ArrayList<>(); // Low hops (0-1)
        List<PeerCandidate> tier2 = new ArrayList<>(); // Medium hops (2-3)
        List<PeerCandidate> tier3 = new ArrayList<>(); // High hops (4+)
        List<PeerCandidate> silent = new ArrayList<>(); // Peers that didn't answer lately
        
        Set<String> triedPeers = adfm.getTriedPeersForChunk(signature58, chunk.responseInfo.getHash58());
        for (Peer peer : peerSnapshots.get(chunk)) {
            Peer connectedPeer = availablePeersMap.get(peer.getPeerData());
            if (connectedPeer == null) {
                continue; // Skip disconnected peers
            }
            
            String peerAddress = connectedPeer.getPeerData().getAddress().toString();
            if (excludedPeers.contains(peerAddress)) {
                continue;
            }
            if (triedPeers.contains(peerAddress)) {
                continue; // Already tried this peer for this chunk (timeout or in-flight); retry from another peer
            }
            
            // Check if this peer is in cooldown for this file (sent invalid data for ANY chunk of this file before)
            if (adfm.isSignaturePeerInCooldown(signature58, peerAddress)) {
                LOGGER.debug("Skipping peer {} for file {} - in 10min cooldown due to previous hash mismatch on this file", 
                    peerAddress, signature58);
                continue; // Skip this peer - they sent invalid data for this file before
            }
            
            // Factor 1: Current load (chunks assigned in this batch)
            int currentLoad = chunksByPeer.getOrDefault(connectedPeer, Collections.emptyList()).size();
            if (currentLoad >= roomByPeer.get(connectedPeer)) {
                continue; // It has enough to do for now
            }
            
            // Factor 2: Queue size (number of queued messages)
            PeerSendManager sendManager = PeerSendManagement.getInstance().getOrCreateSendManager(connectedPeer, true);
            int queueSize = sendManager.getQueueMessageSize() + connectedPeer.getSendQueueSize();
            
            // Factor 3: Round trip time (lower is better)
            Long transferTime = connectedPeer.getDownloadSpeedTracker().getLatestRoundTripTime();
            long roundTripTime = (transferTime != null && transferTime > 0) ? transferTime : Long.MAX_VALUE;
            
            // Create candidate
            PeerCandidate candidate = new PeerCandidate(
                connectedPeer, 
                currentLoad, 
                openForOthers.getOrDefault(peerAddress, 0),
                adfm.getChunkRequests().getQuickestAnswer(peerAddress),
                hopCount,
                queueSize,
                roundTripTime
            );
            
            // Categorize by tier based on hop count
            // Real queue capacity check happens later in sendBatchForSignature()
            if (adfm.getChunkRequests().isSilent(signature58, peerAddress, now)) {
                silent.add(candidate);
            } else if (hopCount <= 1) {
                // Tier 1: Low hops (0-1) - BEST quality
                tier1.add(candidate);
            } else if (hopCount <= 3) {
                // Tier 2: Medium hops (2-3) - MEDIUM quality
                tier2.add(candidate);
            } else {
                // Tier 3: High hops (4+) - WORST quality
                tier3.add(candidate);
            }
        }
        
       
        
        // Select from best available tier (quality-based prioritization)
        List<PeerCandidate> selectedTier = null;
        if (!tier1.isEmpty()) {
            selectedTier = tier1;
        } else if (!tier2.isEmpty()) {
            selectedTier = tier2;
        } else if (!tier3.isEmpty()) {
            selectedTier = tier3;
        } else if (!silent.isEmpty()) {
            selectedTier = silent;
        } else {
            // No peers available for this chunk
            return null;
        }
        
        // Sort within tier by: capacity-weighted load, expected time (see 2.), queue size, hop count
        // CAPACITY-PROPORTIONAL: Fast peers can accumulate more chunks before being deprioritized
        // Weighted load = currentLoad / capacity, where capacity = 1000.0 / RTT (chunks/sec)
        selectedTier.sort((c1, c2) -> {
            // 1. Calculate capacity-weighted load (normalized workload)
            // Capacity = 1000 / RTT (chunks per second)
            // Weighted load = currentLoad / capacity (how "full" the peer is relative to its speed)
            // For peers with no RTT data (0 or Long.MAX_VALUE), assume a default RTT of 5000ms
            // This gives them a fair chance to establish their actual RTT instead of being permanently penalized
            final long DEFAULT_RTT_MS = 5000L;
            
            long effectiveRTT1 = (c1.roundTripTime != Long.MAX_VALUE && c1.roundTripTime > 0)
                ? c1.roundTripTime : DEFAULT_RTT_MS;
            long effectiveRTT2 = (c2.roundTripTime != Long.MAX_VALUE && c2.roundTripTime > 0)
                ? c2.roundTripTime : DEFAULT_RTT_MS;
            
            double capacity1 = 1000.0 / effectiveRTT1;
            double capacity2 = 1000.0 / effectiveRTT2;
            
            double weightedLoad1 = c1.currentLoad / capacity1;
            double weightedLoad2 = c2.currentLoad / capacity2;
            
            // Lower weighted load wins (peer with more relative capacity available)
            // This means fast peers naturally get more chunks before being deprioritized
            // Direct comparison without epsilon - let Double.compare handle precision
            int weightedLoadComparison = Double.compare(weightedLoad1, weightedLoad2);
            if (weightedLoadComparison != 0) {
                return weightedLoadComparison;
            }
            
            // 2. The peer that probably sends it first wins (tie-breaker when weighted loads are exactly equal)
            //    This handles the case where both peers have 0 load and ensures fast peers are preferred.
            //    What a peer has left to send of other resources comes before it, as they all share its queue.
            //    What it has left of this one isn't counted: its window limits that.
            //    A round trip time that was measured while it was busy contains such a wait already
            long expectedTime1 = Math.max(effectiveRTT1, (c1.openForOthers + 1) * Math.min(c1.quickestAnswer, effectiveRTT1));
            long expectedTime2 = Math.max(effectiveRTT2, (c2.openForOthers + 1) * Math.min(c2.quickestAnswer, effectiveRTT2));
            if (expectedTime1 != expectedTime2) {
                return Long.compare(expectedTime1, expectedTime2);
            }
            
            // 3. Lower queue size wins (tie-breaker for same weighted load and expected time)
            if (c1.queueSize != c2.queueSize) {
                return Integer.compare(c1.queueSize, c2.queueSize);
            }
            
            // 4. Lower hop count wins (final tie-breaker within tier)
            if (c1.hopCount != c2.hopCount) {
                return Integer.compare(c1.hopCount, c2.hopCount);
            }
            
            // 5. Consistent ordering by address
            return c1.peer.getPeerData().getAddress().toString()
                    .compareTo(c2.peer.getPeerData().getAddress().toString());
        });
        
        Peer selectedPeer = selectedTier.get(0).peer;
        
        return selectedPeer;
    }
    
    /**
     * Helper class to track peer candidates for selection.
     */
    private static class PeerCandidate {
        final Peer peer;
        final int currentLoad;
        final int openForOthers; // Chunks of other resources that it has left to send
        final long quickestAnswer; // In ms, so with hardly any wait behind others
        final int hopCount;
        final int queueSize;
        final long roundTripTime; // Round trip time in ms (lower is better)
        
        PeerCandidate(Peer peer, int currentLoad, int openForOthers, long quickestAnswer, int hopCount, int queueSize, long roundTripTime) {
            this.peer = peer;
            this.currentLoad = currentLoad;
            this.openForOthers = openForOthers;
            this.quickestAnswer = quickestAnswer;
            this.hopCount = hopCount;
            this.queueSize = queueSize;
            this.roundTripTime = roundTripTime;
        }
    }

    /**
     * Whether this service's chunks are requested in file order (see applyRequestOrder), and its first ones from
     * more than one peer: only for what is played from the start. Also what ArbitraryDataStreamManager streams
     * without a player (with one, see its isStreamedIfPlayed). This is the one place to change it.
     */
    static boolean isFileOrderWanted(Service service) {
        return service == Service.VIDEO || service == Service.AUDIO;
    }

    /** The same for one resource: any other file that somebody plays (e.g. a song of an album in Q-Share) counts too. */
    private static boolean isFileOrderWanted(SignatureBatch batch, ArbitraryTransactionData transactionData) {
        return isFileOrderWanted(transactionData.getService())
                || ArbitraryDataStreamManager.isStreamedIfPlayed(transactionData.getService())
                && ArbitraryDataStreamManager.getInstance().isPlayed(batch.signature58);
    }

    /**
     * Puts a resource's unrequested chunks into request order, in place: the metadata, then the last
     * chunk, then the others in file order (ArbitraryDataChunkRequestOrder). The order comes from the
     * metadata file: until that is on disk only the metadata itself is left to request, for
     * METADATA_WAIT_MS at most. A single data file needs no order, so it doesn't wait, and
     * resources without metadata have nothing else. Those that aren't wanted in file order don't wait
     * either, and keep the order they have. While somebody waits to play it, only the first ones are
     * requested until the first chunk tells whether the last ones are needed as well. What players that
     * have jumped ahead need next comes before the others.
     * Hashes that aren't part of the resource are dropped from the batch.
     */
    private void applyRequestOrder(SignatureBatch batch, ArbitraryTransactionData transactionData,
                                   List<PendingChunk> unrequestedChunks, ArbitraryDataFileManager adfm) {
        byte[] metadataHash = transactionData.getMetadataHash();
        String dataHash58 = Base58.encode(transactionData.getData());
        if (metadataHash == null) {
            dropForeignHashes(batch, unrequestedChunks, dataHash58::equals, adfm);
            return;
        }
        String metadataHash58 = Base58.encode(metadataHash);
        boolean isFileOrderWanted = isFileOrderWanted(batch, transactionData);

        ArbitraryDataChunkRequestOrder order = batch.requestOrder;
        if (order == null) {
            ArbitraryDataFile metadataFile;
            try {
                metadataFile = ArbitraryDataFile.fromHash58(metadataHash58, transactionData.getSignature());
            } catch (DataException e) {
                return;
            }

            if (!metadataFile.exists()) {
                Long now = NTP.getTime();
                boolean isSlow = now != null && now - batch.firstSeenTime > getMetadataWait(batch.signature58);
                boolean isSingleFile = transactionData.getSize() <= ArbitraryDataFile.CHUNK_SIZE;
                if (isSingleFile) {
                    dropForeignHashes(batch, unrequestedChunks, hash58 -> hash58.equals(metadataHash58) || hash58.equals(dataHash58), adfm);
                }
                if (isSlow || isSingleFile || !isFileOrderWanted) {
                    // The metadata is slow to come, or the others don't need it: ask for the metadata
                    // first, but don't let the others wait for it
                    unrequestedChunks.sort(Comparator.comparing(chunk -> !metadataHash58.equals(chunk.responseInfo.getHash58())));
                    return;
                }
                // Ask for nothing but the metadata until it is on disk
                unrequestedChunks.removeIf(chunk -> !metadataHash58.equals(chunk.responseInfo.getHash58()));
                return;
            }

            try {
                ArbitraryDataTransactionMetadata metadata = new ArbitraryDataTransactionMetadata(metadataFile.getFilePath());
                metadata.read();
                List<byte[]> chunkHashes = metadata.getChunks();
                if (chunkHashes == null || chunkHashes.isEmpty()) {
                    chunkHashes = Collections.singletonList(transactionData.getData()); // A small file isn't split
                }
                order = ArbitraryDataChunkRequestOrder.fromMetadata(metadataHash58, chunkHashes);
            } catch (IOException | DataException | RuntimeException e) {
                // Probably still being written (files are saved in place): keep this tick's order, read it again next tick
                LOGGER.debug("Unable to read metadata {} for the chunk order of {}: {}", metadataHash58, batch.signature58, e.getMessage());
                return;
            }
            batch.requestOrder = order;
        }

        // The metadata is on disk: if it came another way (e.g. the metadata protocol), don't request it again
        if (batch.pendingChunks.remove(metadataHash58) != null) {
            adfm.clearChunkReceived(metadataHash58, batch.signature58);
        }
        unrequestedChunks.removeIf(chunk -> metadataHash58.equals(chunk.responseInfo.getHash58()));

        final ArbitraryDataChunkRequestOrder knownOrder = order;
        dropForeignHashes(batch, unrequestedChunks, hash58 -> knownOrder.contains(hash58) || hash58.equals(dataHash58), adfm);

        if (isFileOrderWanted) {
            int endCount = ArbitraryDataStreamManager.getInstance().getWantedEndChunkCount(batch.signature58);
            Long now = NTP.getTime();
            if (endCount >= 0) {
                order = order.withEnd(endCount)
                        .withReaders(ArbitraryDataStreamManager.getInstance().getReadChunks(batch.signature58));
                batch.requestOrder = order;
            } else if (now != null && now - batch.firstSeenTime <= PLAYER_METADATA_WAIT_MS) {
                // Somebody wants to play it, and the first chunk will tell what is needed for that: don't fill the
                // peers' queues with what isn't
                unrequestedChunks.removeIf(chunk -> !knownOrder.isSoon(chunk.responseInfo.getHash58()));
            }
            order.sort(unrequestedChunks, chunk -> chunk.responseInfo.getHash58());
        }
    }

    private static long getMetadataWait(String signature58) {
        boolean isPlayerWaiting = ArbitraryDataStreamManager.getInstance().getWantedEndChunkCount(signature58) < 0;
        return isPlayerWaiting ? PLAYER_METADATA_WAIT_MS : METADATA_WAIT_MS;
    }

    /** See ArbitraryDataStreamManager.getMaxRequestsPerPeer. Pages and pictures are small, and somebody waits for them too. */
    private static int getMaxRequestsPerPeer(SignatureBatch batch) {
        ArbitraryTransactionData transactionData = batch.transactionData;
        return transactionData != null && isFileOrderWanted(batch, transactionData)
                ? ArbitraryDataStreamManager.getInstance().getMaxRequestsPerPeer(batch.signature58) : Integer.MAX_VALUE;
    }

    /** See ArbitraryDataChunkRequestOrder.patience. */
    private static Long patience(SignatureBatch batch, ArbitraryTransactionData transactionData, String hash58) {
        if (!isFileOrderWanted(batch, transactionData)) {
            return null;
        }
        ArbitraryDataChunkRequestOrder order = batch.requestOrder;
        if (order != null) {
            return order.patience(hash58);
        }
        // Everything else waits for the metadata
        byte[] metadataHash = transactionData.getMetadataHash();
        return metadataHash != null && Base58.encode(metadataHash).equals(hash58) ? 0L : null;
    }

    /** Only files of the resource are asked for. */
    private static void dropForeignHashes(SignatureBatch batch, List<PendingChunk> unrequestedChunks,
                                          Predicate<String> isPartOfResource, ArbitraryDataFileManager adfm) {
        unrequestedChunks.removeIf(chunk -> {
            String hash58 = chunk.responseInfo.getHash58();
            if (isPartOfResource.test(hash58)) {
                return false;
            }
            batch.pendingChunks.remove(hash58);
            adfm.clearChunkReceived(hash58, batch.signature58);
            return true;
        });
    }

    /**
     * Send a batch of chunks for a signature, distributing across available peers.
     * A peer gets as many as it may have open requests. Chunks are taken in request order (see
     * applyRequestOrder), so each peer gets the front-most ones. Each is asked from one peer, but the
     * first ones of a video or audio file from two, and those soon after them from one more whenever
     * the ones that were asked keep us waiting (see ArbitraryDataChunkRequestTracker.isOverdue). A small
     * file that waits behind other resources is asked from one more too (see isBehindOthers there).
     * 
     * @param batch the signature batch to process
     * @param adfm the ArbitraryDataFileManager instance
     * @param connectedPeersSnapshot optional snapshot of handshaked peers; if null, a fresh snapshot is taken (avoids repeated snapshots when caller passes one from processAllBatches)
     */
    private void sendBatchForSignature(SignatureBatch batch, ArbitraryDataFileManager adfm, PeerList connectedPeersSnapshot) {
        // Runs that overlap would give a peer more chunks than it has room for
        synchronized (batch) {
            requestChunks(batch, adfm, connectedPeersSnapshot);
        }
    }

    private void requestChunks(SignatureBatch batch, ArbitraryDataFileManager adfm, PeerList connectedPeersSnapshot) {
        // Use cached transaction data, or fetch lazily on first use
        ArbitraryTransactionData transactionData = batch.transactionData;
        if (transactionData == null) {
            // Lazy fetch on first use (in case batch was created before we had the data)
            byte[] signature = Base58.decode(batch.signature58);
            if (signature == null) {
                LOGGER.warn("Could not decode signature {}", batch.signature58);
                return;
            }
            try (final Repository repository = RepositoryManager.getRepository()) {
                List<ArbitraryTransactionData> dataList = ArbitraryTransactionUtils.fetchTransactionDataList(
                        repository, Collections.singletonList(signature));
                if (!dataList.isEmpty()) {
                    transactionData = dataList.get(0);
                    batch.transactionData = transactionData;  // Cache it for future use
                }
            } catch (DataException e) {
                LOGGER.warn("Unable to fetch transaction data for signature {}: {}", batch.signature58, e.getMessage());
                return;
            }
            if (transactionData == null) {
                LOGGER.warn("No transaction data found for signature {}", batch.signature58);
                return;
            }
        }

        // Use caller-provided snapshot when available (e.g. from processAllBatches) to avoid repeated getImmutableHandshakedPeers() per batch
        PeerList connectedPeers = connectedPeersSnapshot != null ? connectedPeersSnapshot : NetworkData.getInstance().getImmutableHandshakedPeers();

        // Get all unrequested chunks
        List<PendingChunk> unrequestedChunks = batch.pendingChunks.values().stream()
                .filter(chunk -> !adfm.arbitraryDataFileRequests.containsKey(chunk.responseInfo.getHash58()))
                .collect(Collectors.toCollection(ArrayList::new));

        // Ask for the metadata first. A video or audio file waits a little for it, and is asked for in file order
        applyRequestOrder(batch, transactionData, unrequestedChunks, adfm);

        Long now = NTP.getTime();
        if (now == null) {
            return;
        }

        final ArbitraryTransactionData transaction = transactionData;

        // What a player needs to start goes out before all else, to two peers. Not again and again,
        // though, if nobody can deliver it: then the rest of the file still comes in
        List<PendingChunk> firstChunks = unrequestedChunks.stream()
                .filter(chunk -> !chunk.isAskedInVain && Long.valueOf(0L).equals(patience(batch, transaction, chunk.responseInfo.getHash58())))
                .collect(Collectors.toList());
        unrequestedChunks.removeAll(firstChunks);
        sendRequests(batch, adfm, transactionData,
                assignChunks(batch, adfm, connectedPeers, firstChunks, Collections.emptySet(), now), Collections.emptySet(), now);

        // Then the rest in order, those that another peer should be asked for too in between
        Set<PendingChunk> overdueChunks = getOverdueChunks(batch, adfm, transactionData, now);
        List<PendingChunk> nextChunks = new ArrayList<>(overdueChunks);
        nextChunks.addAll(unrequestedChunks);
        ArbitraryDataChunkRequestOrder order = batch.requestOrder;
        if (order != null && isFileOrderWanted(batch, transactionData)) {
            order.sort(nextChunks, chunk -> chunk.responseInfo.getHash58());
        }
        sendRequests(batch, adfm, transactionData,
                assignChunks(batch, adfm, connectedPeers, nextChunks, overdueChunks, now), overdueChunks, now);

        Map<Peer, List<PendingChunk>> takenOverChunks = assignChunksToTakeOver(batch, adfm, connectedPeers, now);
        sendRequests(batch, adfm, transactionData, takenOverChunks,
                takenOverChunks.values().stream().flatMap(List::stream).collect(Collectors.toSet()), now);
    }

    /** The chunks that we asked for, but that one more peer should be asked for too. */
    private static Set<PendingChunk> getOverdueChunks(SignatureBatch batch, ArbitraryDataFileManager adfm,
                                                       ArbitraryTransactionData transactionData, long now) {
        boolean isSmallFile = transactionData.getSize() <= ArbitraryDataFile.CHUNK_SIZE;
        return batch.pendingChunks.values().stream()
                .filter(chunk -> {
                    String hash58 = chunk.responseInfo.getHash58();
                    Long patience = patience(batch, transactionData, hash58);
                    return patience != null ? adfm.getChunkRequests().isOverdue(hash58, patience, now)
                            : isSmallFile && adfm.getChunkRequests().isBehindOthers(hash58, SMALL_FILE_WAIT_MS, now);
                })
                .collect(Collectors.toSet());
    }

    /**
     * A reader searches again only after 25 to 30 s. If nobody we know can deliver what a player needs
     * soon, that is too late: search once the replies to the last search are in, then less often.
     *
     * @return whether the download is stuck and we may still search for it
     */
    private boolean searchAgainIfStuck(SignatureBatch batch, ArbitraryDataFileManager adfm, PeerList connectedPeers, long now) {
        ArbitraryTransactionData transactionData = batch.transactionData;
        if (transactionData == null || !isFileOrderWanted(batch, transactionData) || transactionData.getMetadataHash() == null
                || batch.earlySearches >= MAX_EARLY_SEARCHES || adfm.isSignatureRecentlyCompleted(batch.signature58)
                || isOnDisk(Base58.encode(transactionData.getData()), transactionData.getSignature())) {
            return false;
        }

        // Until the metadata is there, it is what we need
        ArbitraryDataChunkRequestOrder order = batch.requestOrder;
        List<String> soon = order != null ? order.getSoon()
                : Collections.singletonList(Base58.encode(transactionData.getMetadataHash()));
        boolean isStuck = soon.stream().anyMatch(hash58 -> {
            PendingChunk chunk = batch.pendingChunks.get(hash58);
            if (chunk == null) {
                return !isOnDisk(hash58, transactionData.getSignature()); // Nobody offered it
            }
            Set<String> triedPeers = adfm.getTriedPeersForChunk(batch.signature58, hash58);
            boolean isSomebodyLeft = chunk.getAvailablePeers(connectedPeers).stream()
                    .map(peer -> peer.getPeerData().getAddress().toString())
                    .anyMatch(peerAddress -> !triedPeers.contains(peerAddress)
                            && !adfm.getChunkRequests().isSilent(batch.signature58, peerAddress, now));
            return !isSomebodyLeft && !adfm.getChunkRequests().isOnItsWay(hash58, STUCK_MS, now);
        });
        if (!isStuck) {
            return false;
        }

        synchronized (batch) {
            if (signatureBatches.get(batch.signature58) != batch) {
                return false; // Cancelled just now: a search would bring it back
            }
            long pause = batch.earlySearches == 0 ? SEARCH_REPLIES_MS : 2 * SEARCH_REPLIES_MS;
            if (ArbitraryDataFileListManager.getInstance().searchEarly(transactionData, pause)) {
                batch.earlySearches++;
                LOGGER.debug("Nobody can deliver the next chunks of {}, searching again", batch.signature58);
            }
        }
        return true;
    }

    /**
     * Distributes the chunks to the peers that have room, in this order.
     *
     * @param requestedChunks those of them that at least one peer was asked for already, and now one more
     */
    private Map<Peer, List<PendingChunk>> assignChunks(SignatureBatch batch, ArbitraryDataFileManager adfm, PeerList connectedPeers,
                                                       List<PendingChunk> chunks, Set<PendingChunk> requestedChunks, long now) {
        Map<Peer, List<PendingChunk>> chunksByPeer = new HashMap<>();
        if (chunks.isEmpty()) {
            return chunksByPeer;
        }

        // Create immutable snapshots once per chunk to avoid repeated allocations
        // This prevents massive allocation pressure from getAvailablePeers() being called in loops
        // Resolve Peer objects on-demand from connectedPeers (filters out disconnected peers)
        Map<PendingChunk, List<Peer>> peerSnapshots = new HashMap<>();
        for (PendingChunk chunk : chunks) {
            peerSnapshots.put(chunk, Collections.unmodifiableList(chunk.getAvailablePeers(connectedPeers)));
        }

        LOGGER.trace("Processing {} chunks for signature {}", chunks.size(), batch.signature58);

        // Get unique list of available connected peers
        // Use Map keyed by PeerData for consistent deduplication (Peer.equals/hashCode may be inconsistent)
        Map<PeerData, Peer> availablePeersMap = new HashMap<>();
        for (PendingChunk chunk : chunks) {
            for (Peer peer : peerSnapshots.get(chunk)) {
                // Verify peer is still connected
                Peer connectedPeer = connectedPeers.get(peer.getPeerData());
                if (connectedPeer != null) {
                    // Use PeerData as key for consistent deduplication
                    availablePeersMap.put(connectedPeer.getPeerData(), connectedPeer);
                    LOGGER.trace("Peer {} is connected for signature {}", connectedPeer, batch.signature58);
                } else {
                    LOGGER.trace("Peer {} is NOT connected (skipping) for signature {}", peer, batch.signature58);
                }
            }
        }

        if (availablePeersMap.isEmpty()) {
            LOGGER.trace("No connected peers available for signature {}", batch.signature58);
            return chunksByPeer;
        }

        // Sort peers for consistent ordering across batches
        List<Peer> availablePeersList = new ArrayList<>(availablePeersMap.values());
        availablePeersList.sort((p1, p2) -> 
            p1.getPeerData().getAddress().toString().compareTo(p2.getPeerData().getAddress().toString())
        );

        // Distribute chunks across peers
        Map<Peer, Integer> roomByPeer = new HashMap<>();
        int room = 0;
        List<String> peerAddresses = availablePeersList.stream()
                .map(peer -> peer.getPeerData().getAddress().toString())
                .collect(Collectors.toList());
        if (ArbitraryDataStreamManager.getInstance().isAwaited(batch.signature58)) {
            adfm.getChunkRequests().startQuickly(batch.signature58, peerAddresses);
        }
        Map<String, Integer> roomByAddress = adfm.getChunkRequests().getRooms(batch.signature58, peerAddresses, getMaxRequestsPerPeer(batch));
        for (Peer peer : availablePeersList) {
            int peerRoom = roomByAddress.get(peer.getPeerData().getAddress().toString());
            roomByPeer.put(peer, peerRoom);
            room += peerRoom;
        }

        Map<String, Integer> openForOthers = adfm.getChunkRequests().countRequestsForOthers(batch.signature58);

        // A peer that didn't answer lately would hardly be quicker than the one that was asked before. Nor
        // one that is busy with other resources: they all share its queue, and with many downloads at a
        // time asking twice would only slow them all down
        Set<String> noSecondChoice = new HashSet<>();
        if (!requestedChunks.isEmpty()) {
            noSecondChoice.addAll(adfm.getChunkRequests().getPeersBusyWithOthers(batch.signature58));
            roomByAddress.keySet().stream()
                    .filter(peerAddress -> adfm.getChunkRequests().isSilent(batch.signature58, peerAddress, now))
                    .forEach(noSecondChoice::add);
        }

        // Chunks that were asked for in vain get every other request at most: if nobody can deliver
        // them, the rest of the file still comes in
        Queue<PendingChunk> newChunks = new ArrayDeque<>();
        Queue<PendingChunk> repeatedChunks = new ArrayDeque<>();
        for (PendingChunk chunk : chunks) {
            if (!requestedChunks.contains(chunk)) {
                allowAskingAgain(chunk, batch.signature58, peerSnapshots.get(chunk), adfm);
            }
            (chunk.isAskedInVain ? repeatedChunks : newChunks).add(chunk);
        }
        while (room > 0 && (!newChunks.isEmpty() || !repeatedChunks.isEmpty())) {
            boolean isRepeat = newChunks.isEmpty() || (batch.isRepeatNext && !repeatedChunks.isEmpty());
            PendingChunk chunk = isRepeat ? repeatedChunks.remove() : newChunks.remove();
            Peer selectedPeer = selectPeerWithLoadBalancing(
                chunk,
                peerSnapshots,
                availablePeersMap,
                chunksByPeer,
                batch.signature58,
                adfm,
                now,
                roomByPeer,
                openForOthers,
                requestedChunks.contains(chunk) ? noSecondChoice : Collections.emptySet()
            );

            // Without a peer it stays in the batch, until one has room or another one offers it
            if (selectedPeer != null) {
                chunksByPeer.computeIfAbsent(selectedPeer, k -> new ArrayList<>()).add(chunk);
                room--;
                // It's not the turn of a peer that has none of the repeated chunks
                if (isRepeat || repeatedChunks.stream().anyMatch(repeated -> peerSnapshots.get(repeated).contains(selectedPeer))) {
                    batch.isRepeatNext = !isRepeat;
                }
            }
        }
        return chunksByPeer;
    }

    /**
     * Mostly near the end of a download, a slow or dead peer could keep chunks waiting while faster
     * ones have nothing left to do. So those are asked too, at most one of them for each request.
     */
    private Map<Peer, List<PendingChunk>> assignChunksToTakeOver(SignatureBatch batch, ArbitraryDataFileManager adfm,
                                                                 PeerList connectedPeers, long now) {
        Map<Peer, List<PendingChunk>> chunksByPeer = new HashMap<>();
        Set<String> idlePeers = adfm.getChunkRequests().getIdlePeers(batch.signature58, now);
        if (idlePeers.isEmpty()) {
            return chunksByPeer;
        }

        List<PendingChunk> openChunks = batch.pendingChunks.values().stream()
                .filter(chunk -> adfm.getChunkRequests().isRequested(chunk.responseInfo.getHash58()))
                .collect(Collectors.toCollection(ArrayList::new));
        ArbitraryDataChunkRequestOrder order = batch.requestOrder;
        if (order != null) {
            order.sort(openChunks, chunk -> chunk.responseInfo.getHash58());
        }

        Map<String, Integer> roomByAddress = adfm.getChunkRequests().getRooms(batch.signature58, idlePeers, getMaxRequestsPerPeer(batch));
        for (PendingChunk chunk : openChunks) {
            String hash58 = chunk.responseInfo.getHash58();
            Set<String> triedPeers = adfm.getTriedPeersForChunk(batch.signature58, hash58);
            for (Peer peer : chunk.getAvailablePeers(connectedPeers)) {
                String peerAddress = peer.getPeerData().getAddress().toString();
                if (idlePeers.contains(peerAddress) && !triedPeers.contains(peerAddress)
                        && !adfm.isSignaturePeerInCooldown(batch.signature58, peerAddress)
                        && adfm.getChunkRequests().canTakeOver(hash58, batch.signature58, peerAddress, now)) {
                    List<PendingChunk> assigned = chunksByPeer.computeIfAbsent(peer, k -> new ArrayList<>());
                    assigned.add(chunk);
                    if (assigned.size() >= roomByAddress.get(peerAddress)) {
                        idlePeers.remove(peerAddress);
                    }
                    break;
                }
            }
        }
        return chunksByPeer;
    }

    /** @param requestedChunks those of them that at least one peer was asked for already, and now one more */
    private void sendRequests(SignatureBatch batch, ArbitraryDataFileManager adfm, ArbitraryTransactionData transactionData,
                              Map<Peer, List<PendingChunk>> chunksByPeer, Set<PendingChunk> requestedChunks, long now) {
        int totalSent = 0;
        
        // Maximum time we want to queue for each peer (in milliseconds)
        // Prevents overwhelming slow peers with too many pending chunks
        final long MAX_QUEUE_DRAIN_TIME_MS = 120_000L; // 2 minutes of queued work

        // Send each peer its assigned chunks
        for (Map.Entry<Peer, List<PendingChunk>> peerEntry : chunksByPeer.entrySet()) {
            Peer peer = peerEntry.getKey();
            
            // Get RTT for time-based load calculation
            // RTT represents round-trip time per chunk in milliseconds
            Long rtt = peer.getDownloadSpeedTracker().getLatestRoundTripTime();
            long effectiveRTT = (rtt != null && rtt > 0) ? rtt : 5000L; // Default 5s if no data yet
            
            // Check peer's queue capacity using RTT-aware calculation
            // Need to check both PeerSendManager queue and Peer sendQueue since messages flow:
            // Batching → PeerSendManager.queue → Peer.sendQueue → network
            PeerSendManager sendManager = PeerSendManagement.getInstance().getOrCreateSendManager(peer, true);
            int sendManagerQueueSize = sendManager.getQueueMessageSize();
            int peerSendQueueSize = peer.getSendQueueSize();
            int peerSendQueueCapacity = peer.getSendQueueCapacity();
            
            // Total pending messages = messages in PeerSendManager + messages in Peer.sendQueue
            int totalPendingMessages = sendManagerQueueSize + peerSendQueueSize;
            
            // Calculate time-to-drain: how long will current queue take to complete?
            // This is more meaningful than just counting messages
            long queueDrainTimeMs = totalPendingMessages * effectiveRTT;
            
            // Skip peer if queue will take too long to drain (peer is genuinely busy)
            if (queueDrainTimeMs >= MAX_QUEUE_DRAIN_TIME_MS) {
                LOGGER.debug("REQUESTER QUEUE BUSY: peer={}, queue={}, RTT={}ms, drainTime={}s, SKIPPING", 
                    peer, totalPendingMessages, effectiveRTT, queueDrainTimeMs / 1000);
                continue; // Skip this peer, try again next batch
            }
            
            // Calculate how many chunks we can safely add without exceeding drain time threshold
            // This ensures we don't queue more than MAX_QUEUE_DRAIN_TIME_MS worth of work
            long remainingTimeMs = MAX_QUEUE_DRAIN_TIME_MS - queueDrainTimeMs;
            int maxSafeChunks = (int) (remainingTimeMs / effectiveRTT);
            
            // Also respect physical queue capacity as a hard limit
            int maxQueueSize = (int) (peerSendQueueCapacity * 0.8); // 80% safety margin
            int availableQueueSpace = maxQueueSize - totalPendingMessages;
            
            if (availableQueueSpace <= 0) {
                LOGGER.debug("REQUESTER QUEUE FULL: peer={}, PeerSendMgr={}, Peer.sendQueue={}/{}, total={}, capacity={}, SKIPPING", 
                    peer, sendManagerQueueSize, peerSendQueueSize, peerSendQueueCapacity, 
                    totalPendingMessages, peerSendQueueCapacity);
                continue; // Physical queue is full
            }

            // Take minimum of: time-based limit, physical space
            // Minimum of 1 chunk ensures even slow peers can make progress without blocking downloads
            int maxChunksForThisPeer = Math.max(1, Math.min(maxSafeChunks, availableQueueSpace));
            
            LOGGER.trace("REQUESTER QUEUE STATUS: peer={}, PeerSendMgr={}, Peer.sendQueue={}/{}, queue={}, RTT={}ms, drainTime={}s, sendingChunks={}", 
                peer, sendManagerQueueSize, peerSendQueueSize, peerSendQueueCapacity, 
                totalPendingMessages, effectiveRTT, queueDrainTimeMs / 1000, maxChunksForThisPeer);
            
            List<PendingChunk> chunksForThisPeer = peerEntry.getValue().stream()
                    .limit(maxChunksForThisPeer)
                    .collect(Collectors.toList());

            int sentToThisPeer = 0;
            for (PendingChunk chunk : chunksForThisPeer) {
                // Re-check queue space before each message (in case it changed)
                PeerSendManager currentSendManager = PeerSendManagement.getInstance().getOrCreateSendManager(peer, true);
                int currentSendManagerQueueSize = currentSendManager.getQueueMessageSize();
                int currentPeerSendQueueSize = peer.getSendQueueSize();
                int currentTotalPending = currentSendManagerQueueSize + currentPeerSendQueueSize;
                
                // Check both time-based and physical capacity
                long currentDrainTime = currentTotalPending * effectiveRTT;
                int currentMaxQueueSize = (int) (peerSendQueueCapacity * 0.8);
                
                if (currentDrainTime >= MAX_QUEUE_DRAIN_TIME_MS || currentTotalPending >= currentMaxQueueSize) {
                    LOGGER.trace("Peer {} queues reached limit (queue: {}, drainTime: {}s, physical: {}/{}), stopping batch send for signature {}", 
                        peer, currentTotalPending, currentDrainTime / 1000, currentTotalPending, currentMaxQueueSize, batch.signature58);
                    break; // Stop sending to this peer
                }
                
                String fileHash = chunk.responseInfo.getHash58();
                
                byte[] fileHashBytes = Base58.decode(fileHash);
                if (fileHashBytes == null) {
                    LOGGER.warn("Could not decode hash {}", fileHash);
                    continue;
                }

                // It may have reached the disk another way (e.g. from the relay cache)
                if (isOnDisk(fileHash, transactionData.getSignature())) {
                    batch.pendingChunks.remove(fileHash);
                    adfm.clearChunkReceived(fileHash, batch.signature58);
                    continue;
                }

                // Atomically mark as requesting - only proceed if we win the race
                // This prevents duplicate requests when multiple threads process the same chunk
                // One that another peer is asked for is marked already, unless it arrived or was given up just now
                boolean isMarked = requestedChunks.contains(chunk)
                        ? adfm.arbitraryDataFileRequests.replace(fileHash, now) != null
                        : adfm.arbitraryDataFileRequests.putIfAbsent(fileHash, now) == null;
                if (!isMarked) {
                    // Another thread already marked this as requesting - skip (chunk stays in pending for retry if that request times out)
                    continue;
                }
                
                // Separately add to guard map for delayed validation (separate concern)
                adfm.addGuardTracking(fileHash);
                String peerAddress = peer.getPeerData().getAddress().toString();
                int messageId = newMessageId();
                adfm.recordChunkRequested(fileHash, batch.signature58, peerAddress, messageId, now);

                try {
                    GetArbitraryDataFileMessage message = new GetArbitraryDataFileMessage(
                            transactionData.getSignature(), fileHashBytes);
                    message.setId(messageId);
                    
                    // Record that we're assigning work to this peer
                    // This helps RTT reset work correctly - even if in-flight requests are slow,
                    // the peer can recover after 10s of no new assignments
                    peer.getDownloadSpeedTracker().recordChunkAssigned();
                    
                    // Pass fileHash for tracking in PeerSendManager pipeline
                    PeerSendManagement.getInstance().getOrCreateSendManager(peer, true).queueMessage(message, fileHash);
                    
                    sentToThisPeer++;
                    totalSent++;
                    // Chunk stays in pendingChunks until we receive it (onChunkReceived) or cleanup expires the request
                } catch (MessageException e) {
                    LOGGER.error("Failed to create or queue message for hash {}: {}", fileHash, e.getMessage());
                    adfm.forgetChunkRequest(fileHash, peerAddress);
                    // Chunk stays in pendingChunks so we can retry from another peer
                }
            }

            
        }

       
    }

    /** A peer that doesn't have the file repeats the id of our request in its answer. */
    private static int newMessageId() {
        return ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
    }

    /**
     * Once all connected peers that have a chunk were asked for it in vain, they may be asked again.
     * Not a relay: it can pass a chunk on only once per offer. Nor for a chunk that can't be saved.
     */
    private static void allowAskingAgain(PendingChunk chunk, String signature58, List<Peer> connectedPeers, ArbitraryDataFileManager adfm) {
        String hash58 = chunk.responseInfo.getHash58();
        Set<String> triedPeers = adfm.getTriedPeersForChunk(signature58, hash58);
        if (triedPeers.isEmpty() || chunk.isUnsaved) {
            return;
        }
        if (connectedPeers.stream().allMatch(peer -> triedPeers.contains(peer.getPeerData().getAddress().toString()))) {
            chunk.isAskedInVain = true;
            connectedPeers.stream()
                    .filter(peer -> !chunk.isRelay(peer))
                    .forEach(peer -> adfm.clearTriedPeerForChunk(signature58, hash58, peer.getPeerData().getAddress().toString()));
        }
    }

    private static boolean isOnDisk(String hash58, byte[] signature) {
        try {
            return ArbitraryDataFile.fromHash58(hash58, signature).exists();
        } catch (DataException e) {
            return false;
        }
    }

}
