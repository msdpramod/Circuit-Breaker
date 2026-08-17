package com.pramod.circuitbreaker;

import com.pramod.circuitbreaker.breaker.CircuitBreaker;
import com.pramod.circuitbreaker.clock.MutableClock;
import com.pramod.circuitbreaker.exception.CircuitOpenException;
import com.pramod.circuitbreaker.exception.InvalidConfigurationException;
import com.pramod.circuitbreaker.model.State;
import com.pramod.circuitbreaker.window.SlidingWindow;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class CircuitBreakerTest {

    // ---------- SlidingWindow, hand-verified ----------

    @Test
    void slidingWindowShouldOverwriteOldestEntryAndTrackRateCorrectly() {
        SlidingWindow window = new SlidingWindow(3);
        window.record(false);
        assertEquals(1.0, window.failureRate(), 0.0001);
        window.record(false);
        assertEquals(1.0, window.failureRate(), 0.0001);
        window.record(true);
        assertEquals(2.0 / 3.0, window.failureRate(), 0.0001);
        window.record(true); // overwrites the first F - true last-3 window is [F, S, S]
        assertEquals(1.0 / 3.0, window.failureRate(), 0.0001);
    }

    @Test
    void slidingWindowShouldRejectNonPositiveCapacity() {
        assertThrows(InvalidConfigurationException.class, () -> new SlidingWindow(0));
        assertThrows(InvalidConfigurationException.class, () -> new SlidingWindow(-1));
    }

    // ---------- The flagship sliding-window vs consecutive-failure contrast ----------

    @Test
    void intermittentFailuresShouldTripEvenThoughNoLongConsecutiveStreakExists() {
        MutableClock clock = new MutableClock(0);
        // minCalls == windowSize so evaluation is deferred until all 10 calls are in.
        CircuitBreaker breaker = new CircuitBreaker(10, 0.5, 10, 5000, 2, 2, clock);
        boolean[] sequence = {false, false, false, false, true, false, false, false, false, true}; // 8 failures, 2 successes

        int longestStreak = 0;
        int currentStreak = 0;
        for (boolean success : sequence) {
            try {
                breaker.execute(() -> {
                    if (!success) throw new RuntimeException("down");
                    return "ok";
                });
                currentStreak = 0;
            } catch (RuntimeException e) {
                currentStreak++;
                longestStreak = Math.max(longestStreak, currentStreak);
            }
        }

        assertEquals(4, longestStreak, "longest consecutive failure run should be 4, not enough to trip a naive 5-in-a-row rule");
        assertEquals(State.OPEN, breaker.state(), "but the sliding window's 80% aggregate rate should have tripped it");
    }

    // ---------- Regression test for the success-blind-spot bug caught during development ----------

    @Test
    void aSuccessThatFirstReachesTheMinimumSampleCountShouldStillTriggerEvaluation() {
        MutableClock clock = new MutableClock(0);
        CircuitBreaker breaker = new CircuitBreaker(10, 0.5, 5, 5000, 2, 2, clock);
        // 4 failures, then a SUCCESS as the 5th call - exactly when minCalls is first reached.
        for (int i = 0; i < 4; i++) {
            try {
                breaker.execute(() -> { throw new RuntimeException("down"); });
            } catch (RuntimeException ignored) {
            }
        }
        assertEquals(State.CLOSED, breaker.state(), "not enough samples yet");

        breaker.execute(() -> "ok"); // the 5th call, a success, but window is now [F,F,F,F,S] = 80% failure

        assertEquals(State.OPEN, breaker.state(),
                "a success landing exactly at the minimum sample count must still trigger evaluation of the aggregate rate");
    }

    // ---------- Full state cycle ----------

    @Test
    void closedShouldTripToOpenOnceThresholdAndMinimumSamplesAreMet() {
        MutableClock clock = new MutableClock(0);
        CircuitBreaker breaker = new CircuitBreaker(5, 0.5, 5, 1000, 2, 2, clock);
        for (int i = 0; i < 5; i++) {
            try {
                breaker.execute(() -> { throw new RuntimeException("down"); });
            } catch (RuntimeException ignored) {
            }
        }
        assertEquals(State.OPEN, breaker.state());
    }

    @Test
    void openShouldRejectCallsImmediatelyWithoutAttemptingTheOperation() {
        MutableClock clock = new MutableClock(0);
        CircuitBreaker breaker = new CircuitBreaker(5, 0.5, 5, 1000, 2, 2, clock);
        for (int i = 0; i < 5; i++) {
            try {
                breaker.execute(() -> { throw new RuntimeException("down"); });
            } catch (RuntimeException ignored) {
            }
        }

        AtomicInteger attemptCount = new AtomicInteger();
        assertThrows(CircuitOpenException.class, () -> breaker.execute(() -> {
            attemptCount.incrementAndGet();
            return "should not run";
        }));
        assertEquals(0, attemptCount.get(), "the operation itself must never be attempted while OPEN");
    }

    @Test
    void openShouldTransitionToHalfOpenOnlyAfterCoolDownElapses() {
        MutableClock clock = new MutableClock(0);
        CircuitBreaker breaker = new CircuitBreaker(5, 0.5, 5, 1000, 2, 2, clock);
        for (int i = 0; i < 5; i++) {
            try {
                breaker.execute(() -> { throw new RuntimeException("down"); });
            } catch (RuntimeException ignored) {
            }
        }

        clock.advance(999);
        assertEquals(State.OPEN, breaker.state(), "cool-down hasn't fully elapsed yet");

        clock.advance(1);
        assertEquals(State.HALF_OPEN, breaker.state(), "cool-down has now elapsed");
    }

    @Test
    void halfOpenShouldCloseAfterEnoughConsecutiveSuccesses() {
        MutableClock clock = new MutableClock(0);
        CircuitBreaker breaker = new CircuitBreaker(5, 0.5, 5, 1000, 3, 2, clock);
        for (int i = 0; i < 5; i++) {
            try {
                breaker.execute(() -> { throw new RuntimeException("down"); });
            } catch (RuntimeException ignored) {
            }
        }
        clock.advance(1000);

        breaker.execute(() -> "trial 1");
        assertEquals(State.HALF_OPEN, breaker.state());
        breaker.execute(() -> "trial 2");
        assertEquals(State.CLOSED, breaker.state());
    }

    @Test
    void halfOpenShouldReopenImmediatelyOnAnyTrialFailure() {
        MutableClock clock = new MutableClock(0);
        CircuitBreaker breaker = new CircuitBreaker(5, 0.5, 5, 1000, 3, 5, clock);
        for (int i = 0; i < 5; i++) {
            try {
                breaker.execute(() -> { throw new RuntimeException("down"); });
            } catch (RuntimeException ignored) {
            }
        }
        clock.advance(1000);

        breaker.execute(() -> "trial 1 succeeds");
        assertEquals(State.HALF_OPEN, breaker.state());

        try {
            breaker.execute(() -> { throw new RuntimeException("still down"); });
        } catch (RuntimeException ignored) {
        }
        assertEquals(State.OPEN, breaker.state(), "a single trial failure should immediately reopen the circuit");
    }

    // ---------- Validation ----------

    @Test
    void shouldRejectInvalidConfiguration() {
        MutableClock clock = new MutableClock(0);
        assertThrows(InvalidConfigurationException.class, () -> new CircuitBreaker(5, 0.0, 5, 1000, 2, 2, clock));
        assertThrows(InvalidConfigurationException.class, () -> new CircuitBreaker(5, 1.5, 5, 1000, 2, 2, clock));
        assertThrows(InvalidConfigurationException.class, () -> new CircuitBreaker(5, 0.5, 0, 1000, 2, 2, clock));
        assertThrows(InvalidConfigurationException.class, () -> new CircuitBreaker(5, 0.5, 5, 1000, 0, 2, clock));
        assertThrows(InvalidConfigurationException.class, () -> new CircuitBreaker(5, 0.5, 5, 1000, 2, 0, clock));
    }

    // ---------- Concurrency: exactly maxTrialCalls get through in HALF_OPEN ----------

    @Test
    void halfOpenShouldAdmitExactlyTheTrialLimitUnderConcurrentLoad() throws Exception {
        MutableClock clock = new MutableClock(0);
        CircuitBreaker breaker = new CircuitBreaker(5, 0.5, 5, 1000, 3, 5, clock);
        for (int i = 0; i < 5; i++) {
            try {
                breaker.execute(() -> { throw new RuntimeException("down"); });
            } catch (RuntimeException ignored) {
            }
        }
        clock.advance(1000);

        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger acceptedCount = new AtomicInteger();
        AtomicInteger rejectedCount = new AtomicInteger();
        int callerCount = 10;
        ExecutorService executor = Executors.newFixedThreadPool(callerCount);
        CountDownLatch startSignal = new CountDownLatch(1);

        try {
            java.util.List<Future<?>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < callerCount; i++) {
                futures.add(executor.submit(() -> {
                    startSignal.await();
                    try {
                        breaker.execute(() -> {
                            acceptedCount.incrementAndGet();
                            awaitUninterruptibly(release);
                            return "trial";
                        });
                    } catch (CircuitOpenException e) {
                        rejectedCount.incrementAndGet();
                    }
                    return null;
                }));
            }
            startSignal.countDown();

            // give the accepted trials time to actually reach the blocking point
            long deadline = System.currentTimeMillis() + 2000;
            while (acceptedCount.get() + rejectedCount.get() < callerCount && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }

            assertEquals(3, acceptedCount.get());
            assertEquals(7, rejectedCount.get());

            release.countDown();
            for (Future<?> f : futures) {
                f.get(2, TimeUnit.SECONDS);
            }
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    // ---------- The lock-scope design decision ----------

    @Test
    void aSlowInFlightCallShouldNotBlockOtherConcurrentClosedStateCalls() throws Exception {
        MutableClock clock = new MutableClock(0);
        CircuitBreaker breaker = new CircuitBreaker(10, 0.9, 5, 1000, 2, 2, clock);

        CountDownLatch slowCallStarted = new CountDownLatch(1);
        CountDownLatch slowCallShouldFinish = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            Future<?> slowCall = executor.submit(() -> breaker.execute(() -> {
                slowCallStarted.countDown();
                awaitUninterruptibly(slowCallShouldFinish);
                return "slow result";
            }));

            slowCallStarted.await();

            // A second, fast call should complete quickly even though the first is still in flight.
            Future<String> fastCall = executor.submit(() -> breaker.execute(() -> "fast result"));
            String result = fastCall.get(500, TimeUnit.MILLISECONDS);
            assertEquals("fast result", result);

            slowCallShouldFinish.countDown();
            slowCall.get(2, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    private void awaitUninterruptibly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
