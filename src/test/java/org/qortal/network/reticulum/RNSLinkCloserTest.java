package org.qortal.network.reticulum;

import io.reticulum.link.Link;
import io.reticulum.link.LinkStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** {@link RNSLinkCloser}: the remote is told, the caller never waits, and the link always closes. */
@Timeout(20)
class RNSLinkCloserTest {

    private final ReticulumPeer peer = mock(ReticulumPeer.class);

    @Test
    void tellsTheRemoteWhenTheLinkIsInUse() throws InterruptedException {
        for (LinkStatus status : new LinkStatus[] { LinkStatus.ACTIVE, LinkStatus.STALE }) {
            Link link = link(status);

            RNSLinkCloser.close(peer, link);
            RNSLinkCloser.awaitClosed(5_000L);

            verify(link).teardown();
            assertEquals(LinkStatus.CLOSED, link.getStatus());
        }
    }

    @Test
    void onlyMarksALinkThatIsNotInUse() throws InterruptedException {
        // teardown() of a PENDING link would set off Transport's path expiry
        for (LinkStatus status : new LinkStatus[] { LinkStatus.PENDING, LinkStatus.HANDSHAKE }) {
            Link link = link(status);

            RNSLinkCloser.close(peer, link);

            assertEquals(LinkStatus.CLOSED, link.getStatus(), "must be closed on return");
            RNSLinkCloser.awaitClosed(5_000L);
            verify(link, never()).teardown();
        }
    }

    @Test
    void ignoresAMissingOrClosedLink() throws InterruptedException {
        Link closed = link(LinkStatus.CLOSED);

        RNSLinkCloser.close(peer, null);
        RNSLinkCloser.close(peer, closed);
        RNSLinkCloser.awaitClosed(5_000L);

        verify(closed, never()).teardown();
        verify(closed, never()).setStatus(any());
        verify(peer, never()).claimClosedLinkHandling();
    }

    @Test
    void doesNotMakeTheCallerWaitAndTearsDownOnce() throws InterruptedException {
        Link link = link(LinkStatus.ACTIVE);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
            release.await();
            link.setStatus(LinkStatus.CLOSED);
            return null;
        }).when(link).teardown();
        Link other = link(LinkStatus.ACTIVE);
        doAnswer(call -> {
            release.await();
            other.setStatus(LinkStatus.CLOSED);
            return null;
        }).when(other).teardown();

        // Both threads are now busy, so the repeat below waits in the queue. Were close() to
        // block, this test would never get to the release.
        RNSLinkCloser.close(peer, link);
        RNSLinkCloser.close(peer, other);
        RNSLinkCloser.close(peer, link);
        release.countDown();
        RNSLinkCloser.awaitClosed(5_000L);

        verify(link, times(1)).teardown();
        assertEquals(LinkStatus.CLOSED, other.getStatus());
    }

    @Test
    void closesTheLinkEvenIfTheRemoteCannotBeTold() throws InterruptedException {
        Link link = link(LinkStatus.ACTIVE);
        doAnswer(call -> {
            throw new IllegalStateException("no interface");
        }).when(link).teardown();

        RNSLinkCloser.close(peer, link);
        RNSLinkCloser.awaitClosed(5_000L);

        assertEquals(LinkStatus.CLOSED, link.getStatus());
    }

    @Test
    void claimsTheCloseHandlingOfThePeersOwnLinkOnly() throws InterruptedException {
        Link own = link(LinkStatus.ACTIVE);
        Link earlier = link(LinkStatus.ACTIVE);
        when(peer.getPeerLink()).thenReturn(own);

        RNSLinkCloser.close(peer, earlier);
        verify(peer, never()).claimClosedLinkHandling();

        RNSLinkCloser.close(peer, own);
        verify(peer).claimClosedLinkHandling();
        RNSLinkCloser.awaitClosed(5_000L);
    }

    @Test
    void awaitClosedGivesUpAfterItsTimeout() throws InterruptedException {
        Link link = link(LinkStatus.ACTIVE);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
            release.await();
            return null;
        }).when(link).teardown();
        RNSLinkCloser.close(peer, link);

        long start = System.nanoTime();
        RNSLinkCloser.awaitClosed(100L);
        long waitedMs = (System.nanoTime() - start) / 1_000_000;
        release.countDown();

        assertTrue(waitedMs >= 90 && waitedMs < 5_000, "waited " + waitedMs + " ms");
        RNSLinkCloser.awaitClosed(5_000L);
    }

    /** A Link stub that keeps its status; teardown() closes it, as the library's does. */
    static Link link(LinkStatus initial) {
        Link link = mock(Link.class);
        AtomicReference<LinkStatus> status = new AtomicReference<>(initial);
        when(link.getStatus()).thenAnswer(call -> status.get());
        doAnswer(call -> {
            status.set(call.getArgument(0));
            return null;
        }).when(link).setStatus(any());
        doAnswer(call -> {
            status.set(LinkStatus.CLOSED);
            return null;
        }).when(link).teardown();
        return link;
    }
}
