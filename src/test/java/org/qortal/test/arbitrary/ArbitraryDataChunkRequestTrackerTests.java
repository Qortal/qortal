package org.qortal.test.arbitrary;

import org.junit.Test;
import org.qortal.controller.arbitrary.ArbitraryDataChunkRequestTracker;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** How many chunks a peer is asked for at a time, and when a request counts as lost. Times in ms. */
public class ArbitraryDataChunkRequestTrackerTests {

    private static final String FILE = "file";
    private static final String OTHER_FILE = "other file";
    private static final int ID = 1;  // Of the request's message
    private static final String PEER = "peer";
    private static final String OTHER_PEER = "other peer";
    private static final long START = 1_000_000L;

    private final ArbitraryDataChunkRequestTracker tracker = new ArbitraryDataChunkRequestTracker();

    @Test
    public void requestsTakeRoom() {
        assertEquals(4, tracker.getRoom(FILE, PEER));
        ask(START, "a", "b", "c");
        assertEquals(1, tracker.getRoom(FILE, PEER));
        assertEquals(4, tracker.getRoom(FILE, OTHER_PEER));
        assertEquals(4, tracker.getRoom(OTHER_FILE, PEER));
        ask(START, "d", "e");
        assertEquals(0, tracker.getRoom(FILE, PEER));
        assertTrue(tracker.isRequested("a", PEER));
        assertFalse(tracker.isRequested("a", OTHER_PEER));
        assertFalse(tracker.isRequested("f", PEER));

        tracker.forget("a");
        tracker.forget("b");
        assertFalse(tracker.isRequested("a", PEER));
        assertEquals(1, tracker.getRoom(FILE, PEER));
    }

    @Test
    public void quickAnswersGrowTheWindow() {
        long now = START;
        for (int i = 0; i < 50; i++) {
            ask(now, "chunk " + i);
            // Up to 3 s more than the quickest one, and up to twice as long from a window of 8 on
            now += i == 0 ? 500L : i < 4 ? 3_499L : 999L;
            receive(now, "chunk " + i);
            assertEquals(Math.min(5 + i, 40), tracker.getRoom(FILE, PEER));
        }
    }

    @Test
    public void largeWindowDoesntGrowOnceThereIsAQueue() {
        answer(START, 500L, "first");
        for (int i = 0; i < 10; i++) {
            answer(START, 1_000L, "chunk " + i);
            assertEquals(Math.min(6 + i, 8), tracker.getRoom(FILE, PEER));
        }
    }

    @Test
    public void quickPeerIsntAskedForMoreThanItsQueueTakes() {
        // It sends five chunks a second, and drops what it can't queue: 7 chunks besides the one it sends
        Deque<String> queue = new ArrayDeque<>();
        long now = START;
        for (int i = 0; i < 300; i++) {
            while (tracker.getRoom(FILE, PEER) > 0) {
                String hash = "chunk " + i + " " + queue.size();
                ask(now, hash);
                queue.add(hash);
            }
            assertTrue("window of " + queue.size() + " at chunk " + i, queue.size() <= 8);
            now += 200L;
            receive(now, queue.remove());
        }
        assertEquals(1, tracker.getRoom(FILE, PEER));
        assertEquals(7, queue.size());
    }

    @Test
    public void smallFilesSayNothingAboutTheSpeed() {
        ask(START, "metadata");
        tracker.onReceived("metadata", FILE, PEER, false, START + 50L);
        assertEquals(4, tracker.getRoom(FILE, PEER));
        assertFalse(tracker.canTakeOver("a", FILE, PEER, START));

        // Compared with the metadata's 50 ms these would be slow
        for (int i = 0; i < 8; i++) {
            answer(START, 9_000L, "chunk " + i);
        }
        assertEquals(12, tracker.getRoom(FILE, PEER));

        // But the peer is there
        ask(START + 10_000L, "a", "b");
        tracker.onRequested("metadata", FILE, PEER, ID, START + 10_000L);
        tracker.onReceived("metadata", FILE, PEER, false, START + 20_000L);
        assertTrue(tracker.removeLostRequests(START + 41_000L).isEmpty());
        assertLost(START + 41_001L, "a", "b");
    }

    @Test
    public void slowAnswersShrinkTheWindow() {
        answer(START, 500L, "first");
        assertEquals(5, tracker.getRoom(FILE, PEER));
        answer(START, 3_500L, "a");
        answer(START, 6_500L, "b");
        assertEquals(5, tracker.getRoom(FILE, PEER));
        for (int expected : new int[] {4, 3, 2, 2}) {
            answer(START, 6_501L, "c");
            assertEquals(expected, tracker.getRoom(FILE, PEER));
        }
        // Another peer, and another file, have their own window
        assertEquals(4, tracker.getRoom(FILE, OTHER_PEER));
        assertEquals(4, tracker.getRoom(OTHER_FILE, PEER));
    }

    @Test
    public void farPeerIsMeasuredByItsOwnQuickestAnswer() {
        answer(START, 14_000L, "a");
        answer(START, 16_000L, "b");
        assertEquals(6, tracker.getRoom(FILE, PEER));
    }

