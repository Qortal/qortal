package org.qortal.network.reticulum;

import io.reticulum.link.Link;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.lang.reflect.Field;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** {@link ReticulumPeer#usefulLinkMs}: up to the last packet received, not up to now. */
class ReticulumPeerLinkLifeTest {

    private final ReticulumPeer peer = mock(ReticulumPeer.class, Mockito.CALLS_REAL_METHODS);
    private final Link link = mock(Link.class);

    @Test
    void endsWithTheLastPacketReceived() throws Exception {
        long hourAgo = System.currentTimeMillis() - 3_600_000L;
        set("peerLink", link);
        set("linkEstablishedTime", hourAgo);
        when(link.getLastInbound()).thenReturn(Instant.ofEpochMilli(hourAgo + 29_000L));

        assertEquals(29_000L, peer.usefulLinkMs());
    }

    @Test
    void isNeverNegativeForALinkThatReceivedNothing() throws Exception {
        long now = System.currentTimeMillis();
        set("peerLink", link);
        set("linkEstablishedTime", now);
        when(link.getLastInbound()).thenReturn(Instant.ofEpochMilli(now - 200L));

        assertEquals(0L, peer.usefulLinkMs());
    }

    @Test
    void isMinusOneForALinkThatNeverEstablished() throws Exception {
        set("peerLink", link);
        set("linkEstablishedTime", -1L);

        assertEquals(-1L, peer.usefulLinkMs());
    }

    @Test
    void lastsUntilNowIfTheLastPacketIsUnknown() throws Exception {
        set("linkEstablishedTime", System.currentTimeMillis() - 60_000L);

        assertTrue(peer.usefulLinkMs() >= 60_000L);
    }

    private void set(String field, Object value) throws Exception {
        Field f = ReticulumPeer.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(peer, value);
    }
}
