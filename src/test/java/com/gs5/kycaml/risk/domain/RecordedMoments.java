package com.gs5.kycaml.risk.domain;

import org.junit.jupiter.params.provider.Arguments;

import java.time.Instant;
import java.util.stream.Stream;

/**
 * The four fixed clock readings of design addendum 2026-11-28, B (OAS-02), and what must be recorded for
 * each: the reading truncated to the microsecond, never rounded and never later. Literals on purpose:
 * the expected value is not computed by the code under test.
 *
 * <ul>
 *   <li>T1 rounds up in PostgreSQL ({@code .552410932}: the column holds {@code .552411});</li>
 *   <li>T2 rounds down;</li>
 *   <li>T3 is 500 ns past a whole second, so truncation leaves a whole second and rounding would not;</li>
 *   <li>T4 is 300 ns before the new year: rounded up it would be recorded in 2027.</li>
 * </ul>
 */
final class RecordedMoments {

    static final Instant T1 = Instant.parse("2026-11-27T21:52:53.552410932Z");
    static final Instant T2 = Instant.parse("2026-11-27T21:53:23.811650417Z");
    static final Instant T3 = Instant.parse("2026-11-27T21:53:24.000000500Z");
    static final Instant T4 = Instant.parse("2026-12-31T23:59:59.999999700Z");

    static final Instant R1 = Instant.parse("2026-11-27T21:52:53.552410Z");
    static final Instant R2 = Instant.parse("2026-11-27T21:53:23.811650Z");
    static final Instant R3 = Instant.parse("2026-11-27T21:53:24Z");
    static final Instant R4 = Instant.parse("2026-12-31T23:59:59.999999Z");

    static final Instant NEW_YEAR = Instant.parse("2027-01-01T00:00:00Z");

    private RecordedMoments() {
    }

    /** Each reading with the moment that must be recorded for it. */
    static Stream<Arguments> readings() {
        return Stream.of(
                Arguments.of(T1, R1),
                Arguments.of(T2, R2),
                Arguments.of(T3, R3),
                Arguments.of(T4, R4));
    }
}
