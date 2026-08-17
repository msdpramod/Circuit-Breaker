package com.pramod.circuitbreaker.clock;

public final class SystemClock implements Clock {
    @Override
    public long millis() {
        return System.currentTimeMillis();
    }
}
