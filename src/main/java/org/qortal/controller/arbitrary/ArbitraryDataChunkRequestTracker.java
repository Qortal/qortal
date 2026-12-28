package org.qortal.controller.arbitrary;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Keeps track of the chunks we asked our peers for: how many more each peer may be asked for, and
 * which requests won't be answered any more.
 * <p>
 * A peer answers one request after the other, often less than one a second. What we ask beyond that
 * waits at the peer, and a chunk we ask for again goes to the end of that queue. So each peer has a
 * window per resource, the number of requests it may have open. It grows as long as the answers come
 * quickly, compared with the peer's quickest one, and shrinks when requests start to wait.
 * <p>
 * All times are in milliseconds, from the same clock. Peers are identified by their address.
 */
public class ArbitraryDataChunkRequestTracker {

    private static final int INITIAL_WINDOW = 4;
    private static final int MIN_WINDOW = 2;
    private static final int MAX_WINDOW = 40;
    /**
     * From here on the window grows only if a chunk took less than twice as long as the peer's quickest
     * one, so if it hardly waited: some peers drop what we ask for once 4 MiB (8 chunks) are queued.
     */
    private static final int LARGE_WINDOW = 8;

    /** The window grows if a chunk took less than this much longer than the peer's quickest one... */
    private static final long SHORT_WAIT_MS = 3_000L;
    /** ...and shrinks if it took more than this much longer. See resizeWindow for peers that answer late. */
    private static final long LONG_WAIT_MS = 6_000L;
    /** The window doesn't grow if a chunk took this long, whatever the quickest one took. */
    private static final long MAX_GROWTH_WAIT_MS = 40_000L;

    /** A peer that sent nothing for this long, plus its quickest answer, lost our requests. See Request.lastSign. */
    private static final long QUIET_PEER_MS = 12_000L;
    private static final long MAX_QUIET_PEER_MS = 60_000L;
    /** So did one that answered the resource's later requests, if this one is older than this plus its quickest answer. */
    private static final long SKIPPED_REQUEST_MS = 4_000L;
    /** Requests sent within this time may be answered in any order. */
    private static final long SAME_TIME_MS = 1_000L;
    /** No request is waited for longer than this plus the peer's quickest answer. */
    private static final long MAX_REQUEST_AGE_MS = 60_000L;

    /** How long other peers are preferred to one that didn't answer. */
    private static final long SILENT_PEER_MS = 60_000L;

    /** A peer with at most this many open requests, for all resources, has time for more. */
    private static final int FEW_REQUESTS = 3;

    /** So many peers may be asked for the same chunk at a time, if it is needed soon and none of them sends anything. */
    private static final int MAX_REQUESTS_PER_CHUNK = 4;

    /** Open requests by chunk hash, then peer. */
    private final Map<String, Map<String, Request>> openRequests = new HashMap<>();
    /** The same, for chunks that another peer sent first: we don't wait for these, but the peer is still busy with them. */
    private final Map<String, Map<String, Request>> overtakenRequests = new HashMap<>();
    /** By signature, then peer. */
    private final Map<String, Map<String, PeerWindow>> windowsBySignature = new HashMap<>();

    private static class Request {
        final String signature58;
        final String peerAddress;
        final int messageId;
        final long time;
        /** When the peer last sent something that tells it is still on its way to this request. */
        long lastSign;

        Request(String signature58, String peerAddress, int messageId, long time) {
            this.signature58 = signature58;
            this.peerAddress = peerAddress;
            this.messageId = messageId;
            this.time = time;
            this.lastSign = time;
        }
    }

    private static class FirstRequest {
        final long time;
        boolean isRepeated = false;

        FirstRequest(long time) {
            this.time = time;
        }
    }

    private static class PeerWindow {
        int size = INITIAL_WINDOW;
        long quickestAnswer = Long.MAX_VALUE;
        long lastDelivery = 0L;
        /** When the latest of the answered requests was sent. */
        long latestAnswered = 0L;
        long silentUntil = 0L;
        /** When we first asked for each chunk that didn't come yet: a late answer is to that request. */
        final Map<String, FirstRequest> firstRequests = new HashMap<>();
    }

    /** @param messageId the id of the request's message, which a "file unknown" reply repeats */
    public synchronized void onRequested(String hash58, String signature58, String peerAddress, int messageId, long now) {
        openRequests.computeIfAbsent(hash58, k -> new HashMap<>())
                .put(peerAddress, new Request(signature58, peerAddress, messageId, now));
        PeerWindow window = windowsBySignature.computeIfAbsent(signature58, k -> new HashMap<>())
                .computeIfAbsent(peerAddress, k -> new PeerWindow());
        FirstRequest firstRequest = window.firstRequests.putIfAbsent(hash58, new FirstRequest(now));
        if (firstRequest != null) {
            firstRequest.isRepeated = true;
        }
    }

