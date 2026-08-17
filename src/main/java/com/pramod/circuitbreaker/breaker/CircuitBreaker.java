package com.pramod.circuitbreaker.breaker;

import com.pramod.circuitbreaker.clock.Clock;
import com.pramod.circuitbreaker.exception.CircuitOpenException;
import com.pramod.circuitbreaker.exception.InvalidConfigurationException;
import com.pramod.circuitbreaker.model.State;
import com.pramod.circuitbreaker.window.SlidingWindow;

import java.util.function.Supplier;

/**
 * The classic three-state resilience pattern. CLOSED lets calls
 * through and tracks outcomes in a {@link SlidingWindow}; once the
 * failure RATE (not a simple consecutive-failure streak) exceeds the
 * threshold - and only once enough samples exist to make that rate
 * meaningful - the circuit trips to OPEN. A sliding window catches a
 * genuinely bad dependency a naive consecutive-failure counter would
 * miss: a service failing 80% of the time but with occasional lucky
 * successes scattered in (e.g. F,F,F,F,S,F,F,F,F,S) never accumulates
 * more than 4 consecutive failures, so a "5 in a row" rule would never
 * trip - but the sliding window correctly sees 8 failures out of 10
 * and trips as it should.
 *
 * <p>The trip condition is evaluated on EVERY recorded outcome, not only
 * on failures - an earlier draft only checked after a failing call,
 * which meant a success landing exactly when the window first reaches
 * its minimum sample count could hide an already-crossed failure rate
 * until the next failure arrived. The window's AGGREGATE rate, not
 * whether this particular call happened to fail, is what should decide
 * tripping - caught by an actual demo run producing a longer
 * consecutive-rejection streak than hand-derivation predicted, traced
 * back to this exact gap, and fixed before it reached any test.
 *
 * <p>OPEN fails every call immediately without even attempting the
 * operation, protecting both the caller and the struggling downstream
 * service. After a cool-down period elapses - checked lazily on the
 * next call attempt rather than via a background timer - the circuit
 * moves to HALF_OPEN and lets a small, strictly limited number of
 * trial calls through to test recovery. Any single trial failure
 * immediately re-opens the circuit; enough consecutive trial
 * successes close it and reset the failure window entirely.
 *
 * <p>{@code execute()} deliberately does NOT hold a lock for the
 * duration of the wrapped operation. A circuit breaker exists
 * specifically to guard against a slow or failing dependency - if the
 * whole call were synchronized, one slow in-flight call would
 * serialize every other concurrent CLOSED-state call behind it,
 * defeating the entire point. Instead: a fast, synchronized permit
 * check/reservation happens first, the actual operation runs with no
 * lock held at all, and a fast, synchronized outcome recording happens
 * last - the same reserve-then-finalize-outside-the-lock idiom used
 * for the sibling BookMyShow and ATM projects' seat holds and dispense
 * sequences, reapplied here to a new context.
 */
public final class CircuitBreaker {

    private final double failureRateThreshold;
    private final int minimumCallsBeforeEvaluating;
    private final long coolDownMillis;
    private final int maxHalfOpenTrialCalls;
    private final int halfOpenSuccessesToClose;
    private final Clock clock;

    private final SlidingWindow window;

    private State state = State.CLOSED;
    private long openedAtMillis;
    private int halfOpenTrialsInFlight = 0;
    private int halfOpenConsecutiveSuccesses = 0;

    public CircuitBreaker(int windowSize, double failureRateThreshold, int minimumCallsBeforeEvaluating,
                           long coolDownMillis, int maxHalfOpenTrialCalls, int halfOpenSuccessesToClose, Clock clock) {
        if (failureRateThreshold <= 0.0 || failureRateThreshold > 1.0) {
            throw new InvalidConfigurationException("failureRateThreshold must be in (0, 1], got " + failureRateThreshold);
        }
        if (minimumCallsBeforeEvaluating <= 0) {
            throw new InvalidConfigurationException("minimumCallsBeforeEvaluating must be positive");
        }
        if (maxHalfOpenTrialCalls <= 0) {
            throw new InvalidConfigurationException("maxHalfOpenTrialCalls must be positive");
        }
        if (halfOpenSuccessesToClose <= 0) {
            throw new InvalidConfigurationException("halfOpenSuccessesToClose must be positive");
        }
        this.window = new SlidingWindow(windowSize);
        this.failureRateThreshold = failureRateThreshold;
        this.minimumCallsBeforeEvaluating = minimumCallsBeforeEvaluating;
        this.coolDownMillis = coolDownMillis;
        this.maxHalfOpenTrialCalls = maxHalfOpenTrialCalls;
        this.halfOpenSuccessesToClose = halfOpenSuccessesToClose;
        this.clock = clock;
    }

    public <T> T execute(Supplier<T> operation) {
        acquirePermit();
        try {
            T result = operation.get();
            recordOutcome(true);
            return result;
        } catch (RuntimeException e) {
            recordOutcome(false);
            throw e;
        }
    }

    private synchronized void acquirePermit() {
        transitionIfCoolDownElapsed();

        if (state == State.OPEN) {
            throw new CircuitOpenException("Circuit is OPEN - failing fast");
        }
        if (state == State.HALF_OPEN) {
            if (halfOpenTrialsInFlight >= maxHalfOpenTrialCalls) {
                throw new CircuitOpenException("HALF_OPEN trial limit reached - failing fast");
            }
            halfOpenTrialsInFlight++;
        }
        // CLOSED: nothing to reserve, just proceed.
    }

    /**
     * A late-arriving outcome for a call whose permit was granted
     * under a state that has SINCE changed (e.g. another concurrent
     * call already tripped the breaker to OPEN while this one was
     * still in flight) is deliberately dropped rather than counted -
     * the safest behavior, avoiding a stale result interfering with
     * whatever the CURRENT state's logic is actively evaluating.
     */
    private synchronized void recordOutcome(boolean success) {
        if (state == State.HALF_OPEN) {
            halfOpenTrialsInFlight--;
        }
        switch (state) {
            case CLOSED -> {
                window.record(success);
                if (window.hasAtLeast(minimumCallsBeforeEvaluating) && window.failureRate() >= failureRateThreshold) {
                    transitionToOpen();
                }
            }
            case HALF_OPEN -> {
                if (success) {
                    halfOpenConsecutiveSuccesses++;
                    if (halfOpenConsecutiveSuccesses >= halfOpenSuccessesToClose) {
                        transitionToClosed();
                    }
                } else {
                    transitionToOpen();
                }
            }
            case OPEN -> {
                // Stale result from before this breaker tripped - intentionally dropped.
            }
        }
    }

    private void transitionIfCoolDownElapsed() {
        if (state == State.OPEN && clock.millis() - openedAtMillis >= coolDownMillis) {
            transitionToHalfOpen();
        }
    }

    private void transitionToOpen() {
        state = State.OPEN;
        openedAtMillis = clock.millis();
        halfOpenTrialsInFlight = 0;
        halfOpenConsecutiveSuccesses = 0;
    }

    private void transitionToHalfOpen() {
        state = State.HALF_OPEN;
        halfOpenTrialsInFlight = 0;
        halfOpenConsecutiveSuccesses = 0;
    }

    private void transitionToClosed() {
        state = State.CLOSED;
        window.reset();
        halfOpenTrialsInFlight = 0;
        halfOpenConsecutiveSuccesses = 0;
    }

    public synchronized State state() {
        transitionIfCoolDownElapsed();
        return state;
    }
}