    @Test
    public void farPeersAnswersMayVaryMore() {
        answer(START, 10_000L, "first");
        assertEquals(5, tracker.getRoom(FILE, PEER));
        answer(START, 19_999L, "a");
        assertEquals(6, tracker.getRoom(FILE, PEER));
        answer(START, 20_000L, "b");
        answer(START, 30_000L, "c");
        assertEquals(6, tracker.getRoom(FILE, PEER));
        answer(START, 30_001L, "d");
        assertEquals(5, tracker.getRoom(FILE, PEER));
    }

    @Test
    public void windowDoesntGrowOnVeryLateAnswers() {
        answer(START, 39_999L, "first");
        assertEquals(5, tracker.getRoom(FILE, PEER));
        answer(START, 40_000L, "a");
        assertEquals(5, tracker.getRoom(FILE, PEER));
    }

    @Test
    public void windowDoesntGrowWithItsOwnQueue() {
        // One chunk every 2 s, however many it is asked for
        Deque<String> queue = new ArrayDeque<>();
        long now = START;
        for (int i = 0; i < 300; i++) {
            while (tracker.getRoom(FILE, PEER) > 0) {
                String hash = "chunk " + i + " " + queue.size();
                ask(now, hash);
                queue.add(hash);
            }
            assertTrue("window of " + queue.size() + " at chunk " + i, queue.size() <= 7);
            now += 2_000L;
            receive(now, queue.remove());
        }
    }

    @Test
    public void answerAfterAskingAgainIsMeasuredFromTheFirstRequest() {
        answer(START - 1_000L, 500L, "first");
        ask(START, "a");
        assertLost(START + 20_000L, "a");
        assertEquals(1, tracker.getRoom(FILE, PEER));
        ask(START + 20_000L, "a");
        receive(START + 20_100L, "a");
        assertEquals(2, tracker.getRoom(FILE, PEER));  // At least two

        // It took 20.1 s, so the quickest answer is still 500 ms
        answer(START + 30_000L, 3_450L, "b");
        assertEquals(3, tracker.getRoom(FILE, PEER));
    }

    @Test
    public void answerToARepeatedRequestIsNoMeasureOfAFarPeer() {
        ask(START, "a");
        assertLost(START + 12_001L, "a");
        ask(START + 25_000L, "a");
        receive(START + 30_000L, "a");   // After 5 s or 30 s, we can't tell: counts as 12 s

        ask(START + 40_000L, "b");
        assertTrue(tracker.removeLostRequests(START + 64_000L).isEmpty());
        assertLost(START + 64_001L, "b");
    }

    @Test
    public void peerThatSendsNothingLosesItsRequests() {
        ask(START, "a", "b");
        assertTrue(tracker.removeLostRequests(START + 12_000L).isEmpty());
        assertFalse(tracker.isSilent(FILE, PEER, START + 12_000L));

        assertLost(START + 12_001L, "a", "b");
        assertFalse(tracker.isRequested("a", PEER));
        assertEquals(1, tracker.getRoom(FILE, PEER));
        assertTrue(tracker.isSilent(FILE, PEER, START + 12_001L));
        assertTrue(tracker.isSilent(FILE, PEER, START + 72_000L));
        assertFalse(tracker.isSilent(FILE, PEER, START + 72_001L));
        assertFalse(tracker.isSilent(OTHER_FILE, PEER, START + 12_001L));
        assertFalse(tracker.isSilent(FILE, OTHER_PEER, START + 12_001L));
    }

    @Test
    public void lateAnswerEndsTheSilence() {
        ask(START, "a");
        assertLost(START + 12_001L, "a");
        receive(START + 15_000L, "a");
        assertFalse(tracker.isSilent(FILE, PEER, START + 15_000L));
        assertEquals(2, tracker.getRoom(FILE, PEER));
    }

    @Test
    public void peerThatWorksThroughItsQueueKeepsItsRequests() {
        ask(START, "a", "b", "c");
        receive(START + 10_000L, "a");
        assertTrue(tracker.removeLostRequests(START + 21_000L).isEmpty());
        receive(START + 21_000L, "b");
        // 12 s and its quickest answer (10 s) after the last one
        assertTrue(tracker.removeLostRequests(START + 43_000L).isEmpty());
        tracker.onRequested("d", FILE, OTHER_PEER, ID, START);
        tracker.onReceived("d", FILE, OTHER_PEER, true, START + 43_000L);  // Another peer's chunks don't count
        assertLost(START + 43_001L, "c");
        assertFalse(tracker.isSilent(FILE, PEER, START + 43_001L));  // It did send chunks since
    }

    @Test
    public void chunksOfAnotherFileShowThatThePeerIsBusy() {
        ask(START, "a");
        tracker.onRequested("x", OTHER_FILE, PEER, ID, START);
        tracker.onReceived("x", OTHER_FILE, PEER, true, START + 11_000L);
        assertTrue(tracker.removeLostRequests(START + 23_000L).isEmpty());
        assertLost(START + 23_001L, "a");
        assertTrue(tracker.isSilent(FILE, PEER, START + 23_001L));  // But it sent nothing of this one
    }

