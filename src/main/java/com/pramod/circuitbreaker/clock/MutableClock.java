package com.pramod.circuitbreaker.clock;

public final class MutableClock implements Clock {
    private long currentMillis;

    public MutableClock(long initialMillis) {
        this.currentMillis = initialMillis;
    }

    @Override
    public synchronized long millis() {
        return currentMillis;
    }

    public synchronized void advance(long millis) {
        currentMillis += millis;
    }
}
