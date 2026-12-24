package org.qortal.test.network;

import org.junit.Before;
import org.junit.Test;
import org.qortal.data.network.PeerData;
import org.qortal.network.Peer;
import org.qortal.network.PeerAddress;
import org.qortal.network.PeerList;
import org.qortal.repository.DataException;
import org.qortal.test.common.Common;

import java.util.Arrays;

import static org.junit.Assert.*;

public class PeerListTests extends Common {

    private Peer first;
    private Peer second;
    private Peer other;
    private PeerList peerList;

    @Before
    public void beforeTest() throws DataException {
        Common.useDefaultSettings();

        // Two nodes behind the same IP address, and one elsewhere
        this.first = createPeer("192.0.2.1:12394");
        this.second = createPeer("192.0.2.1:22394");
        this.other = createPeer("node.example.com:12394");
        this.peerList = new PeerList(Arrays.asList(this.first, this.second, this.other));
    }

    @Test
    public void testPeersWithSameHostAreFoundByPort() {
        assertSame(this.first, this.peerList.get(PeerAddress.fromString("192.0.2.1:12394")));
        assertSame(this.second, this.peerList.get(PeerAddress.fromString("192.0.2.1:22394")));

        assertSame(this.first, this.peerList.get(new PeerData(PeerAddress.fromString("192.0.2.1:12394"))));
        assertSame(this.second, this.peerList.get(new PeerData(PeerAddress.fromString("192.0.2.1:22394"))));
    }

    @Test
    public void testUnknownPortFallsBackToHost() {
        // Inbound connections come from a port that differs from the peer's listen port
        PeerAddress unknownPort = PeerAddress.fromString("192.0.2.1:54321");

        assertSame(this.first, this.peerList.get(unknownPort));
        assertSame(this.first, this.peerList.get(new PeerData(unknownPort)));
        assertTrue(this.peerList.contains(unknownPort));
        assertTrue(this.peerList.contains(new PeerData(unknownPort)));
    }

    @Test
    public void testHostIsCaseInsensitive() {
        assertSame(this.other, this.peerList.get(PeerAddress.fromString("Node.Example.COM:12394")));
        assertSame(this.other, this.peerList.get(PeerAddress.fromString("Node.Example.COM:54321")));
    }

    @Test
    public void testUnknownHostIsNotFound() {
        PeerAddress unknownHost = PeerAddress.fromString("192.0.2.2:12394");

        assertNull(this.peerList.get(unknownHost));
        assertNull(this.peerList.get(new PeerData(unknownHost)));
        assertFalse(this.peerList.contains(unknownHost));
        assertNull(new PeerList().get(unknownHost));
    }

    @Test
    public void testFirstPeerIsKeptForSameAddress() {
        Peer duplicate = createPeer("192.0.2.1:12394");
        PeerList withDuplicate = new PeerList(Arrays.asList(this.first, duplicate));

        assertEquals(2, withDuplicate.size());
        assertSame(this.first, withDuplicate.get(PeerAddress.fromString("192.0.2.1:12394")));
    }

    private static Peer createPeer(String address) {
        return new Peer(new PeerData(PeerAddress.fromString(address)), Peer.NETWORKDATA);
    }

}
