package org.qortal.network.reticulum;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Receive-side resynchronisation after a framing error (test-26a: a sender gave up part-way
 * through a message, so the next message followed a truncated one on the stream).
 */
class ReticulumPeerResyncTest {

    private static final byte[] MAGIC = "QORT".getBytes(StandardCharsets.US_ASCII);

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    @Test
    void resumesAtNextMagicAfterBrokenMessage() {
        // A truncated message, then two good ones
        byte[] data = bytes("QORT-truncated-junkQORT-good-1QORT-good-2");
        int r = ReticulumPeer.resyncPosition(data, data.length, 0, MAGIC);
        assertEquals(19, r);
        assertTrue(r + MAGIC.length <= data.length, "should report a found magic");
    }

    @Test
    void neverResumesAtTheFailedPosition() {
        byte[] data = bytes("xxQORTyyyy");
        int r = ReticulumPeer.resyncPosition(data, data.length, 2, MAGIC);
        assertTrue(r > 2, "must make progress past the message that failed");
    }

    @Test
    void keepsPossibleSplitMagicWhenNoneFound() {
        // "QOR" at the end may be the start of a magic completed by the next read
        byte[] data = bytes("QORT-junk-without-another-startQOR");
        int r = ReticulumPeer.resyncPosition(data, data.length, 0, MAGIC);
        assertEquals(data.length - 3, r);
        assertTrue(r + MAGIC.length > data.length, "should report no magic found");
    }

    @Test
    void shortRemainderMakesProgress() {
        byte[] data = bytes("QO");
        int r = ReticulumPeer.resyncPosition(data, data.length, 0, MAGIC);
        assertEquals(1, r);
        assertTrue(r + MAGIC.length > data.length);
    }

    @Test
    void respectsLengthNotArraySize() {
        // Bytes past 'length' are stale buffer capacity and must be ignored
        byte[] data = bytes("QORT-junk-----QORT");
        int length = 14;
        int r = ReticulumPeer.resyncPosition(data, length, 0, MAGIC);
        assertEquals(length - 3, r);
    }

    @Test
    void indexOfFindsPatternFromOffset() {
        byte[] data = bytes("QORTabcQORT");
        assertEquals(0, ReticulumPeer.indexOf(data, data.length, MAGIC, 0));
        assertEquals(7, ReticulumPeer.indexOf(data, data.length, MAGIC, 1));
        assertEquals(-1, ReticulumPeer.indexOf(data, data.length, MAGIC, 8));
    }
}
