package org.qortal.network.reticulum;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Version reported for a mesh peer before and after its announce has been seen (the peer list
 * showed current nodes as "6.1.0" while their version was simply not known yet).
 */
class ReticulumPeerVersionTest {

    private final ReticulumPeer peer = mock(ReticulumPeer.class, Mockito.CALLS_REAL_METHODS);

    @Test
    void versionIsReportedAsUnknownBeforeTheAnnounce() {
        assertEquals("unknown", peer.getPeersVersionString());
    }

    @Test
    void unknownVersionStaysBelowTheMinimumPeerVersion() {
        // Unchanged: the numeric gate keeps the 6.1.0 floor
        assertEquals(0x600010000L, peer.getPeersVersion());
        assertTrue(peer.isAtLeastVersion("6.1.0"));
        assertFalse(peer.isAtLeastVersion("6.1.6"));
    }

    @Test
    void announcedVersionIsReportedAsIs() {
        peer.setPeersVersionString("6.2.0-0eeca9c");

        assertEquals("6.2.0-0eeca9c", peer.getPeersVersionString());
        assertTrue(peer.isAtLeastVersion("6.1.6"));
    }
}
