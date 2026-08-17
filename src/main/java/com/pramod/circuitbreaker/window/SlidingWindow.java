package com.pramod.circuitbreaker.window;

import com.pramod.circuitbreaker.exception.InvalidConfigurationException;

import java.util.Arrays;

/**
 * Tracks the last {@code capacity} call outcomes and reports the
 * failure rate among them in O(1), via an incrementally-maintained
 * success count rather than rescanning the buffer on every query.
 * When the buffer is full, recording a new outcome overwrites the
 * oldest one; if that overwritten entry was a success, the running
 * count is decremented first so it stays accurate - hand-traced
 * before implementation: capacity 3, sequence F,F,S,S gives a
 * failure rate of 1.000, 1.000, 0.667, then 0.333 after the 4th call
 * overwrites the first F, leaving the true last-3-calls window [F,S,S].
 */
public final class SlidingWindow {

    private final boolean[] outcomes;
    private final int capacity;
    private int index = 0;
    private int size = 0;
    private int successCount = 0;

    public SlidingWindow(int capacity) {
        if (capacity <= 0) {
            throw new InvalidConfigurationException("Sliding window capacity must be positive, got " + capacity);
        }
        this.capacity = capacity;
        this.outcomes = new boolean[capacity];
    }

    public void record(boolean success) {
        if (size == capacity) {
            if (outcomes[index]) {
                successCount--;
            }
        } else {
            size++;
        }
        outcomes[index] = success;
        if (success) {
            successCount++;
        }
        index = (index + 1) % capacity;
    }

    public boolean hasAtLeast(int minimumSamples) {
        return size >= minimumSamples;
    }

    public double failureRate() {
        if (size == 0) {
            return 0.0;
        }
        return 1.0 - ((double) successCount / size);
    }

    public int size() {
        return size;
    }

    public void reset() {
        Arrays.fill(outcomes, false);
        index = 0;
        size = 0;
        successCount = 0;
    }
}