    @Test
    public void skippedRequestIsLostSoon() {
        answer(START - 10_000L, 500L, "first");
        ask(START, "a", "b");
        ask(START + 999L, "c");
        ask(START + 1_000L, "d");
        receive(START + 2_000L, "b");
        receive(START + 2_500L, "c");
        assertTrue(tracker.removeLostRequests(START + 6_000L).isEmpty());  // Sent about the same time: any order
        receive(START + 3_000L, "d");
        assertTrue(tracker.removeLostRequests(START + 4_500L).isEmpty());  // 4 s and its quickest answer
        assertLost(START + 4_501L, "a");
        assertFalse(tracker.isSilent(FILE, PEER, START + 4_501L));
    }

    @Test
    public void quickAnswersForAnotherFileDontMeanARequestWasSkipped() {
        // The peer has the other file itself, and fetches this one's chunks from far away
        ask(START, "a", "b");
        tracker.onRequested("x", OTHER_FILE, PEER, ID, START + 2_000L);
        tracker.onReceived("x", OTHER_FILE, PEER, true, START + 2_100L);
        assertTrue(tracker.removeLostRequests(START + 9_000L).isEmpty());
        receive(START + 9_000L, "a");

        ask(START + 10_000L, "c");
        receive(START + 20_000L, "c");
        assertLost(START + 20_000L, "b");  // This file's later chunk does mean that
    }

    @Test
    public void laterAnswersForAnotherFileDontKeepARequestOpen() {
        ask(START, "a");
        for (int i = 1; i <= 4; i++) {   // The peer has the other file itself, but can't get this one
            tracker.onRequested("x" + i, OTHER_FILE, PEER, ID, START + i * 3_000L - 1_000L);
            tracker.onReceived("x" + i, OTHER_FILE, PEER, true, START + i * 3_000L);
        }
        assertTrue(tracker.removeLostRequests(START + 12_000L).isEmpty());
        assertLost(START + 12_001L, "a");
        assertTrue(tracker.isSilent(FILE, PEER, START + 12_001L));
    }

    @Test
    public void answersForAnotherFileAskedAtTheSameTimeKeepARequestOpen() {
        ask(START, "a");
        tracker.onRequested("x", OTHER_FILE, PEER, ID, START + 1_000L);
        tracker.onRequested("y", OTHER_FILE, PEER, ID, START + 1_001L);
        tracker.onReceived("x", OTHER_FILE, PEER, true, START + 5_000L);
        tracker.onReceived("y", OTHER_FILE, PEER, true, START + 6_000L);
        assertTrue(tracker.removeLostRequests(START + 17_000L).isEmpty());
        assertLost(START + 17_001L, "a");
    }

    @Test
    public void noRequestIsWaitedForLongerThanAMinute() {
        ask(START, "a");
        for (int i = 1; i <= 6; i++) {
            tracker.onRequested("x" + i, OTHER_FILE, PEER, ID, START);
            tracker.onReceived("x" + i, OTHER_FILE, PEER, true, START + i * 10_000L);
        }
        assertTrue(tracker.removeLostRequests(START + 60_000L).isEmpty());
        assertLost(START + 60_001L, "a");
    }

    @Test
    public void veryFarPeerIsGivenAMinuteAtMost() {
        answer(START - 200_000L, 55_000L, "first");
        ask(START, "a");
        assertTrue(tracker.removeLostRequests(START + 60_000L).isEmpty());
        assertLost(START + 60_001L, "a");
    }

    @Test
    public void farPeerIsGivenItsQuickestAnswerLonger() {
        answer(START - 100_000L, 14_000L, "first");
        ask(START, "a");
        for (int i = 1; i <= 7; i++) {   // It is busy with another file
            tracker.onRequested("x" + i, OTHER_FILE, PEER, ID, START);
            tracker.onReceived("x" + i, OTHER_FILE, PEER, true, START + i * 10_000L);
        }
        assertTrue(tracker.removeLostRequests(START + 74_000L).isEmpty());
        assertLost(START + 74_001L, "a");
    }

    @Test
    public void answerToARepeatedRequestSaysNothingAboutTheOnesInBetween() {
        answer(START - 100_000L, 1_000L, "first");
        ask(START, "a");
        ask(START + 12_000L, "b");
        assertLost(START + 13_001L, "a");
        ask(START + 14_000L, "a");
        receive(START + 15_000L, "a");   // Still from the first request: b is next
        assertTrue(tracker.removeLostRequests(START + 20_000L).isEmpty());
        assertTrue(tracker.isRequested("b", PEER));
    }

    @Test
    public void onlyAnOldRequestCanBeTakenOver() {
        tracker.onRequested("a", FILE, OTHER_PEER, ID, START);
        assertFalse(tracker.canTakeOver("a", FILE, PEER, START + 5_000L));  // It never sent anything
        answer(START, 500L, "b");
        assertFalse(tracker.canTakeOver("a", FILE, PEER, START + 3_000L));
        assertTrue(tracker.canTakeOver("a", FILE, PEER, START + 3_001L));
        assertFalse(tracker.canTakeOver("c", FILE, PEER, START + 3_001L));  // Nobody was asked for it
        assertFalse(tracker.canTakeOver("a", OTHER_FILE, PEER, START + 3_001L));
    }

