package org.qortal.test.network;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.qortal.controller.arbitrary.ArbitraryDataFileListManager;
import org.qortal.data.network.PeerData;
import org.qortal.network.NetworkData;
import org.qortal.network.Peer;
import org.qortal.network.PeerAddress;
import org.qortal.network.message.Message;
import org.qortal.repository.DataException;
import org.qortal.test.common.Common;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class NetworkDataRequestTests extends Common {

    private static final byte[] SIGNATURE = new byte[64];

    private final NetworkData networkData = NetworkData.getInstance();
    private final List<Peer> connectedPeers = new ArrayList<>();
    private final List<Peer> askedPeers = new ArrayList<>();

    @Before
    public void beforeTest() throws DataException {
        Common.useDefaultSettings();
    }

    @After
    public void afterTest() {
        // Also removes them from the handshaked peers
        this.connectedPeers.forEach(this.networkData::removeConnectedPeer);
    }

    @Test
    public void testRequestGoesToRightPeerWithSameHost() {
        this.connect("192.0.2.1:12394", true);
        Peer second = this.connect("192.0.2.1:22394", true);

        this.networkData.requestDataFromPeer("192.0.2.1:22394", SIGNATURE);
        assertEquals(Collections.singletonList(second), this.askedPeers);
        assertSame(second, this.askedPeers.get(0));
    }

    @Test
    public void testNoRequestBeforeHandshakeWithSameHost() {
        this.connect("192.0.2.1:12394", true);
        this.connect("192.0.2.1:22394", false);

        assertFalse(this.networkData.requestDataFromPeer("192.0.2.1:22394", SIGNATURE));
        assertTrue(this.askedPeers.isEmpty());
    }

    private Peer connect(String address, boolean isHandshaked) {
        Peer peer = new Peer(new PeerData(PeerAddress.fromString(address)), Peer.NETWORKDATA) {
            @Override
            public boolean sendMessage(Message message) {
                askedPeers.add(this);
                // Forget the request, so that nothing waits for the reply
                ArbitraryDataFileListManager.getInstance().arbitraryDataFileListRequests.remove(message.getId());
                return true;
            }
        };

        this.networkData.addConnectedPeer(peer);
        if (isHandshaked) {
            this.networkData.addHandshakedPeer(peer);
        }
        this.connectedPeers.add(peer);
        return peer;
    }

}
