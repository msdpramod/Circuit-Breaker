package com.pramod.circuitbreaker;

import com.pramod.circuitbreaker.breaker.CircuitBreaker;
import com.pramod.circuitbreaker.clock.MutableClock;
import com.pramod.circuitbreaker.exception.CircuitOpenException;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Run with: java -cp out com.pramod.circuitbreaker.CircuitBreakerApplication
 */
public final class CircuitBreakerApplication {

    public static void main(String[] args) throws Exception {
        System.out.println("--- Sliding window catches an intermittent 80%-failure pattern a 'consecutive' rule would miss ---");
        MutableClock clock = new MutableClock(0);
        // minCalls == windowSize here so evaluation is deliberately deferred until all 10 calls are in,
        // matching the illustration exactly rather than letting the breaker trip mid-sequence.
        CircuitBreaker breaker = new CircuitBreaker(10, 0.5, 10, 5000, 2, 2, clock);
        boolean[] sequence = {false, false, false, false, true, false, false, false, false, true}; // F,F,F,F,S,F,F,F,F,S
        int longestConsecutiveFailures = 0;
        int currentStreak = 0;
        for (boolean success : sequence) {
            try {
                breaker.execute(() -> {
                    if (!success) throw new RuntimeException("simulated failure");
                    return "ok";
                });
                currentStreak = 0;
            } catch (RuntimeException e) {
                currentStreak++;
                longestConsecutiveFailures = Math.max(longestConsecutiveFailures, currentStreak);
            }
        }
        System.out.println("Longest consecutive-failure streak in this sequence: " + longestConsecutiveFailures
                + " (a naive 'trip after 5 in a row' rule would NEVER have tripped)");
        System.out.println("Actual breaker state after the same 10 calls (80% failure rate over the window): " + breaker.state());

        System.out.println("\n--- Full state cycle: CLOSED -> OPEN -> HALF_OPEN -> CLOSED ---");
        MutableClock clock2 = new MutableClock(0);
        CircuitBreaker cycle = new CircuitBreaker(5, 0.5, 5, 1000, 2, 2, clock2);
        for (int i = 0; i < 5; i++) {
            try {
                cycle.execute(() -> { throw new RuntimeException("down"); });
            } catch (RuntimeException ignored) {
            }
        }
        System.out.println("After 5/5 failures: " + cycle.state());

        try {
            cycle.execute(() -> "should fail fast");
        } catch (CircuitOpenException e) {
            System.out.println("Call while OPEN: rejected immediately - " + e.getMessage());
        }

        clock2.advance(1000); // cool-down elapses
        cycle.execute(() -> "trial 1 succeeds");
        System.out.println("After cool-down + 1st successful trial: " + cycle.state());
        cycle.execute(() -> "trial 2 succeeds");
        System.out.println("After 2nd successful trial (successesToClose=2): " + cycle.state());

        System.out.println("\n--- HALF_OPEN trial limit under concurrency: exactly maxTrialCalls get through ---");
        MutableClock clock3 = new MutableClock(0);
        CircuitBreaker limited = new CircuitBreaker(5, 0.5, 5, 1000, 3, 5, clock3);
        for (int i = 0; i < 5; i++) {
            try {
                limited.execute(() -> { throw new RuntimeException("down"); });
            } catch (RuntimeException ignored) {
            }
        }
        clock3.advance(1000);

        CountDownLatch releaseLatch = new CountDownLatch(1);
        AtomicInteger acceptedCount = new AtomicInteger();
        AtomicInteger rejectedCount = new AtomicInteger();
        ExecutorService executor = Executors.newFixedThreadPool(10);
        CountDownLatch startSignal = new CountDownLatch(1);
        for (int i = 0; i < 10; i++) {
            executor.submit(() -> {
                try {
                    startSignal.await();
                    limited.execute(() -> {
                        acceptedCount.incrementAndGet();
                        try {
                            releaseLatch.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return "trial";
                    });
                } catch (CircuitOpenException e) {
                    rejectedCount.incrementAndGet();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        }
        startSignal.countDown();
        Thread.sleep(300);
        System.out.println("10 concurrent calls while HALF_OPEN with trial limit 3: accepted="
                + acceptedCount.get() + ", rejected=" + rejectedCount.get());
        releaseLatch.countDown();
        executor.shutdown();
        executor.awaitTermination(2, TimeUnit.SECONDS);
    }
}