    @Test
    public void idlePeerHasLittleToDo() {
        assertTrue(tracker.getIdlePeers(FILE, START).isEmpty());
        ask(START, "metadata");
        tracker.onReceived("metadata", FILE, PEER, false, START);
        assertTrue(tracker.getIdlePeers(FILE, START).isEmpty());  // It sent no chunk yet
        answer(START, 500L, "a");
        tracker.onRequested("b", FILE, OTHER_PEER, ID, START);
        assertEquals(Collections.singleton(PEER), tracker.getIdlePeers(FILE, START));
        tracker.onReceived("b", FILE, OTHER_PEER, true, START);
        assertEquals(new HashSet<>(Arrays.asList(PEER, OTHER_PEER)), tracker.getIdlePeers(FILE, START));
        assertTrue(tracker.getIdlePeers(OTHER_FILE, START).isEmpty());

        // One more chunk of this file, or four of any others
        ask(START + 1_000L, "c");
        for (String hash : new String[] {"x", "y"}) {
            tracker.onRequested(hash, OTHER_FILE, OTHER_PEER, ID, START);
        }
        tracker.onRequested("z", "third file", OTHER_PEER, ID, START);
        assertEquals(Collections.singleton(OTHER_PEER), tracker.getIdlePeers(FILE, START));
        tracker.onRequested("w", "third file", OTHER_PEER, ID, START);
        assertTrue(tracker.getIdlePeers(FILE, START).isEmpty());

        // The first one sent nothing since we asked for c, so it is silent for a minute
        assertLost(START + 20_000L, "c", "w", "x", "y", "z");
        assertEquals(Collections.singleton(OTHER_PEER), tracker.getIdlePeers(FILE, START + 79_999L));
        assertEquals(new HashSet<>(Arrays.asList(PEER, OTHER_PEER)), tracker.getIdlePeers(FILE, START + 80_000L));
    }

    @Test
    public void requestToAnotherPeer() {
        ask(START, "a");
        assertTrue(tracker.isRequested("a"));
        assertTrue(tracker.isRequested("a", PEER));
        assertFalse(tracker.isRequested("a", OTHER_PEER));
        assertFalse(tracker.isRequested("b"));
        tracker.onRequested("a", FILE, OTHER_PEER, ID, START + 5L);  // As well
        assertEquals(START, (long) tracker.getRequestTime("a", PEER));
        assertEquals(START + 5L, (long) tracker.getRequestTime("a", OTHER_PEER));
        assertNull(tracker.getRequestTime("b", PEER));
    }

    @Test
    public void farPeerCantTakeOverAYoungRequest() {
        answer(START, 10_000L, "b");
        tracker.onRequested("a", FILE, OTHER_PEER, ID, START);
        assertFalse(tracker.canTakeOver("a", FILE, PEER, START + 10_000L));
        assertTrue(tracker.canTakeOver("a", FILE, PEER, START + 10_001L));
    }

    @Test
    public void unaskedChunksDontCount() {
        ask(START, "a");
        receive(START + 1_000L, "not asked for");
        tracker.onReceived("b", FILE, OTHER_PEER, true, START + 1_000L);
        assertEquals(3, tracker.getRoom(FILE, PEER));
        assertEquals(4, tracker.getRoom(FILE, OTHER_PEER));
        assertLost(START + 12_001L, "a");
        receive(START + 13_000L, "not asked for");
        assertTrue(tracker.isSilent(FILE, PEER, START + 13_000L));
    }

    @Test
    public void chunkFromAnotherPeerEndsTheRequest() {
        ask(START, "a");
        assertLost(START + 12_001L, "a");
        tracker.onRequested("a", FILE, OTHER_PEER, ID, START + 13_000L);
        receive(START + 14_000L, "a");
        assertFalse(tracker.isRequested("a", OTHER_PEER));
        // It is still busy with it, and its copy counts as its answer
        assertEquals(3, tracker.getRoom(FILE, OTHER_PEER));
        tracker.onReceived("a", FILE, OTHER_PEER, true, START + 14_500L);
        assertEquals(5, tracker.getRoom(FILE, OTHER_PEER));
    }

    @Test
    public void disconnectedPeerLosesItsRequestsAtOnce() {
        ask(START, "a", "b");
        tracker.onRequested("c", FILE, OTHER_PEER, ID, START);
        assertEquals(new HashSet<>(Arrays.asList("a", "b")), new HashSet<>(tracker.onDisconnected(PEER)));
        assertEquals(4, tracker.getRoom(FILE, PEER));
        assertFalse(tracker.isSilent(FILE, PEER, START));
        assertTrue(tracker.isRequested("c", OTHER_PEER));

        // What it had been asked before doesn't count when it is back
        ask(START + 100_000L, "a");
        receive(START + 100_500L, "a");
        assertEquals(5, tracker.getRoom(FILE, PEER));
        answer(START + 110_000L, 4_000L, "d");
        assertEquals(5, tracker.getRoom(FILE, PEER));
    }

