# Circuit Breaker — LLD Implementation

A complete, thread-safe circuit breaker implementing the classic
three-state resilience pattern — with a sliding-window failure-rate
detector that catches an intermittently-failing dependency a naive
consecutive-failure counter would miss, and a real bug caught and
fixed via an unexpected demo result during development.

## Problem Statement

Design and implement a **circuit breaker**: a wrapper around calls to
a potentially failing dependency that stops attempting those calls
once they're failing badly enough, fails fast instead of piling on
more load, and periodically tests whether the dependency has
recovered before trusting it fully again.

### Functional Requirements

1. **CLOSED (normal operation)**
   - Calls pass through to the wrapped operation; outcomes (success or
     exception) are tracked in a sliding window of recent calls.
   - Once enough calls exist to be statistically meaningful, and the
     failure rate among them meets or exceeds a configured threshold,
     the circuit trips to OPEN.

2. **OPEN (failing fast)**
   - Every call is rejected immediately without even attempting the
     operation, protecting both the caller and the struggling
     dependency.
   - After a cool-down period elapses, the next call attempt moves the
     circuit to HALF_OPEN instead of failing fast.

3. **HALF_OPEN (probation)**
   - A strictly limited number of trial calls are allowed through to
     test recovery; any additional concurrent attempts beyond that
     limit are rejected immediately, even while trials are still in
     flight.
   - Enough consecutive trial successes closes the circuit and resets
     the failure window entirely; a single trial failure immediately
     reopens it.

### Non-Functional Requirements

- **The failure detector must be rate-based, not a naive consecutive-
  failure streak** — provably catching a dependency that fails
  intermittently but often (e.g. 80% of calls) even when no long run
  of consecutive failures ever occurs.
- **The wrapped operation must never run while a lock is held** —
  concurrent calls in CLOSED state must proceed independently of each
  other, regardless of how slow any one in-flight call is.
- **Thread safety under real concurrency**, including the HALF_OPEN
  trial limit holding exactly, not approximately, under concurrent
  attempts.

### Out of Scope (for this implementation)

- Per-exception-type failure classification (e.g. treating a timeout
  differently from a validation error) — this project treats any
  exception from the wrapped operation as a failure uniformly.
- A background thread actively flipping OPEN to HALF_OPEN on a timer —
  the transition is checked lazily on the next call attempt instead,
  a simpler and equally correct approach that avoids needing a
  dedicated timer thread.
- Bulkheading, retries, or rate limiting — related resilience patterns
  often used alongside a circuit breaker, but each a genuinely
  separate concern from the state machine this project focuses on.

## Structure

```
src/main/java/com/pramod/circuitbreaker/
├── CircuitBreakerApplication.java    # runnable demo (has a main method)
│
├── exception/                        # custom runtime exceptions
│   ├── CircuitOpenException.java
│   └── InvalidConfigurationException.java
│
├── model/
│   └── State.java                     # CLOSED, OPEN, HALF_OPEN
│
├── clock/
│   ├── Clock.java, SystemClock.java, MutableClock.java
│
├── window/
│   └── SlidingWindow.java             # circular buffer, O(1) failure rate
│
└── breaker/
    └── CircuitBreaker.java            # the state machine

src/test/java/com/pramod/circuitbreaker/
├── CircuitBreakerTest.java            # JUnit 5 suite
└── ManualVerification.java            # plain-assertion runner (no JUnit needed)
```

## Flow of Implementation

```
├── State.java
├── Clock.java, SystemClock.java, MutableClock.java
├── SlidingWindow.java
├── CircuitOpenException.java, InvalidConfigurationException.java
├── CircuitBreaker.java             # the state machine
└── CircuitBreakerApplication.java  # runnable demo (has a main method)
```

## Design notes (things an interviewer will probe)

- **A real bug was caught via an actual demo run producing a result
  that didn't match hand-derivation - not found by inspection, and
  worth walking through honestly.** The original `recordOutcome` only
  evaluated the trip condition when the current call was itself a
  failure (`if (!success && ...)`). Feeding the sequence F,F,F,F,S,F,F,
  F,F,S through the breaker, a demo run reported a longest consecutive-
  rejection streak of 5, not the hand-derived 4. Tracing it back: call
  5 (a success) is exactly when the window first reaches the minimum
  sample count, with the window already at [F,F,F,F,S] - 80% failure -
  but since call 5 itself succeeded, the trip check was skipped
  entirely, and the breaker only tripped one call later, for the wrong
  reason. The fix: evaluate the trip condition on EVERY recorded
  outcome, since it's the window's AGGREGATE rate that should decide
  tripping, not whether the triggering call individually failed.
  `aSuccessThatFirstReachesTheMinimumSampleCountShouldStillTriggerEvaluation`
  is a direct regression test for exactly this scenario.
- **Sliding-window failure rate catches what a consecutive-failure
  counter provably cannot, demonstrated with the exact sequence that
  exposes the gap.** F,F,F,F,S,F,F,F,F,S has a longest consecutive run
  of only 4 failures - a "trip after 5 in a row" rule would never
  fire - but the sliding window correctly sees 8 failures out of 10
  (80%) and trips. `intermittentFailuresShouldTripEvenThoughNoLongConsecutiveStreakExists`
  asserts both halves of this directly: the actual longest streak (4)
  and the actual resulting state (OPEN).
- **`execute()` deliberately never holds a lock for the duration of the
  wrapped operation - a design decision made explicitly before writing
  any code, not discovered by accident.** A circuit breaker exists
  specifically to guard against a SLOW dependency; if the whole call
  were synchronized, one slow in-flight call would serialize every
  other concurrent CLOSED-state call behind it, which is exactly
  backwards for this domain. Instead, a fast synchronized "acquire
  permit" step runs first, the actual operation runs with no lock held
  at all, and a fast synchronized "record outcome" step runs last -
  the same reserve-then-finalize-outside-the-lock idiom used for the
  sibling BookMyShow and ATM projects' seat holds and dispense
  sequences, reapplied here to a new context.
  `aSlowInFlightCallShouldNotBlockOtherConcurrentClosedStateCalls`
  proves this directly: a second, fast call completes well within
  500ms even while a first call is deliberately held open indefinitely.
- **A late-arriving outcome from before the breaker's state changed is
  deliberately dropped, not retroactively applied.** If a call's
  permit was granted while CLOSED but the breaker has since tripped to
  OPEN (due to other concurrent calls) by the time that call's outcome
  is recorded, the outcome is intentionally discarded rather than
  counted toward the now-different state's logic - the safest choice,
  avoiding a stale result interfering with whatever the CURRENT
  state's evaluation is actively doing.
- **The HALF_OPEN trial limit is verified to hold exactly, not
  approximately, under real concurrent contention** -
  `halfOpenShouldAdmitExactlyTheTrialLimitUnderConcurrentLoad` drives
  10 concurrent callers against a trial limit of 3 and confirms
  precisely 3 are accepted and 7 rejected, using a synchronization
  latch to hold the accepted trials open rather than relying on timing.

## Run the demo (no external dependencies)

```bash
javac -d out $(find src/main/java -name "*.java")
java -cp out com.pramod.circuitbreaker.CircuitBreakerApplication
```

## Run the tests (requires Maven + internet access to Maven Central)

```bash
mvn test
```

## Run the demo via Maven

```bash
mvn compile exec:java
```
