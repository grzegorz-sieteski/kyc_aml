package com.gs5.kycaml.risk.adapters.projection;

import com.gs5.kycaml.risk.adapters.RiskDatabaseSupport;
import com.gs5.kycaml.risk.domain.DecisionKind;
import com.gs5.kycaml.risk.domain.RiskProfileVersion;
import com.gs5.kycaml.shared.kernel.Result;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OAS-02 (design addendum 2026-11-28, B): every copy of a recorded moment is the same value, to the
 * microsecond. PostgreSQL keeps {@code TIMESTAMPTZ} to the microsecond and pgjdbc rounds half-up; the JSON
 * documents kept the nanoseconds of the clock reading. So one moment used to have two values, and a
 * reading just before midnight could be recorded in the next year. The aggregate now records
 * {@code reading.truncatedTo(MICROS)}, and every copy, in a column or in JSON, is that value.
 *
 * <p>The steps, each followed by a full relay, as the design fixes them: v1 evaluate E3 at T1; v2 escalate
 * (L2, viewed 1) at T2; v3 freeze (viewed 2) at T3; v4 re-evaluate E3 at T4. The expected values are
 * literals, never computed with the operation under test.
 */
class RecordedMomentIT extends RiskDatabaseSupport {

    private static final String CUSTOMER = "C-MOMENT";

    private static final Instant T1 = Instant.parse("2026-11-27T21:52:53.552410932Z");
    private static final Instant T2 = Instant.parse("2026-11-27T21:53:23.811650417Z");
    private static final Instant T3 = Instant.parse("2026-11-27T21:53:24.000000500Z");
    private static final Instant T4 = Instant.parse("2026-12-31T23:59:59.999999700Z");

    private static final Instant R1 = Instant.parse("2026-11-27T21:52:53.552410Z");
    private static final Instant R2 = Instant.parse("2026-11-27T21:53:23.811650Z");
    private static final Instant R3 = Instant.parse("2026-11-27T21:53:24Z");
    private static final Instant R4 = Instant.parse("2026-12-31T23:59:59.999999Z");

    private static final Instant NEW_YEAR = Instant.parse("2027-01-01T00:00:00Z");

    /** The reading of each version, and the moment that must be recorded for it. */
    private static final Map<Integer, Instant> RECORDED = Map.of(1, R1, 2, R2, 3, R3, 4, R4);

    /**
     * Every copy of a moment found for each version, by where it was found. The row of the profile and
     * the query view are read right after the version's relay, while that version is current.
     */
    private record Found(Map<Integer, Map<String, Instant>> moments, Map<Integer, Instant> evaluatedAtAfter,
                         Map<Integer, Instant> viewEvaluatedAtAfter) {
    }

    private Found runTheSteps() {
        var moments = new LinkedHashMap<Integer, Map<String, Instant>>();
        var evaluatedAtAfter = new LinkedHashMap<Integer, Instant>();
        var viewEvaluatedAtAfter = new LinkedHashMap<Integer, Instant>();
        for (var version = 1; version <= 4; version++) {
            moments.put(version, new LinkedHashMap<>());
        }

        step(1, evaluateAt(T1).execute(ONBOARDING_IN_DE, exposed(CUSTOMER)), moments, evaluatedAtAfter, viewEvaluatedAtAfter);
        step(2, decideAt(T2).execute(L2_IN_DE, decision(CUSTOMER, DecisionKind.ESCALATE_EDD, 1L)),
                moments, evaluatedAtAfter, viewEvaluatedAtAfter);
        step(3, decideAt(T3).execute(L2_IN_DE, decision(CUSTOMER, DecisionKind.FREEZE_ASSETS, 2L)),
                moments, evaluatedAtAfter, viewEvaluatedAtAfter);
        step(4, evaluateAt(T4).execute(ONBOARDING_IN_DE, exposed(CUSTOMER)), moments, evaluatedAtAfter, viewEvaluatedAtAfter);

        history(moments);
        outbox(moments);
        return new Found(moments, evaluatedAtAfter, viewEvaluatedAtAfter);
    }

