package org.qortal.network.reticulum;

import io.reticulum.identity.Identity;
import io.reticulum.link.Link;
import io.reticulum.link.LinkStatus;
import org.junit.jupiter.api.Test;
import org.qortal.network.reticulum.RNSCommon.PeerAspect;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Removing peers: an evicted incoming peer's remote is told, and the end of a link we initiated
 * reaches the reconnect policy exactly once.
 */
class RNSPeerLifecycleTest {

    private final RNSPeerRegistry registry = new RNSPeerRegistry();
    private final List<String> linkEnds = new ArrayList<>();
    private boolean shuttingDown = false;

    private final RNSPeerLifecycle lifecycle = new RNSPeerLifecycle(registry, null,
            () -> shuttingDown, aspect -> { }, (hash, aspect) -> { },
            (hash, aspect, usefulMs) -> {
                linkEnds.add(hash + " " + aspect + " " + usefulMs);
                return 0L;
            },
            new AnnouncedVersionCache(), new byte[4]);

    @Test
    void tellsTheRemoteOfARemovedIncomingPeer() throws InterruptedException {
        Link link = RNSLinkCloserTest.link(LinkStatus.ACTIVE);
        ReticulumPeer peer = incomingPeer(link, null);
        registry.addIncoming(peer);

        lifecycle.removeIncomingPeer(peer);
        RNSLinkCloser.awaitClosed(5_000L);

        verify(link).teardown();
        assertTrue(registry.incoming().isEmpty());
        assertTrue(linkEnds.isEmpty(), "only links we initiate count towards reconnecting");
    }

    @Test
    void tellsTheRemoteOfASupersededIncomingPeer() throws InterruptedException {
        Identity remote = mock(Identity.class);
        when(remote.getHash()).thenReturn(new byte[16]);
        Link oldLink = RNSLinkCloserTest.link(LinkStatus.ACTIVE);
        Link newLink = RNSLinkCloserTest.link(LinkStatus.ACTIVE);

        lifecycle.addIncomingPeer(incomingPeer(oldLink, remote));
        lifecycle.addIncomingPeer(incomingPeer(newLink, remote));
        RNSLinkCloser.awaitClosed(5_000L);

        verify(oldLink).teardown();
        assertEquals(LinkStatus.ACTIVE, newLink.getStatus());
    }

    @Test
    void recordsTheEndOfALinkOnceHoweverOftenThePeerIsRemoved() {
        ReticulumPeer peer = linkedPeer(30_000L);
        registry.addLinked(peer);

        lifecycle.removeLinkedPeer(peer);
        lifecycle.removeLinkedPeer(peer);

        assertEquals(List.of("0102 DATA 30000"), linkEnds);
    }

    @Test
    void doesNotRecordALinkThatNeverEstablished() {
        ReticulumPeer peer = linkedPeer(-1L);
        registry.addLinked(peer);

        lifecycle.removeLinkedPeer(peer);

        assertTrue(linkEnds.isEmpty());
        assertTrue(registry.linked().isEmpty());
    }

    @Test
    void doesNotRecordLinksWeCloseForShutdown() {
        ReticulumPeer peer = linkedPeer(30_000L);
        registry.addLinked(peer);
        shuttingDown = true;

        lifecycle.removeLinkedPeer(peer);

        assertTrue(linkEnds.isEmpty());
    }

    private static ReticulumPeer linkedPeer(long usefulMs) {
        ReticulumPeer peer = mock(ReticulumPeer.class);
        when(peer.getDestinationHash()).thenReturn(new byte[] { 1, 2 });
        when(peer.getPeerAspect()).thenReturn(PeerAspect.DATA);
        when(peer.usefulLinkMs()).thenReturn(usefulMs);
        return peer;
    }

    private static ReticulumPeer incomingPeer(Link link, Identity identity) {
        ReticulumPeer peer = mock(ReticulumPeer.class);
        when(peer.getPeerLink()).thenReturn(link);
        when(peer.getPeerAspect()).thenReturn(PeerAspect.DATA);
        when(peer.getServerIdentity()).thenReturn(identity);
        return peer;
    }
}