    /**
     * A chunk arrived, so nobody else is waited for. It only counts for this peer if we asked it for that chunk.
     *
     * @param isFullChunk false for the metadata and other small files, which say nothing about the peer's speed
     */
    public synchronized void onReceived(String hash58, String signature58, String peerAddress, boolean isFullChunk, long now) {
        Map<String, Request> requests = openRequests.remove(hash58);
        if (requests != null) {
            overtakenRequests.computeIfAbsent(hash58, k -> new HashMap<>()).putAll(requests);
        }
        remove(overtakenRequests, hash58, peerAddress);

        PeerWindow window = getWindow(signature58, peerAddress);
        FirstRequest firstRequest = window != null ? window.firstRequests.remove(hash58) : null;
        if (firstRequest == null) {
            return;
        }

        if (isFullChunk) {
            resizeWindow(window, now - firstRequest.time, firstRequest.isRepeated);
        }
        window.lastDelivery = now;
        window.latestAnswered = Math.max(window.latestAnswered, firstRequest.time);
        window.silentUntil = 0L;

        // All resources share the peer's queue. But an answer to a later request says nothing about ours:
        // a relay sends what it has itself at once, and may have lost what it had to fetch
        allRequests().forEach(request -> {
            if (request.peerAddress.equals(peerAddress) && firstRequest.time <= request.time + SAME_TIME_MS) {
                request.lastSign = now;
            }
        });
    }

    /**
     * The peer answered that it doesn't have the chunk, so we needn't wait for it.
     *
     * @return the chunk's hash, or null if we don't wait for such an answer
     */
    public synchronized String onUnknown(int messageId, String peerAddress) {
        String hash58 = findRequest(overtakenRequests, messageId, peerAddress);
        if (hash58 != null) {
            forget(overtakenRequests, hash58, peerAddress);
            return null;
        }

        hash58 = findRequest(openRequests, messageId, peerAddress);
        if (hash58 != null) {
            forget(openRequests, hash58, peerAddress);
        }
        return hash58;
    }

    /**
     * A peer offers a chunk that it has itself. If we asked it for the chunk and nothing came for a while, the
     * answer got lost on the way, so we needn't wait for it: a peer's messages arrive in the order it sent them.
     * But its offer may overtake chunks that it didn't get to yet, so how long a while is depends on its own pace.
     *
     * @param wasRelay    whether it offered the chunk only as a relay before. If it didn't answer then, that says
     *                    nothing about what it has itself
     * @param isForwarded whether the offer came through another peer, so maybe before what the peer sent us earlier
     * @return whether no peer is asked for the chunk any more
     */
    public synchronized boolean onOffered(String hash58, String signature58, String peerAddress, boolean wasRelay,
                                          boolean isForwarded, long now) {
        PeerWindow window = getWindow(signature58, peerAddress);
        if (wasRelay && window != null && now < window.silentUntil) {
            window.silentUntil = 0L;
            window.size = INITIAL_WINDOW;
        }

        Request request = getRequest(hash58, peerAddress);
        if (request == null ? !wasRelay : isOnItsWay(request, SHORT_WAIT_MS, now) || !wasRelay && !isLate(request, window, now)) {
            return false;
        }
        remove(openRequests, hash58, peerAddress);
        if (window != null && !isForwarded) {
            // Also if we gave up the request before: from now on, an answer is to the next request
            window.firstRequests.remove(hash58);
        }
        return request != null && !isRequested(hash58);
    }

    /** Whether the peer sent nothing for twice as long as it takes for a chunk. We can't tell before it sent one. */
    private static boolean isLate(Request request, PeerWindow window, long now) {
        return window != null && window.quickestAnswer != Long.MAX_VALUE
                && now - request.lastSign >= 2 * window.quickestAnswer;
    }

    private static String findRequest(Map<String, Map<String, Request>> requestsByHash58, int messageId, String peerAddress) {
        for (Map.Entry<String, Map<String, Request>> chunk : requestsByHash58.entrySet()) {
            Request request = chunk.getValue().get(peerAddress);
            if (request != null && request.messageId == messageId) {
                return chunk.getKey();
            }
        }
        return null;
    }