    private void step(int version, Result<RiskProfileVersion, ?> result, Map<Integer, Map<String, Instant>> moments,
                      Map<Integer, Instant> evaluatedAtAfter, Map<Integer, Instant> viewEvaluatedAtAfter) {
        assertThat(result).isEqualTo(Result.success(new RiskProfileVersion(version)));
        while (relay(10).runOnce() > 0) {
            continue;
        }
        var here = moments.get(version);
        var evaluation = version == 1 || version == 4;

        var row = jdbc.sql("""
                        SELECT evaluated_at, updated_at, latest_decision->>'decidedAt' AS decided_at
                        FROM command.risk_profile WHERE tenant_id = :tenant AND customer_number = :number
                        """)
                .param("tenant", DE_CENTRE).param("number", CUSTOMER)
                .query((rs, n) -> new Instant[]{rs.getObject("evaluated_at", OffsetDateTime.class).toInstant(),
                        rs.getObject("updated_at", OffsetDateTime.class).toInstant(),
                        text(rs.getString("decided_at")).orElse(null)})
                .single();
        evaluatedAtAfter.put(version, row[0]);
        here.put("risk_profile.updated_at", row[1]);
        if (evaluation) {
            here.put("risk_profile.evaluated_at", row[0]);
        } else {
            here.put("risk_profile.latest_decision.decidedAt", row[2]);
        }

        var view = new ComplianceRiskViewSqlReader(jdbc, json).find(DE_CENTRE, number(CUSTOMER)).orElseThrow();
        assertThat(view.version()).isEqualTo(version);
        viewEvaluatedAtAfter.put(version, view.evaluatedAt());
        if (evaluation) {
            here.put("query view evaluatedAt", view.evaluatedAt());
        } else {
            here.put("query view latestDecision.decidedAt", view.latestDecision().decidedAt());
        }
    }

    private void history(Map<Integer, Map<String, Instant>> moments) {
        jdbc.sql("""
                        SELECT version, fact_kind, recorded_at, fact->'decision'->>'decidedAt' AS decided_at
                        FROM command.risk_profile_history ORDER BY version
                        """)
                .query((rs, n) -> {
                    var here = moments.get(rs.getInt("version"));
                    here.put("risk_profile_history.recorded_at", rs.getObject("recorded_at", OffsetDateTime.class).toInstant());
                    if (rs.getString("fact_kind").equals("DECISION")) {
                        here.put("risk_profile_history.fact.decision.decidedAt", instant(rs.getString("decided_at")));
                    }
                    return n;
                }).list();
    }

    private void outbox(Map<Integer, Map<String, Instant>> moments) {
        jdbc.sql("""
                        SELECT aggregate_version, event_type, created_at, payload->>'occurredAt' AS occurred_at,
                               view->>'evaluatedAt' AS evaluated_at, view->'latestDecision'->>'decidedAt' AS decided_at
                        FROM command.outbox ORDER BY aggregate_version
                        """)
                .query((rs, n) -> {
                    var here = moments.get(rs.getInt("aggregate_version"));
                    here.put("outbox.created_at", rs.getObject("created_at", OffsetDateTime.class).toInstant());
                    here.put("outbox.payload.occurredAt", instant(rs.getString("occurred_at")));
                    if (rs.getString("event_type").equals("CustomerRiskEvaluated")) {
                        here.put("outbox.view.evaluatedAt", instant(rs.getString("evaluated_at")));
                    } else {
                        here.put("outbox.view.latestDecision.decidedAt", instant(rs.getString("decided_at")));
                    }
                    return n;
                }).list();
    }

    private static Optional<Instant> text(String moment) {
        return Optional.ofNullable(moment).map(Instant::parse);
    }

    private static Instant instant(String moment) {
        return Instant.parse(moment);
    }

    // ------------------------------------------------------------------ the invariants