    @Test
    public void forgottenResourceStartsAfresh() {
        answer(START, 500L, "first");
        ask(START, "a");
        tracker.forgetResource(FILE);
        assertEquals(3, tracker.getRoom(FILE, PEER));
        assertLost(START + 13_000L, "a");
        assertFalse(tracker.isSilent(FILE, PEER, START + 13_000L));
        assertEquals(4, tracker.getRoom(FILE, PEER));
    }

    @Test
    public void eachPeersRequestCounts() {
        ask(START, "a");
        tracker.onRequested("a", FILE, OTHER_PEER, ID, START + 5_000L);
        assertEquals(3, tracker.getRoom(FILE, PEER));
        assertEquals(3, tracker.getRoom(FILE, OTHER_PEER));

        // The chunk is wanted from others only once both are lost
        assertLost(START + 12_001L);
        assertFalse(tracker.isRequested("a", PEER));
        assertTrue(tracker.isRequested("a"));
        assertLost(START + 17_001L, "a");
        assertFalse(tracker.isRequested("a"));
    }

    @Test
    public void lostConnectionLeavesTheOtherPeersRequest() {
        ask(START, "a", "b");
        tracker.onRequested("a", FILE, OTHER_PEER, ID, START);
        assertEquals(Arrays.asList("b"), tracker.onDisconnected(PEER));
        assertTrue(tracker.isRequested("a", OTHER_PEER));
        assertEquals(4, tracker.getRoom(FILE, PEER));
        assertEquals(Arrays.asList("a"), tracker.onDisconnected(OTHER_PEER));
    }

    @Test
    public void overtakenRequestIsForgottenInTheEnd() {
        for (int way = 0; way < 4; way++) {
            ask(START, "a");
            tracker.onRequested("a", FILE, OTHER_PEER, 7, START);
            receive(START + 500L, "a");
            assertFalse(tracker.isRequested("a"));
            assertEquals(3, tracker.getRoom(FILE, OTHER_PEER));
            if (way == 0) {
                assertNull(tracker.onUnknown(7, OTHER_PEER));  // Nobody needs to know
            } else if (way == 1) {
                assertTrue(tracker.onDisconnected(OTHER_PEER).isEmpty());
            } else if (way == 2) {
                tracker.forgetResource(FILE);
            } else {
                assertLost(START + 12_001L);
                assertTrue(tracker.isSilent(FILE, OTHER_PEER, START + 12_002L));
                assertEquals(1, tracker.getRoom(FILE, OTHER_PEER));
                break;
            }
            assertEquals(4, tracker.getRoom(FILE, OTHER_PEER));
        }
    }

    @Test
    public void overtakenRequestsKeepThePeerBusy() {
        // It sent a chunk, and lost the race for another one
        tracker.onRequested("z", FILE, OTHER_PEER, 1, START);
        tracker.onReceived("z", FILE, OTHER_PEER, true, START + 500L);
        ask(START + 500L, "a");
        tracker.onRequested("a", FILE, OTHER_PEER, 2, START + 500L);
        receive(START + 1_000L, "a");
        assertEquals(new HashSet<>(Arrays.asList(PEER)), tracker.getIdlePeers(FILE, START + 1_000L));

        // A chunk of another resource is a sign that it is still on its way to that one
        tracker.onRequested("y", "other", OTHER_PEER, 3, START + 1_000L);
        tracker.onReceived("y", "other", OTHER_PEER, true, START + 11_000L);
        assertLost(START + 13_600L);
        assertEquals(4, tracker.getRoom(FILE, OTHER_PEER));

        // Four of these are too much for the other resource's second request
        for (String hash : new String[] {"b", "c", "d"}) {
            ask(START + 13_600L, hash);
            tracker.onRequested(hash, FILE, OTHER_PEER, 4, START + 13_600L);
            receive(START + 13_700L, hash);
        }
        assertEquals(new HashSet<>(Arrays.asList(OTHER_PEER)), tracker.getPeersBusyWithOthers("other"));
        assertTrue(tracker.getPeersBusyWithOthers(FILE).isEmpty());
    }

    @Test
    public void unknownFileEndsTheRequest() {
        tracker.onRequested("a", FILE, PEER, 7, START);
        tracker.onRequested("b", FILE, PEER, 8, START);
        assertNull(tracker.onUnknown(7, OTHER_PEER));
        assertNull(tracker.onUnknown(9, PEER));
        assertEquals("a", tracker.onUnknown(7, PEER));
        assertNull(tracker.onUnknown(7, PEER));
        assertFalse(tracker.isRequested("a"));
        assertEquals(3, tracker.getRoom(FILE, PEER));
        // It said so at once: that is no quick chunk, and no sign of the others
        receive(START + 100L, "a");
        assertEquals(3, tracker.getRoom(FILE, PEER));
        assertLost(START + 12_001L, "b");
    }

