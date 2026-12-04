package org.luminants.client.rendering.video;

import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FrameQueueTest {
    @Test
    void selectsNewestDueFrameAndRecyclesObsoleteFrames() throws Exception {
        FrameQueue queue = new FrameQueue(3);
        queue.initialize(4);
        byte[] a = queue.acquire();
        byte[] b = queue.acquire();
        byte[] c = queue.acquire();
        queue.publish(0, a);
        queue.publish(33_000, b);
        queue.publish(67_000, c);

        assertNull(queue.newestDue(-1));
        FrameQueue.DecodedFrame selected = queue.newestDue(33_000);
        assertEquals(33_000, selected.pts());
        assertSame(b, selected.rgba());
        assertSame(a, queue.acquire());
        queue.release(selected.rgba());
        assertSame(b, queue.acquire());
        assertTrue(queue.hasReady());
        assertNull(queue.newestDue(66_999));
        assertSame(c, queue.newestDue(67_000).rgba());
        assertFalse(queue.hasReady());
    }

    @Test
    void producerBlocksInsteadOfAllocatingAnExtraFrame() throws Exception {
        FrameQueue queue = new FrameQueue(1);
        queue.initialize(8);
        byte[] first = queue.acquire();
        var executor = Executors.newSingleThreadExecutor();
        var waiting = executor.submit(queue::acquire);
        try {
            assertThrows(TimeoutException.class, () -> waiting.get(50, TimeUnit.MILLISECONDS));
            queue.release(first);
            assertSame(first, waiting.get(2, TimeUnit.SECONDS));
        } finally {
            waiting.cancel(true);
            executor.shutdownNow();
        }
    }
}