    @Test
    @DisplayName("I-1: the view's evaluatedAt is the first evaluation's moment at versions 1, 2 and 3, and the re-evaluation's at 4")
    void shouldShowTheMomentOfTheLatestEvaluationInEveryView() {
        // Given / When
        var found = runTheSteps();

        // Then
        assertThat(found.viewEvaluatedAtAfter()).as("the query view after each version")
                .isEqualTo(Map.of(1, R1, 2, R1, 3, R1, 4, R4));
        assertThat(Map.of(
                1, found.moments().get(1).get("outbox.view.evaluatedAt"),
                4, found.moments().get(4).get("outbox.view.evaluatedAt"))).as("the view stored with each evaluation event")
                .isEqualTo(Map.of(1, R1, 4, R4));
    }

    @Test
    @DisplayName("I-2: every recorded moment is its clock reading truncated to the microsecond: never later, never 1 µs or more earlier")
    void shouldRecordEveryMomentAsItsReadingTruncatedToTheMicrosecond() {
        // Given / When
        var found = runTheSteps();

        // Then
        RECORDED.forEach((version, recorded) -> assertThat(found.moments().get(version))
                .as("every moment found for version %d, expected %s", version, recorded)
                .isNotEmpty().allSatisfy((where, moment) -> assertThat(moment).as(where).isEqualTo(recorded)));
    }

    @Test
    @DisplayName("I-3: one evaluation, one value: column, history, outbox row, event and views all say the same moment")
    void shouldGiveOneEvaluationOneValue() {
        // Given / When
        var found = runTheSteps();

        // Then
        for (var version : new int[]{1, 4}) {
            var copies = found.moments().get(version);
            assertThat(copies.keySet()).as("where an evaluation's moment is kept, version %d", version)
                    .containsExactlyInAnyOrder("risk_profile.updated_at", "risk_profile.evaluated_at",
                            "query view evaluatedAt", "risk_profile_history.recorded_at", "outbox.created_at",
                            "outbox.payload.occurredAt", "outbox.view.evaluatedAt");
            assertThat(new HashSet<>(copies.values())).as("one value for version %d, found %s", version, copies)
                    .hasSize(1);
        }
    }

    @Test
    @DisplayName("I-4: one decision, one value: column, JSON decision, history, outbox row, event and views all say the same moment")
    void shouldGiveOneDecisionOneValue() {
        // Given / When
        var found = runTheSteps();

        // Then
        for (var version : new int[]{2, 3}) {
            var copies = found.moments().get(version);
            assertThat(copies.keySet()).as("where a decision's moment is kept, version %d", version)
                    .containsExactlyInAnyOrder("risk_profile.updated_at", "risk_profile.latest_decision.decidedAt",
                            "query view latestDecision.decidedAt", "risk_profile_history.recorded_at",
                            "risk_profile_history.fact.decision.decidedAt", "outbox.created_at",
                            "outbox.payload.occurredAt", "outbox.view.latestDecision.decidedAt");
            assertThat(new HashSet<>(copies.values())).as("one value for version %d, found %s", version, copies)
                    .hasSize(1);
        }
    }

    @Test
    @DisplayName("I-5: after a decision, the evaluation's moment is still the one its event announced")
    void shouldKeepTheEvaluationMomentAfterADecision() {
        // Given / When
        var found = runTheSteps();

        // Then
        var announced = found.moments().get(1).get("outbox.payload.occurredAt");
        assertThat(announced).isEqualTo(R1);
        assertThat(found.evaluatedAtAfter().get(2)).as("risk_profile.evaluated_at after v2").isEqualTo(announced);
        assertThat(found.evaluatedAtAfter().get(3)).as("risk_profile.evaluated_at after v3").isEqualTo(announced);
        assertThat(found.viewEvaluatedAtAfter().get(2)).as("view evaluatedAt after v2").isEqualTo(announced);
        assertThat(found.viewEvaluatedAtAfter().get(3)).as("view evaluatedAt after v3").isEqualTo(announced);
    }

    @Test
    @DisplayName("I-6: a reading 300 ns before the new year is recorded in the old year, in every copy")
    void shouldRecordNothingInTheNextYear() {
        // Given / When
        var found = runTheSteps();

        // Then
        assertThat(found.moments().get(4)).as("every moment found for version 4").isNotEmpty()
                .allSatisfy((where, moment) -> assertThat(moment).as(where).isBefore(NEW_YEAR).isEqualTo(R4));
    }
}