    @Test
    public void overdueWithoutASignFromThePeer() {
        assertFalse(tracker.isOverdue("a", 0L, START));
        ask(START, "a", "b");
        assertTrue(tracker.isOverdue("a", 0L, START));
        assertFalse(tracker.isOverdue("a", 3_000L, START + 2_999L));
        assertTrue(tracker.isOverdue("a", 3_000L, START + 3_000L));
        receive(START + 2_000L, "b");
        assertFalse(tracker.isOverdue("a", 3_000L, START + 4_999L));
        assertTrue(tracker.isOverdue("a", 3_000L, START + 5_000L));

        assertFalse(tracker.isOnItsWay("a", 3_000L, START + 5_000L));
        assertTrue(tracker.isOnItsWay("a", 3_000L, START + 4_999L));
        assertFalse(tracker.isOnItsWay("b", 3_000L, START + 2_000L));

        // Not from the same peer once more
        receive(START + 5_000L, "c");
        assertFalse(tracker.canTakeOver("a", FILE, PEER, START + 40_000L));

        // A third one only if the first two send nothing
        tracker.onRequested("a", FILE, OTHER_PEER, ID, START + 6_000L);
        assertTrue(tracker.isOnItsWay("a", 3_000L, START + 8_999L));
        assertFalse(tracker.isOnItsWay("a", 3_000L, START + 9_000L));
        assertFalse(tracker.isOverdue("a", 0L, START + 8_999L));
        assertTrue(tracker.isOverdue("a", 0L, START + 9_000L));
        assertFalse(tracker.isOverdue("a", 6_000L, START + 11_999L));
        assertTrue(tracker.isOverdue("a", 6_000L, START + 12_000L));

        // An idle peer is no third one, and four are enough
        tracker.onReceived("d", FILE, "third peer", true, START + 9_000L);
        assertFalse(tracker.canTakeOver("a", FILE, "third peer", START + 30_000L));
        tracker.onRequested("a", FILE, "third peer", ID, START + 9_000L);
        assertTrue(tracker.isOverdue("a", 0L, START + 12_000L));
        tracker.onRequested("a", FILE, "fourth peer", ID, START + 12_000L);
        assertFalse(tracker.isOverdue("a", 0L, START + 60_000L));
    }

    @Test
    public void slowPeerGetsMoreTime() {
        ask(START, "a");
        receive(START + 6_000L, "a");
        long asked = START + 6_000L;
        ask(asked, "b");
        assertTrue(tracker.isOnItsWay("b", 3_000L, asked + 8_999L));
        assertFalse(tracker.isOnItsWay("b", 3_000L, asked + 9_000L));
        assertFalse(tracker.isOnItsWay("b", 10_000L, asked + 10_000L));
        assertFalse(tracker.isOnItsWay("b", 0L, asked));
        assertTrue(tracker.isOverdue("b", 0L, asked));
        assertFalse(tracker.isOverdue("b", 3_000L, asked + 8_999L));
        assertTrue(tracker.isOverdue("b", 3_000L, asked + 9_000L));

        // A peer that sent nothing yet is probably no quicker than the quickest one
        tracker.onRequested("c", FILE, OTHER_PEER, ID, asked);
        assertTrue(tracker.isOnItsWay("c", 3_000L, asked + 8_999L));
        assertFalse(tracker.isOnItsWay("c", 3_000L, asked + 9_000L));
        tracker.onRequested("d", OTHER_FILE, OTHER_PEER, ID, asked);
        assertFalse(tracker.isOnItsWay("d", 3_000L, asked + 3_000L));

        tracker.onRequested("e", FILE, "third peer", ID, asked);
        tracker.onReceived("e", FILE, "third peer", true, asked + 2_800L);
        assertTrue(tracker.isOnItsWay("c", 3_000L, asked + 4_199L));
        assertFalse(tracker.isOnItsWay("c", 3_000L, asked + 4_200L));

        // A much quicker peer doesn't wait that long: b's own pace counts up to twice the quickest one's
        assertTrue(tracker.isOnItsWay("b", 3_000L, asked + 8_399L));
        assertFalse(tracker.isOnItsWay("b", 3_000L, asked + 8_400L));
    }

    @Test
    public void relayThatFetchedTheChunkNeedntBeWaitedFor() {
        ask(START, "a", "b");
        tracker.onRequested("a", FILE, OTHER_PEER, ID, START + 1_000L);
        assertFalse(tracker.onOffered("a", FILE, PEER, true, false, START + 2_999L));
        assertTrue(tracker.isRequested("a", PEER));
        assertFalse(tracker.onOffered("a", FILE, PEER, true, false, START + 3_000L));  // Another one is asked too
        assertFalse(tracker.isRequested("a", PEER));
        assertTrue(tracker.isRequested("a", OTHER_PEER));
        assertTrue(tracker.onOffered("b", FILE, PEER, true, false, START + 3_000L));
        assertFalse(tracker.isRequested("b"));
        assertFalse(tracker.onOffered("b", FILE, PEER, true, false, START + 3_000L));
        assertFalse(tracker.onOffered("b", FILE, "third peer", true, false, START + 3_000L));

        // Not if it still sends
        ask(START + 3_000L, "c", "d");
        receive(START + 6_000L, "c");
        assertFalse(tracker.onOffered("d", FILE, PEER, true, false, START + 8_000L));
        assertTrue(tracker.isRequested("d", PEER));
    }

