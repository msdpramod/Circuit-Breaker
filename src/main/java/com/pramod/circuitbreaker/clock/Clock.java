package com.pramod.circuitbreaker.clock;

/** Consistent with the sibling Job Scheduler / Traffic Signal / ATM projects' pattern: a single injectable "now" source avoids real Thread.sleep in tests. */
public interface Clock {
    long millis();
}
