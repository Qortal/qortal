package org.qortal.network.reticulum;

import io.reticulum.link.Link;
import io.reticulum.link.LinkStatus;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.reticulum.link.LinkStatus.ACTIVE;
import static io.reticulum.link.LinkStatus.CLOSED;
import static io.reticulum.link.LinkStatus.STALE;

/**
 * Closes links that are in use, and tells the remote.
 * <p>
 * Setting a link's status to CLOSED only stops it on this side. The remote keeps it as ACTIVE:
 * its messages are no longer acknowledged, so its next writes stall for 15 s and give up (mainnet
 * test-29: two nodes dropped their incoming DATA links about once a minute, and their peers logged
 * "no window space" 690 times in a day). {@link Link#teardown()} sends the close packet, but it
 * takes the link's monitor and sends through Transport, either of which may block. So it runs on
 * threads of its own, never on the caller's: the Controller's prune pass, a message sender or a
 * Reticulum callback.
 */
@Slf4j
final class RNSLinkCloser {

    private static final int THREADS = 2;
    /** Beyond this many waiting links the remote is not told: closing on this side comes first. */
    private static final int MAX_WAITING = 256;

    private static final ThreadPoolExecutor EXECUTOR = new ThreadPoolExecutor(THREADS, THREADS,
            10L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(MAX_WAITING), runnable -> {
                Thread thread = new Thread(runnable, "RNS-LinkCloser");
                thread.setDaemon(true);
                return thread;
            });

    static {
        EXECUTOR.allowCoreThreadTimeOut(true);
    }

    /** Closes handed in and not finished. The executor's own counts miss a thread just starting. */
    private static final AtomicInteger PENDING_CLOSES = new AtomicInteger();

    private RNSLinkCloser() {
    }

    /**
     * Closes {@code link}, which {@code peer} is done with. Returns at once.
     * <p>
     * Only a link in use (ACTIVE or STALE) has a remote to tell. Any other is just marked CLOSED,
     * as a PENDING link must not go through the library's teardown.
     * <p>
     * The library reports the close back to {@link ReticulumPeer#linkClosed}. That handling is for
     * links that close on their own, so it is claimed here: whoever calls this already takes care
     * of the peer. Not if the peer has moved on to another link, whose own close still counts.
     */
    static void close(ReticulumPeer peer, Link link) {
        if (link == null || link.getStatus() == CLOSED) {
            return;
        }
        if (!inUse(link.getStatus())) {
            link.setStatus(CLOSED);
            return;
        }
        if (peer.getPeerLink() == link) {
            peer.claimClosedLinkHandling();
        }
        PENDING_CLOSES.incrementAndGet();
        try {
            EXECUTOR.execute(() -> {
                try {
                    tearDown(link);
                } finally {
                    PENDING_CLOSES.decrementAndGet();
                }
            });
        } catch (RejectedExecutionException e) {
            PENDING_CLOSES.decrementAndGet();
            link.setStatus(CLOSED);
        }
    }

    private static void tearDown(Link link) {
        try {
            // Checked again: it may have closed, or been handed in twice, while waiting. Under the
            // monitor teardown() takes itself, so that two threads cannot both find it in use.
            synchronized (link) {
                if (inUse(link.getStatus())) {
                    link.teardown();
                }
            }
        } catch (Exception e) {
            log.debug("Could not tell the remote that the link is closed: {}", e.getMessage());
        } finally {
            if (link.getStatus() != CLOSED) {
                link.setStatus(CLOSED);
            }
        }
    }

    private static boolean inUse(LinkStatus status) {
        return status == ACTIVE || status == STALE;
    }

    /** Waits up to {@code timeoutMs} for the closes handed in so far. For shutdown. */
    static void awaitClosed(long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (PENDING_CLOSES.get() > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L);
        }
    }
}