    private static void resizeWindow(PeerWindow window, long wait, boolean isRepeated) {
        // After a repeated request we can't tell which one was answered
        long quickestAnswer = isRepeated ? Math.min(wait, QUIET_PEER_MS) : wait;
        window.quickestAnswer = Math.min(window.quickestAnswer, quickestAnswer);

        // A relay that fetches the chunks from far away answers late, but many at a time, and its
        // answers vary by more than a few seconds: what counts as a long wait depends on the peer
        long extraWait = wait - window.quickestAnswer;
        long shortWait = window.size < LARGE_WINDOW ? Math.max(SHORT_WAIT_MS, window.quickestAnswer) : window.quickestAnswer;
        if (extraWait < shortWait && wait < MAX_GROWTH_WAIT_MS) {
            window.size = Math.min(window.size + 1, MAX_WINDOW);
        } else if (extraWait > Math.max(LONG_WAIT_MS, 2 * window.quickestAnswer)) {
            window.size = Math.max(window.size - 1, MIN_WINDOW);
        }
    }

    /** The chunk isn't needed any more. */
    public synchronized void forget(String hash58) {
        Map<String, Request> requests = openRequests.get(hash58);
        if (requests != null) {
            new ArrayList<>(requests.keySet()).forEach(peerAddress -> forget(hash58, peerAddress));
        }
    }

    /** The request to this peer couldn't be sent. */
    public synchronized void forget(String hash58, String peerAddress) {
        forget(openRequests, hash58, peerAddress);
    }

    private void forget(Map<String, Map<String, Request>> requestsByHash58, String hash58, String peerAddress) {
        Request request = remove(requestsByHash58, hash58, peerAddress);
        PeerWindow window = request != null ? getWindow(request.signature58, peerAddress) : null;
        if (window != null) {
            window.firstRequests.remove(hash58);
        }
    }

    public synchronized void forgetResource(String signature58) {
        windowsBySignature.remove(signature58);
        overtakenRequests.values().removeIf(requests ->
                requests.values().stream().anyMatch(request -> request.signature58.equals(signature58)));
    }

    /**
     * Forgets the requests a peer had open when its connection was lost.
     *
     * @return the hashes of these chunks, but for those that another peer was asked for too
     */
    public synchronized List<String> onDisconnected(String peerAddress) {
        for (Map<String, PeerWindow> windows : windowsBySignature.values()) {
            PeerWindow window = windows.get(peerAddress);
            if (window != null) {
                window.firstRequests.clear();
            }
        }

        removeRequests(overtakenRequests, request -> request.peerAddress.equals(peerAddress));
        return removeRequests(openRequests, request -> request.peerAddress.equals(peerAddress));
    }

    /**
     * Forgets the requests that won't be answered any more. A peer that sent none of the resource's
     * chunks since such a request gets a window of one, and counts as silent for a while.
     *
     * @return the hashes of the chunks that no peer is asked for any more
     */
    public synchronized List<String> removeLostRequests(long now) {
        removeRequests(overtakenRequests, request -> isGivenUp(request, now));
        return removeRequests(openRequests, request -> isGivenUp(request, now));
    }

    private boolean isGivenUp(Request request, long now) {
        PeerWindow window = getWindow(request.signature58, request.peerAddress);
        if (!isLost(request, window, now)) {
            return false;
        }
        if (window != null && window.lastDelivery < request.time) {
            window.size = 1;
            window.silentUntil = now + SILENT_PEER_MS;
        }
        return true;
    }

    /** @return the hashes of the chunks that have no request left */
    private static List<String> removeRequests(Map<String, Map<String, Request>> requestsByHash58, Predicate<Request> condition) {
        List<String> hashes58 = new ArrayList<>();
        requestsByHash58.forEach((hash58, requests) -> {
            requests.values().removeIf(condition);
            if (requests.isEmpty()) {
                hashes58.add(hash58);
            }
        });
        hashes58.forEach(requestsByHash58::remove);
        return hashes58;
    }

    private boolean isLost(Request request, PeerWindow window, long now) {
        long quickestAnswer = window != null && window.quickestAnswer != Long.MAX_VALUE ? window.quickestAnswer : 0L;
        long age = now - request.time;
        if (age > MAX_REQUEST_AGE_MS + quickestAnswer) {
            return true;
        }

        // Only the same resource's answers show that (see onReceived)
        if (window != null && window.latestAnswered >= request.time + SAME_TIME_MS
                && age > SKIPPED_REQUEST_MS + quickestAnswer) {
            return true;
        }

        return now - request.lastSign > Math.min(QUIET_PEER_MS + quickestAnswer, MAX_QUIET_PEER_MS);
    }

