package org.luminants.client.rendering.video;

import java.util.concurrent.ArrayBlockingQueue;

/** Fixed pool shared by one decoder producer and the client thread. */
final class FrameQueue {
    record DecodedFrame(long pts, byte[] rgba) {}

    private final int capacity;
    private final ArrayBlockingQueue<byte[]> free;
    private final ArrayBlockingQueue<DecodedFrame> ready;

    FrameQueue(int capacity) {
        this.capacity = capacity;
        free = new ArrayBlockingQueue<>(capacity);
        ready = new ArrayBlockingQueue<>(capacity);
    }

    void initialize(int frameBytes) {
        for (int i = 0; i < capacity; i++) free.add(new byte[frameBytes]);
    }

    byte[] acquire() throws InterruptedException {
        return free.take();
    }

    void publish(long pts, byte[] rgba) throws InterruptedException {
        ready.put(new DecodedFrame(pts, rgba));
    }

    boolean hasReady() {
        return ready.peek() != null;
    }

    /** Drop obsolete frames; never spend an unbounded amount of time catching up. */
    DecodedFrame newestDue(long elapsed) {
        DecodedFrame newest = null;
        for (int i = 0; i < capacity; i++) {
            DecodedFrame next = ready.peek();
            if (next == null || next.pts > elapsed) break;
            next = ready.poll();
            if (next == null) break;
            if (newest != null) release(newest.rgba);
            newest = next;
        }
        return newest;
    }

    void release(byte[] rgba) {
        free.offer(rgba);
    }

    void clear() {
        ready.clear();
        free.clear();
    }
}