    @Test
    public void slowRelayThatFetchedTheChunkGetsMoreTime() {
        ask(START, "a");
        receive(START + 6_000L, "a");
        ask(START + 10_000L, "b", "c");
        assertFalse(tracker.onOffered("b", FILE, PEER, true, false, START + 18_999L));
        assertTrue(tracker.isRequested("b", PEER));
        assertTrue(tracker.onOffered("b", FILE, PEER, true, false, START + 19_000L));
        assertFalse(tracker.isRequested("b"));
        assertTrue(tracker.isRequested("c", PEER));
    }

    @Test
    public void holderThatOffersTheChunkAgainNeedntBeWaitedForAfterTwiceItsOwnTime() {
        // As long as it sent nothing, it may just be slow
        ask(START, "a", "b", "c", "d");
        assertFalse(tracker.onOffered("a", FILE, PEER, false, false, START + 5_000L));
        assertTrue(tracker.isRequested("a", PEER));

        // Even if another one is much quicker
        tracker.onRequested("z", FILE, OTHER_PEER, ID, START);
        tracker.onReceived("z", FILE, OTHER_PEER, true, START + 500L);
        receive(START + 6_000L, "a");
        assertFalse(tracker.onOffered("b", FILE, PEER, false, false, START + 17_999L));
        assertTrue(tracker.isRequested("b", PEER));
        assertTrue(tracker.onOffered("b", FILE, PEER, false, false, START + 18_000L));
        assertFalse(tracker.isRequested("b"));
        assertTrue(tracker.isRequested("c", PEER));

        // Every message counts, and a quick one gets 3 s
        receive(START + 18_500L, "c");
        assertFalse(tracker.onOffered("d", FILE, PEER, false, false, START + 19_000L));
        ask(START + 20_000L, "e");
        receive(START + 20_100L, "e");
        ask(START + 21_000L, "f");
        assertFalse(tracker.onOffered("f", FILE, PEER, false, false, START + 23_999L));
        assertTrue(tracker.onOffered("f", FILE, PEER, false, false, START + 24_000L));
    }

    @Test
    public void relayThatFetchedTheChunkIsNotSilentAnyMore() {
        int room = tracker.getRoom(FILE, PEER);
        ask(START, "a");
        tracker.removeLostRequests(START + 12_001L);
        assertTrue(tracker.isSilent(FILE, PEER, START + 12_001L));
        assertEquals(1, tracker.getRoom(FILE, PEER));
        assertFalse(tracker.onOffered("a", FILE, PEER, false, false, START + 12_001L));  // Had it itself all along
        assertTrue(tracker.isSilent(FILE, PEER, START + 12_001L));
        assertEquals(1, tracker.getRoom(FILE, PEER));
        assertFalse(tracker.onOffered("a", FILE, PEER, true, false, START + 12_001L));
        assertFalse(tracker.isSilent(FILE, PEER, START + 12_001L));
        assertEquals(room, tracker.getRoom(FILE, PEER));

        // The window of one that isn't silent stays as it is
        ask(START + 13_000L, "b");
        receive(START + 14_000L, "b");
        assertEquals(room + 1, tracker.getRoom(FILE, PEER));
        tracker.onOffered("a", FILE, PEER, true, false, START + 14_000L);
        assertEquals(room + 1, tracker.getRoom(FILE, PEER));
    }

    @Test
    public void answerAfterTheOfferIsNotToARequestThatWeGaveUp() {
        // The relay lost our request, but has the chunk itself now
        ask(START, "a");
        tracker.removeLostRequests(START + 12_001L);
        assertFalse(tracker.onOffered("a", FILE, PEER, true, false, START + 15_000L));
        ask(START + 16_000L, "a", "b");
        receive(START + 16_500L, "a");

        // So it took 0.5 s, not 16.5 s
        assertTrue(tracker.isOnItsWay("b", 3_000L, START + 19_499L));
        assertFalse(tracker.isOnItsWay("b", 3_000L, START + 19_500L));
    }

    @Test
    public void answerAfterAForwardedOfferMayBeToARequestThatWeGaveUp() {
        // The offer came through another peer, so it may have overtaken the answer
        ask(START, "a", "b");
        receive(START + 3_000L, "a");
        ask(START + 4_000L, "c");
        tracker.removeLostRequests(START + 19_001L);
        assertFalse(tracker.isRequested("c"));
        ask(START + 19_500L, "d");
        assertFalse(tracker.onOffered("c", FILE, PEER, true, true, START + 20_000L));

        // Then the peer isn't silent, and we go on waiting for d
        receive(START + 24_000L, "c");
        assertTrue(tracker.removeLostRequests(START + 38_999L).isEmpty());
        assertFalse(tracker.isSilent(FILE, PEER, START + 38_999L));
        assertEquals(Arrays.asList("d"), tracker.removeLostRequests(START + 39_001L));
    }

    @Test
    public void lateAnswerCountsAfterAForwardedOfferEndedTheWait() {
        ask(START, "a", "b");
        assertTrue(tracker.onOffered("a", FILE, PEER, true, true, START + 3_000L));
        ask(START + 3_100L, "a");
        receive(START + 3_200L, "a");

        // We can't tell which of the two requests it answered: 3.2 s, not 0.1 s
        assertTrue(tracker.isOnItsWay("b", 3_000L, START + 7_999L));
        assertFalse(tracker.isOnItsWay("b", 3_000L, START + 8_000L));
    }

