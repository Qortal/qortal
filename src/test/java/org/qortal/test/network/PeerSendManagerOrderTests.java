package org.qortal.test.network;

import org.junit.Test;
import org.qortal.network.MessageFactory;
import org.qortal.network.PeerSendManager;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.PriorityBlockingQueue;

import static org.junit.Assert.assertSame;

/**
 * Order of PeerSendManager's queue: priority first, then the time queued, and
 * messages queued in the same millisecond leave in the order they were queued.
 */
public class PeerSendManagerOrderTests {

    private static final long SAME_MILLISECOND = 1_000_000L;

    @Test
    public void sameMillisecondMessagesLeaveInQueueOrder() throws Exception {
        PriorityBlockingQueue<Object> queue = new PriorityBlockingQueue<>();
        List<Object> queued = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            Object message = timedMessage(PeerSendManager.NO_PRIORITY, "hash" + i, SAME_MILLISECOND);
            queued.add(message);
            queue.add(message);
        }

        for (Object expected : queued) {
            assertSame(expected, queue.poll());
        }
    }

    @Test
    public void priorityStillComesFirst() throws Exception {
        PriorityBlockingQueue<Object> queue = new PriorityBlockingQueue<>();
        List<Object> low = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Object message = timedMessage(PeerSendManager.NO_PRIORITY, "low" + i, SAME_MILLISECOND);
            low.add(message);
            queue.add(message);
        }
        Object high = timedMessage(PeerSendManager.HIGH_PRIORITY, "high", SAME_MILLISECOND);
        queue.add(high);

        assertSame(high, queue.poll());
        for (Object expected : low) {
            assertSame(expected, queue.poll());
        }
    }

    @Test
    public void earlierTimestampStillComesFirst() throws Exception {
        PriorityBlockingQueue<Object> queue = new PriorityBlockingQueue<>();
        Object queuedFirst = timedMessage(PeerSendManager.NO_PRIORITY, "first", SAME_MILLISECOND + 1);
        Object queuedSecond = timedMessage(PeerSendManager.NO_PRIORITY, "second", SAME_MILLISECOND);
        queue.add(queuedFirst);
        queue.add(queuedSecond);

        assertSame(queuedSecond, queue.poll());
        assertSame(queuedFirst, queue.poll());
    }

    /** A PeerSendManager.TimedMessage (private) with its timestamp set, so ties are certain. */
    private static Object timedMessage(int priority, String hash58, long timestamp) throws Exception {
        Class<?> type = Class.forName(PeerSendManager.class.getName() + "$TimedMessage");
        Constructor<?> constructor = type.getDeclaredConstructor(MessageFactory.class, int.class, String.class);
        constructor.setAccessible(true);
        MessageFactory factory = () -> null;
        Object message = constructor.newInstance(factory, priority, hash58);

        Field field = type.getDeclaredField("timestamp");
        field.setAccessible(true);
        field.setLong(message, timestamp);
        return message;
    }
}
