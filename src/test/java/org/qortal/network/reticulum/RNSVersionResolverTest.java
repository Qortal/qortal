package org.qortal.network.reticulum;

import io.reticulum.identity.Identity;
import io.reticulum.link.Link;
import io.reticulum.link.LinkStatus;
import org.junit.jupiter.api.Test;
import org.qortal.network.reticulum.RNSCommon.PeerAspect;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Which connected peers are asked for their version, and which version they get meanwhile. */
class RNSVersionResolverTest {

    private final RNSPeerRegistry registry = new RNSPeerRegistry();
    private final AnnouncedVersionCache versions = new AnnouncedVersionCache();
    private final List<byte[]> requested = new ArrayList<>();
    private byte[] storedAppData = null;
    private final RNSVersionResolver resolver = new RNSVersionResolver(PeerAspect.BASE, registry, versions,
            hash -> storedAppData, requested::add);

    @Test
    void asksForThePathOfConnectedPeersInBothDirections() {
        Identity in = identity((byte) 0xAA);
        Identity out = identity((byte) 0xBB);
        registry.addIncoming(peer(in, PeerAspect.BASE, LinkStatus.ACTIVE));
        registry.addLinked(peer(out, PeerAspect.BASE, LinkStatus.ACTIVE));

        resolver.resolve();

        assertEquals(2, requested.size());
        assertArrayEquals(RNSPeerRegistry.destinationHash(PeerAspect.BASE, out), requested.get(0));
        assertArrayEquals(RNSPeerRegistry.destinationHash(PeerAspect.BASE, in), requested.get(1));
    }

    @Test
    void skipsOtherAspectsUnidentifiedAndInactivePeers() {
        registry.addIncoming(peer(identity((byte) 1), PeerAspect.DATA, LinkStatus.ACTIVE));
        registry.addIncoming(peer(null, PeerAspect.BASE, LinkStatus.ACTIVE));
        registry.addIncoming(peer(identity((byte) 2), PeerAspect.BASE, LinkStatus.CLOSED));
        registry.addLinked(peer(identity((byte) 3), PeerAspect.BASE, LinkStatus.PENDING));

        resolver.resolve();

        assertTrue(requested.isEmpty());
    }

    @Test
    void usesAnAnnouncedVersionWithoutAsking() {
        Identity remote = identity((byte) 0xAA);
        versions.put(remote, "6.2.0-abc");
        ReticulumPeer peer = peer(remote, PeerAspect.BASE, LinkStatus.ACTIVE);
        registry.addIncoming(peer);

        resolver.resolve();

        verify(peer).setPeersVersionString("6.2.0-abc");
        assertTrue(requested.isEmpty());
    }

    @Test
    void usesTheStoredVersionMeanwhileButStillAsks() {
        storedAppData = RNSAnnounceCodec.encode("6.1.9", null, 0);
        ReticulumPeer peer = peer(identity((byte) 0xAA), PeerAspect.BASE, LinkStatus.ACTIVE);
        registry.addLinked(peer);

        resolver.resolve();

        verify(peer).setPeersVersionString("6.1.9");
        assertEquals(1, requested.size());
    }

    @Test
    void leavesTheVersionUnknownWhenNothingIsStored() {
        ReticulumPeer peer = peer(identity((byte) 0xAA), PeerAspect.BASE, LinkStatus.ACTIVE);
        registry.addIncoming(peer);

        resolver.resolve();

        verify(peer, never()).setPeersVersionString(anyString());
    }

    private static ReticulumPeer peer(Identity identity, PeerAspect aspect, LinkStatus status) {
        Link link = mock(Link.class);
        when(link.getStatus()).thenReturn(status);
        byte[] hash = identity == null ? new byte[16] : RNSPeerRegistry.destinationHash(aspect, identity);
        ReticulumPeer peer = mock(ReticulumPeer.class);
        when(peer.getPeerLink()).thenReturn(link);
        when(peer.getPeerAspect()).thenReturn(aspect);
        when(peer.getServerIdentity()).thenReturn(identity);
        when(peer.getDestinationHash()).thenReturn(hash);
        return peer;
    }

    private static Identity identity(byte fill) {
        byte[] hash = new byte[16];
        Arrays.fill(hash, fill);
        Identity identity = mock(Identity.class);
        when(identity.getHash()).thenReturn(hash);
        return identity;
    }
}