    public synchronized boolean isRequested(String hash58, String peerAddress) {
        return getRequest(hash58, peerAddress) != null;
    }

    /** Whether any peer is asked for this chunk now. */
    public synchronized boolean isRequested(String hash58) {
        return openRequests.containsKey(hash58);
    }

    /** When we asked this peer for the chunk, or null if that request isn't open. */
    public synchronized Long getRequestTime(String hash58, String peerAddress) {
        Request request = getRequest(hash58, peerAddress);
        return request != null ? request.time : null;
    }

    /** How long the peer took for its quickest chunk of any download that goes on. Long.MAX_VALUE if it sent none. */
    public synchronized long getQuickestAnswer(String peerAddress) {
        return windowsBySignature.values().stream()
                .map(windows -> windows.get(peerAddress))
                .filter(Objects::nonNull)
                .mapToLong(window -> window.quickestAnswer)
                .min().orElse(Long.MAX_VALUE);
    }

    /** How many more chunks of this resource the peer may be asked for now. */
    public synchronized int getRoom(String signature58, String peerAddress) {
        return getRooms(signature58, Collections.singleton(peerAddress), Integer.MAX_VALUE).get(peerAddress);
    }

    /**
     * The same for each of these peers.
     *
     * @param maxRequests a peer may have so many open requests for this resource, if its window isn't smaller
     */
    public synchronized Map<String, Integer> getRooms(String signature58, Collection<String> peerAddresses, int maxRequests) {
        Map<String, Integer> rooms = new HashMap<>();
        for (String peerAddress : peerAddresses) {
            PeerWindow window = getWindow(signature58, peerAddress);
            rooms.put(peerAddress, Math.min(window != null ? window.size : INITIAL_WINDOW, maxRequests));
        }
        allRequests()
                .filter(request -> request.signature58.equals(signature58))
                .forEach(request -> rooms.computeIfPresent(request.peerAddress, (k, room) -> Math.max(0, room - 1)));
        return rooms;
    }

    /**
     * A player waits for this resource: these peers may be asked for more chunks at first, so that one that takes seconds
     * for each answer sends what the player needs in fewer rounds. What a peer has left to send of others counts, as some
     * peers drop what is too much (see LARGE_WINDOW). Once a peer sent a chunk, its window changes as always.
     */
    public synchronized void startQuickly(String signature58, Collection<String> peerAddresses) {
        Map<String, Integer> othersByPeer = this.countRequestsForOthers(signature58);
        Map<String, PeerWindow> windows = windowsBySignature.computeIfAbsent(signature58, k -> new HashMap<>());
        for (String peerAddress : peerAddresses) {
            PeerWindow window = windows.computeIfAbsent(peerAddress, k -> new PeerWindow());
            if (window.quickestAnswer == Long.MAX_VALUE && window.silentUntil == 0L) {
                window.size = Math.max(window.size, LARGE_WINDOW - othersByPeer.getOrDefault(peerAddress, 0));
            }
        }
    }

    /** The addresses of the peers that have more than a few chunks of other resources left to send. */
    public synchronized Set<String> getPeersBusyWithOthers(String signature58) {
        Map<String, Integer> openByPeer = this.countRequestsForOthers(signature58);
        openByPeer.values().removeIf(open -> open <= FEW_REQUESTS);
        return openByPeer.keySet();
    }

    /** How many chunks of other resources each peer has left to send, by address. */
    public synchronized Map<String, Integer> countRequestsForOthers(String signature58) {
        Map<String, Integer> openByPeer = new HashMap<>();
        allRequests()
                .filter(request -> !request.signature58.equals(signature58))
                .forEach(request -> openByPeer.merge(request.peerAddress, 1, Integer::sum));
        return openByPeer;
    }

    /**
     * The addresses of the peers that sent chunks of this resource, answer our requests, and have
     * none of its chunks left to send. Nor much else: all resources share the peer's queue.
     */
    public synchronized Set<String> getIdlePeers(String signature58, long now) {
        Set<String> idlePeers = new HashSet<>();
        windowsBySignature.getOrDefault(signature58, new HashMap<>()).forEach((peerAddress, window) -> {
            if (window.quickestAnswer != Long.MAX_VALUE && now >= window.silentUntil) {
                idlePeers.add(peerAddress);
            }
        });
        if (idlePeers.isEmpty()) {
            return idlePeers;
        }

        Map<String, Integer> openByPeer = new HashMap<>();
        allRequests().forEach(request -> {
            int open = openByPeer.merge(request.peerAddress, 1, Integer::sum);
            if (request.signature58.equals(signature58) || open > FEW_REQUESTS) {
                idlePeers.remove(request.peerAddress);
            }
        });
        return idlePeers;
    }

