package com.pramod.circuitbreaker;

import com.pramod.circuitbreaker.breaker.CircuitBreaker;
import com.pramod.circuitbreaker.clock.MutableClock;
import com.pramod.circuitbreaker.exception.CircuitOpenException;
import com.pramod.circuitbreaker.exception.InvalidConfigurationException;
import com.pramod.circuitbreaker.model.State;
import com.pramod.circuitbreaker.window.SlidingWindow;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class ManualVerification {

    static int passed = 0;
    static int failed = 0;

    public static void main(String[] args) throws Exception {
        slidingWindowShouldOverwriteOldestEntryAndTrackRateCorrectly();
        slidingWindowShouldRejectNonPositiveCapacity();
        intermittentFailuresShouldTripEvenThoughNoLongConsecutiveStreakExists();
        aSuccessThatFirstReachesTheMinimumSampleCountShouldStillTriggerEvaluation();
        closedShouldTripToOpenOnceThresholdAndMinimumSamplesAreMet();
        openShouldRejectCallsImmediatelyWithoutAttemptingTheOperation();
        openShouldTransitionToHalfOpenOnlyAfterCoolDownElapses();
        halfOpenShouldCloseAfterEnoughConsecutiveSuccesses();
        halfOpenShouldReopenImmediatelyOnAnyTrialFailure();
        shouldRejectInvalidConfiguration();
        halfOpenShouldAdmitExactlyTheTrialLimitUnderConcurrentLoad();
        aSlowInFlightCallShouldNotBlockOtherConcurrentClosedStateCalls();

        System.out.println("\n" + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    static void check(String name, boolean condition) {
        if (condition) { passed++; System.out.println("PASS  " + name); }
        else { failed++; System.out.println("FAIL  " + name); }
    }

    static void awaitUninterruptibly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static void slidingWindowShouldOverwriteOldestEntryAndTrackRateCorrectly() {
        SlidingWindow window = new SlidingWindow(3);
        window.record(false);
        boolean a = Math.abs(window.failureRate() - 1.0) < 0.0001;
        window.record(false);
        boolean b = Math.abs(window.failureRate() - 1.0) < 0.0001;
        window.record(true);
        boolean c = Math.abs(window.failureRate() - 2.0 / 3.0) < 0.0001;
        window.record(true);
        boolean d = Math.abs(window.failureRate() - 1.0 / 3.0) < 0.0001;
        check("slidingWindowShouldOverwriteOldestEntryAndTrackRateCorrectly", a && b && c && d);
    }

    static void slidingWindowShouldRejectNonPositiveCapacity() {
        boolean t1 = false, t2 = false;
        try { new SlidingWindow(0); } catch (InvalidConfigurationException e) { t1 = true; }
        try { new SlidingWindow(-1); } catch (InvalidConfigurationException e) { t2 = true; }
        check("slidingWindowShouldRejectNonPositiveCapacity", t1 && t2);
    }

    static void intermittentFailuresShouldTripEvenThoughNoLongConsecutiveStreakExists() {
        MutableClock clock = new MutableClock(0);
        CircuitBreaker breaker = new CircuitBreaker(10, 0.5, 10, 5000, 2, 2, clock);
        boolean[] sequence = {false, false, false, false, true, false, false, false, false, true};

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
        check("intermittentFailuresShouldTripEvenThoughNoLongConsecutiveStreakExists",
                longestStreak == 4 && breaker.state() == State.OPEN);
    }

    static void aSuccessThatFirstReachesTheMinimumSampleCountShouldStillTriggerEvaluation() {
        MutableClock clock = new MutableClock(0);
        CircuitBreaker breaker = new CircuitBreaker(10, 0.5, 5, 5000, 2, 2, clock);
        for (int i = 0; i < 4; i++) {
            try {
                breaker.execute(() -> { throw new RuntimeException("down"); });
            } catch (RuntimeException ignored) {
            }
        }
        boolean stillClosed = breaker.state() == State.CLOSED;
        breaker.execute(() -> "ok");
        check("aSuccessThatFirstReachesTheMinimumSampleCountShouldStillTriggerEvaluation",
                stillClosed && breaker.state() == State.OPEN);
    }

    static void closedShouldTripToOpenOnceThresholdAndMinimumSamplesAreMet() {
        MutableClock clock = new MutableClock(0);
        CircuitBreaker breaker = new CircuitBreaker(5, 0.5, 5, 1000, 2, 2, clock);
        for (int i = 0; i < 5; i++) {
            try {
                breaker.execute(() -> { throw new RuntimeException("down"); });
            } catch (RuntimeException ignored) {
            }
        }
        check("closedShouldTripToOpenOnceThresholdAndMinimumSamplesAreMet", breaker.state() == State.OPEN);
    }

    static void openShouldRejectCallsImmediatelyWithoutAttemptingTheOperation() {
        MutableClock clock = new MutableClock(0);
        CircuitBreaker breaker = new CircuitBreaker(5, 0.5, 5, 1000, 2, 2, clock);
        for (int i = 0; i < 5; i++) {
            try {
                breaker.execute(() -> { throw new RuntimeException("down"); });
            } catch (RuntimeException ignored) {
            }
        }
        AtomicInteger attemptCount = new AtomicInteger();
        boolean threw = false;
        try {
            breaker.execute(() -> {
                attemptCount.incrementAndGet();
                return "should not run";
            });
        } catch (CircuitOpenException e) {
            threw = true;
        }
        check("openShouldRejectCallsImmediatelyWithoutAttemptingTheOperation", threw && attemptCount.get() == 0);
    }

    static void openShouldTransitionToHalfOpenOnlyAfterCoolDownElapses() {
        MutableClock clock = new MutableClock(0);
        CircuitBreaker breaker = new CircuitBreaker(5, 0.5, 5, 1000, 2, 2, clock);
        for (int i = 0; i < 5; i++) {
            try {
                breaker.execute(() -> { throw new RuntimeException("down"); });
            } catch (RuntimeException ignored) {
            }
        }
        clock.advance(999);
        boolean stillOpen = breaker.state() == State.OPEN;
        clock.advance(1);
        boolean nowHalfOpen = breaker.state() == State.HALF_OPEN;
        check("openShouldTransitionToHalfOpenOnlyAfterCoolDownElapses", stillOpen && nowHalfOpen);
    }

    static void halfOpenShouldCloseAfterEnoughConsecutiveSuccesses() {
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
        boolean stillHalfOpen = breaker.state() == State.HALF_OPEN;
        breaker.execute(() -> "trial 2");
        check("halfOpenShouldCloseAfterEnoughConsecutiveSuccesses",
                stillHalfOpen && breaker.state() == State.CLOSED);
    }

    static void halfOpenShouldReopenImmediatelyOnAnyTrialFailure() {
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
        boolean nowHalfOpen = breaker.state() == State.HALF_OPEN;
        try {
            breaker.execute(() -> { throw new RuntimeException("still down"); });
        } catch (RuntimeException ignored) {
        }
        check("halfOpenShouldReopenImmediatelyOnAnyTrialFailure",
                nowHalfOpen && breaker.state() == State.OPEN);
    }

    static void shouldRejectInvalidConfiguration() {
        MutableClock clock = new MutableClock(0);
        boolean t1 = false, t2 = false, t3 = false, t4 = false, t5 = false;
        try { new CircuitBreaker(5, 0.0, 5, 1000, 2, 2, clock); } catch (InvalidConfigurationException e) { t1 = true; }
        try { new CircuitBreaker(5, 1.5, 5, 1000, 2, 2, clock); } catch (InvalidConfigurationException e) { t2 = true; }
        try { new CircuitBreaker(5, 0.5, 0, 1000, 2, 2, clock); } catch (InvalidConfigurationException e) { t3 = true; }
        try { new CircuitBreaker(5, 0.5, 5, 1000, 0, 2, clock); } catch (InvalidConfigurationException e) { t4 = true; }
        try { new CircuitBreaker(5, 0.5, 5, 1000, 2, 0, clock); } catch (InvalidConfigurationException e) { t5 = true; }
        check("shouldRejectInvalidConfiguration", t1 && t2 && t3 && t4 && t5);
    }

    static void halfOpenShouldAdmitExactlyTheTrialLimitUnderConcurrentLoad() throws Exception {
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
            List<Future<?>> futures = new ArrayList<>();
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

            long deadline = System.currentTimeMillis() + 2000;
            while (acceptedCount.get() + rejectedCount.get() < callerCount && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }

            boolean ok = acceptedCount.get() == 3 && rejectedCount.get() == 7;
            check("halfOpenShouldAdmitExactlyTheTrialLimitUnderConcurrentLoad", ok);

            release.countDown();
            for (Future<?> f : futures) {
                f.get(2, TimeUnit.SECONDS);
            }
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    static void aSlowInFlightCallShouldNotBlockOtherConcurrentClosedStateCalls() throws Exception {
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

            Future<String> fastCall = executor.submit(() -> breaker.execute(() -> "fast result"));
            String result = fastCall.get(500, TimeUnit.MILLISECONDS);

            slowCallShouldFinish.countDown();
            slowCall.get(2, TimeUnit.SECONDS);

            check("aSlowInFlightCallShouldNotBlockOtherConcurrentClosedStateCalls", "fast result".equals(result));
        } finally {
            executor.shutdownNow();
        }
    }
}
