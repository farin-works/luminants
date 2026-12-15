package org.luminants.client.ui.core;

/** Read-only clock seam for repeatable UI motion tests and paused game frames. */
@FunctionalInterface
public interface MonotonicClock {
    long nanoTime();

    static MonotonicClock system() { return System::nanoTime; }
}
