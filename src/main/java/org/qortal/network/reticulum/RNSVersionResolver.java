package org.qortal.network.reticulum;

import io.reticulum.identity.Identity;
import io.reticulum.link.Link;
import lombok.extern.slf4j.Slf4j;
import org.qortal.network.reticulum.RNSCommon.PeerAspect;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

import static io.reticulum.link.LinkStatus.ACTIVE;
import static org.apache.commons.codec.binary.Hex.encodeHexString;

/**
 * Finds the version of connected peers whose announce has not been heard.
 * <p>
 * A peer of unknown version fails the minPeerVersion check and takes no part in chain sync. Waiting
 * for its next announce is not enough: transport nodes stop passing on destinations that announce
 * often (Python RNS: about once an hour by default), while they do answer path requests, and the
 * answer is the peer's latest announce. So ask for a path, for inbound and outbound peers alike.
 * Until the answer arrives, the version from the last stored announce is used.
 * <p>
 * {@link #resolve()} calls into Reticulum and may block, so it belongs on a runner's reconnect
 * executor, never on a callback or Controller thread.
 */
@Slf4j
final class RNSVersionResolver {

    private final PeerAspect aspect;
    private final RNSPeerRegistry registry;
    private final AnnouncedVersionCache versions;
    /** Destination hash → appData of the last announce Reticulum has stored, or null. */
    private final Function<byte[], byte[]> storedAppData;
    private final Consumer<byte[]> requestPath;

    RNSVersionResolver(PeerAspect aspect, RNSPeerRegistry registry, AnnouncedVersionCache versions,
                       Function<byte[], byte[]> storedAppData, Consumer<byte[]> requestPath) {
        this.aspect = aspect;
        this.registry = registry;
        this.versions = versions;
        this.storedAppData = storedAppData;
        this.requestPath = requestPath;
    }

    void resolve() {
        resolve(registry.linked());
        resolve(registry.incoming());
    }

    private void resolve(List<ReticulumPeer> peers) {
        for (ReticulumPeer peer : peers) {
            Link link = peer.getPeerLink();
            Identity identity = peer.getServerIdentity();   // null until an inbound peer identifies
            if (peer.getPeerAspect() != aspect || identity == null || link == null || link.getStatus() != ACTIVE) {
                continue;
            }
            String announced = versions.get(identity);
            if (announced != null) {
                // Heard for the other aspect, or before this peer was created
                if (!peer.isVersionKnown()) {
                    peer.setPeersVersionString(announced);
                }
                continue;
            }

            byte[] destinationHash = RNSPeerRegistry.destinationHash(aspect, identity);
            if (!peer.isVersionKnown()) {
                byte[] appData = storedAppData.apply(destinationHash);
                String stored = appData == null ? null : RNSAnnounceCodec.decode(appData).getVersion();
                if (stored != null) {
                    peer.setPeersVersionString(stored);
                }
            }
            // Also with a stored version: the peer may have been updated since
            log.debug("{}: no announce heard from connected peer {}, requesting path",
                    aspect, encodeHexString(destinationHash));
            requestPath.accept(destinationHash);
        }
    }
}