    /**
     * Whether to ask this idle peer too for a chunk that another one keeps us waiting for: it would
     * probably have sent it by now.
     */
    public synchronized boolean canTakeOver(String hash58, String signature58, String peerAddress, long now) {
        PeerWindow window = getWindow(signature58, peerAddress);
        Map<String, Request> requests = openRequests.get(hash58);
        return window != null && requests != null && requests.size() == 1 && !requests.containsKey(peerAddress)
                && requests.values().stream().allMatch(request ->
                        now - request.time > Math.max(SHORT_WAIT_MS, window.quickestAnswer));
    }

    /**
     * Whether to ask one more peer for a chunk that is needed soon: the first one was asked this long
     * ago, and sent nothing since that tells it is still on its way to this chunk. If several were
     * asked already, none of them did for a while.
     */
    public synchronized boolean isOverdue(String hash58, long patience, long now) {
        Map<String, Request> requests = openRequests.get(hash58);
        return requests != null && requests.size() < MAX_REQUESTS_PER_CHUNK
                && !isOnItsWay(hash58, requests.size() == 1 ? patience : Math.max(patience, SHORT_WAIT_MS), now);
    }

    /**
     * Whether to ask one more peer for a small file: the only one that was asked, longer ago than this,
     * has more than a few chunks of other resources left to send, and the file isn't worth that wait.
     */
    public synchronized boolean isBehindOthers(String hash58, long time, long now) {
        Map<String, Request> requests = openRequests.get(hash58);
        return requests != null && requests.size() == 1 && requests.values().stream().allMatch(request ->
                now - request.time > time && allRequests()
                        .filter(other -> other.peerAddress.equals(request.peerAddress) && !other.signature58.equals(request.signature58))
                        .limit(FEW_REQUESTS + 1).count() > FEW_REQUESTS);
    }

    /**
     * Whether a peer that we asked for this chunk sent something within this time, or was asked within
     * it. A slow peer gets more time, unless there is none: half as much again as it takes for a chunk.
     */
    public synchronized boolean isOnItsWay(String hash58, long time, long now) {
        Map<String, Request> requests = openRequests.get(hash58);
        return requests != null && time > 0L && requests.values().stream().anyMatch(request -> isOnItsWay(request, time, now));
    }

    private boolean isOnItsWay(Request request, long time, long now) {
        return now - request.lastSign < Math.max(time, getUsualWait(request) * 3 / 2);
    }

    /**
     * The quickest answer of the peer that was asked; until it sent a chunk, that of the resource's
     * quickest peer. At most twice the latter: a peer that is much quicker shouldn't wait for it.
     */
    private long getUsualWait(Request request) {
        Map<String, PeerWindow> windows = windowsBySignature.getOrDefault(request.signature58, new HashMap<>());
        long quickest = windows.values().stream()
                .mapToLong(window -> window.quickestAnswer)
                .filter(quickestAnswer -> quickestAnswer != Long.MAX_VALUE)
                .min().orElse(0L);
        PeerWindow asked = windows.get(request.peerAddress);
        return asked != null && asked.quickestAnswer != Long.MAX_VALUE ? Math.min(asked.quickestAnswer, 2 * quickest) : quickest;
    }

    /** Whether the peer left our requests for this resource unanswered lately. */
    public synchronized boolean isSilent(String signature58, String peerAddress, long now) {
        PeerWindow window = getWindow(signature58, peerAddress);
        return window != null && now < window.silentUntil;
    }

    /** All that the peers are busy with. */
    private Stream<Request> allRequests() {
        return Stream.concat(openRequests.values().stream(), overtakenRequests.values().stream())
                .flatMap(requests -> requests.values().stream());
    }

    private Request getRequest(String hash58, String peerAddress) {
        Map<String, Request> requests = openRequests.get(hash58);
        return requests != null ? requests.get(peerAddress) : null;
    }

    private static Request remove(Map<String, Map<String, Request>> requestsByHash58, String hash58, String peerAddress) {
        Map<String, Request> requests = requestsByHash58.get(hash58);
        if (requests == null) {
            return null;
        }
        Request request = requests.remove(peerAddress);
        if (requests.isEmpty()) {
            requestsByHash58.remove(hash58);
        }
        return request;
    }

    private PeerWindow getWindow(String signature58, String peerAddress) {
        Map<String, PeerWindow> windows = windowsBySignature.get(signature58);
        return windows != null ? windows.get(peerAddress) : null;
    }
}