    @Test
    public void answerAfterAnotherOfferMayBeToARequestThatWeGaveUp() {
        // It had the chunk itself all along, so it may just be slow. We assume 12 s then
        ask(START, "a");
        tracker.removeLostRequests(START + 12_001L);
        assertFalse(tracker.onOffered("a", FILE, PEER, false, false, START + 15_000L));
        ask(START + 16_000L, "a", "b");
        receive(START + 16_500L, "a");
        assertTrue(tracker.isOnItsWay("b", 3_000L, START + 34_499L));
        assertFalse(tracker.isOnItsWay("b", 3_000L, START + 34_500L));
    }

    @Test
    public void roomAndOtherWorkOfEachPeer() {
        tracker.onRequested("a", FILE, PEER, ID, START);
        tracker.onRequested("b", FILE, PEER, ID, START);
        for (int i = 0; i < 3; i++) {
            tracker.onRequested("x" + i, OTHER_FILE, OTHER_PEER, ID, START);
        }
        Map<String, Integer> rooms = tracker.getRooms(FILE, Arrays.asList(PEER, OTHER_PEER), Integer.MAX_VALUE);
        assertEquals(2, rooms.size());
        assertEquals(tracker.getRoom(FILE, PEER), (int) rooms.get(PEER));
        assertEquals(tracker.getRoom(FILE, OTHER_PEER), (int) rooms.get(OTHER_PEER));
        assertEquals(2, rooms.get(OTHER_PEER) - rooms.get(PEER));
        assertEquals(Map.of(PEER, 0, OTHER_PEER, 1), tracker.getRooms(FILE, Arrays.asList(PEER, OTHER_PEER), 1));
        assertEquals("The window counts too", rooms, tracker.getRooms(FILE, Arrays.asList(PEER, OTHER_PEER), 100));

        assertTrue(tracker.getPeersBusyWithOthers(FILE).isEmpty());
        tracker.onRequested("x3", OTHER_FILE, OTHER_PEER, ID, START);
        assertEquals(Collections.singleton(OTHER_PEER), tracker.getPeersBusyWithOthers(FILE));
        assertTrue(tracker.getPeersBusyWithOthers(OTHER_FILE).isEmpty());
    }

    @Test
    public void moreAtFirstWhileAPlayerWaits() {
        assertEquals(4, tracker.getRoom(FILE, PEER));
        for (int i = 0; i < 3; i++) {
            tracker.onRequested("x" + i, OTHER_FILE, OTHER_PEER, ID, START);
        }
        ask(START, "a");  // Its metadata, usually
        tracker.startQuickly(FILE, Arrays.asList(PEER, OTHER_PEER));
        assertEquals(7, tracker.getRoom(FILE, PEER));
        assertEquals("What it has left to send of others counts", 5, tracker.getRoom(FILE, OTHER_PEER));
        assertEquals("Only for this one", 4, tracker.getRoom("another", PEER));
        for (int i = 3; i < 20; i++) {
            tracker.onRequested("x" + i, OTHER_FILE, OTHER_PEER, ID, START);
        }
        tracker.startQuickly(FILE, Arrays.asList(PEER, OTHER_PEER));
        assertEquals("Never less than before", 5, tracker.getRoom(FILE, OTHER_PEER));

        // From the first chunk on, the peer's answers tell how many it can have
        receive(START + 1_000L, "a");
        assertEquals(9, tracker.getRoom(FILE, PEER));
        ask(START + 1_000L, "b", "c");
        receive(START + 9_500L, "b");
        receive(START + 9_600L, "c");
        assertEquals(7, tracker.getRoom(FILE, PEER));
        tracker.startQuickly(FILE, Arrays.asList(PEER, OTHER_PEER));
        assertEquals(7, tracker.getRoom(FILE, PEER));
    }

    @Test
    public void noMoreForAPeerThatDoesNotAnswer() {
        tracker.startQuickly(FILE, Collections.singleton(PEER));
        ask(START, "a");
        tracker.removeLostRequests(START + 12_001L);
        assertEquals(1, tracker.getRoom(FILE, PEER));
        tracker.startQuickly(FILE, Collections.singleton(PEER));
        assertEquals(1, tracker.getRoom(FILE, PEER));
    }

    private void ask(long time, String... hashes) {
        for (String hash : hashes) {
            tracker.onRequested(hash, FILE, PEER, ID, time);
        }
    }

    private void receive(long time, String hash) {
        tracker.onReceived(hash, FILE, PEER, true, time);
    }

    private void answer(long time, long wait, String hash) {
        ask(time, hash);
        receive(time + wait, hash);
    }

    private void assertLost(long time, String... hashes) {
        List<String> lost = tracker.removeLostRequests(time);
        assertEquals(new HashSet<>(Arrays.asList(hashes)), new HashSet<>(lost));
        assertEquals(hashes.length, lost.size());
    }
}
