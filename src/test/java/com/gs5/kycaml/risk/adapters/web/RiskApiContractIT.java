package com.gs5.kycaml.risk.adapters.web;

import com.gs5.kycaml.risk.adapters.access.AuthenticatedCaller;
import com.gs5.kycaml.risk.adapters.events.OutboxRelay;
import com.gs5.kycaml.risk.adapters.persistence.RiskProfileSqlAdapter;
import com.gs5.kycaml.risk.domain.CustomerNumber;
import com.gs5.kycaml.risk.domain.RecordedFact;
import com.gs5.kycaml.risk.domain.RiskDomainEvent;
import com.gs5.kycaml.risk.domain.RiskProfileConcurrentChange;
import com.gs5.kycaml.risk.domain.RiskProfileRepository;
import com.gs5.kycaml.risk.domain.RiskProfileSnapshot;
import com.gs5.kycaml.risk.domain.RiskProfileVersion;
import com.gs5.kycaml.shared.kernel.ActorRole;
import com.gs5.kycaml.shared.kernel.Result;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The service and {@code openapi/customer-risk-scoring.yaml} must agree, in both directions (design
 * addendum 2026-11-28, C): the service must not answer what the contract does not describe, and the contract
 * must not list an answer the service never gives. Real Tomcat, real PostgreSQL, real use cases and relay;
 * only the identity is injected (as {@link RiskApiFlowIT}), and one repository wrapper makes a concurrent
 * change deterministic.
 *
 * <p>The tests run in this order: the self-checks (a validator that accepts everything is green while
 * checking nothing: the ArchUnit 1.4.0 lesson of AGENTS.md), then the exchanges of each operation, then
 * the comparison of what was observed with what the contract lists.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.booking-centres.0de00000-0000-0000-0000-00000000000d=DE",
        "app.outbox.relay.poll-interval=PT1H"})
@Import(RiskApiContractIT.Wiring.class)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RiskApiContractIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    private static final String DE_CENTRE = "0de00000-0000-0000-0000-00000000000d";
    private static final String EVALUATE = "evaluateCustomerRisk";
    private static final String DECIDE = "recordComplianceDecision";
    private static final String VIEW = "getComplianceRiskView";
    private static final String STATUS = "getFrontOfficeStatus";
    private static final String PROBLEM = "urn:problem-type:risk:";

    /**
     * Answers the contract lists that cannot be had over HTTP, each with its reason. An entry that is not
     * in the contract fails the test: an exception cannot outlive the entry it excuses.
     */
    private static final Map<String, String> NOT_REACHABLE_OVER_HTTP = Map.of(
            EVALUATE + " 400 " + PROBLEM + "customer-number-missing",
            "an empty customer number is not a segment of the route: '/api/risk-profiles//evaluations' is refused "
                    + "by the HTTP firewall as request-not-handled (400) and '/api/risk-profiles/;/evaluations' is "
                    + "an unknown path (404), see shouldNotReachCustomerNumberMissingOverHttp");

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger NUMBERS = new AtomicInteger();

    private static final String DE_LOW = "{\"country\":\"DE\",\"riskClass\":\"LOW\"}";
    private static final String REASON = "Analyst reviewed the alert and the documents";

    private static volatile Optional<AuthenticatedCaller> caller = Optional.empty();

    /** What was answered, for the final comparison with the contract: operationId, status, and problem type. */
    private static final Set<String> OBSERVED = Collections.synchronizedSet(new TreeSet<>());

    /** Every disagreement found so far in the running test; each test ends by asserting there is none. */
    private static final List<String> DISAGREEMENTS = new CopyOnWriteArrayList<>();

    private static final OpenApiContract CONTRACT = OpenApiContract.load();

    /** The identity, and a repository that can be told to lose one race. */
    @TestConfiguration
    static class Wiring {

        @Bean
        @Primary
        ActorContextResolver testResolver() {
            return new ActorContextResolver() {
                @Override
                Optional<AuthenticatedCaller> resolve() {
                    return caller;
                }
            };
        }

        @Bean
        @Primary
        RiskProfileRepository racingRepository(RiskProfileSqlAdapter real, JdbcClient jdbc) {
            return new RacingRepository(real, jdbc);
        }
    }

    /**
     * Delegates to the real adapter. Armed for one customer number, the next {@code findOwn} for it returns
     * what the adapter read and then raises that profile's version by one with SQL, as a second writer would:
     * the use case's guarded update changes nothing and the real path answers 409 (BR-30). One shot.
     */
    static final class RacingRepository implements RiskProfileRepository {

        private static volatile String armedFor;

        private final RiskProfileRepository real;
        private final JdbcClient jdbc;

        RacingRepository(RiskProfileRepository real, JdbcClient jdbc) {
            this.real = real;
            this.jdbc = jdbc;
        }

        static void armFor(String customerNumber) {
            armedFor = customerNumber;
        }

        @Override
        public Optional<RiskProfileSnapshot> findOwn(UUID tenantId, CustomerNumber customerNumber) {
            var found = real.findOwn(tenantId, customerNumber);
            if (found.isPresent() && customerNumber.value().equals(armedFor)) {
                armedFor = null;
                jdbc.sql("UPDATE command.risk_profile SET version = version + 1"
                                + " WHERE tenant_id = :tenant AND customer_number = :number")
                        .param("tenant", tenantId).param("number", customerNumber.value()).update();
            }
            return found;
        }

        @Override
        public Result<RiskProfileVersion, RiskProfileConcurrentChange> save(
                RiskProfileSnapshot snapshot, RecordedFact fact, List<RiskDomainEvent> events) {
            return real.save(snapshot, fact, events);
        }
    }

    @LocalServerPort
    private int port;

    @Autowired
    private OutboxRelay relay;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void startClean() {
        caller = Optional.empty();
        DISAGREEMENTS.clear();
    }

    private static void callAs(ActorRole role) {
        caller = AuthenticatedCaller.parse(DE_CENTRE, "actor-" + role.name().toLowerCase(), role.name());
    }

    private static String newNumber() {
        return "C-CT-" + NUMBERS.incrementAndGet();
    }

    private void relayEverything() {
        while (relay.runOnce() > 0) {
            continue;
        }
    }

    private void assertNoDisagreement() {
        assertThat(DISAGREEMENTS).as("where the service and openapi/customer-risk-scoring.yaml disagree").isEmpty();
    }

    // ------------------------------------------------------------------ the requests

    private static String with(String body, String member, String replacement) {
        var changed = body.replace(member, replacement);
        assertThat(changed).as("the test body changed where %s was", member).isNotEqualTo(body);
        return changed;
    }

    /** E3 of the specification (and the contract's example): 51.00, Yellow. */
    private static String e3() {
        return "{\"profileClass\":\"POLITICALLY_EXPOSED\",\"residence\":" + DE_LOW
                + ",\"citizenships\":[{\"country\":\"AE\",\"riskClass\":\"LOW\"}],\"birth\":" + DE_LOW
                + ",\"loginCountry\":\"AE\",\"channel\":\"REMOTE\",\"highRiskProductRequest\":true,"
                + "\"adverseMediaClass\":\"UNCONFIRMED_FINANCIAL_CRIME\",\"sanctionsMatch\":false,"
                + "\"terroristLink\":false,\"forgedIdentity\":false}";
    }

    /** E1: 4.50, Green. */
    private static String e1() {
        return "{\"profileClass\":\"INDIVIDUAL_EMPLOYED\",\"residence\":" + DE_LOW + ",\"citizenships\":[" + DE_LOW
                + "],\"birth\":" + DE_LOW + ",\"loginCountry\":\"DE\",\"channel\":\"BRANCH\","
                + "\"highRiskProductRequest\":false,\"adverseMediaClass\":\"NONE\",\"sanctionsMatch\":false,"
                + "\"terroristLink\":false,\"forgedIdentity\":false}";
    }

    /** E7: a confirmed sanctions match, a critical fact in force. */
    private static String e7() {
        return with(e1(), "\"sanctionsMatch\":false", "\"sanctionsMatch\":true");
    }

    private static String decision(String kind, String justification, String versionViewed) {
        return "{\"kind\":\"" + kind + "\",\"justification\":\"" + justification + "\",\"versionViewed\":"
                + versionViewed + "}";
    }

    private static String decision(String kind, long versionViewed) {
        return decision(kind, REASON, String.valueOf(versionViewed));
    }

    /** A valid object padded with an ignored member to exactly {@code bytes} bytes of UTF-8. */
    private static String paddedTo(String validObject, int bytes) {
        var empty = "{\"pad\":\"\"," + validObject.substring(1);
        var body = "{\"pad\":\"" + "a".repeat(bytes - empty.getBytes(StandardCharsets.UTF_8).length) + "\","
                + validObject.substring(1);
        assertThat(body.getBytes(StandardCharsets.UTF_8)).hasSize(bytes);
        return body;
    }

    // ------------------------------------------------------------------ one exchange

    /**
     * One request to the real service, checked against the contract. What the test meant to get is checked
     * too (a status and a problem type), so a request that does not produce the exchange it is named for
     * fails here rather than leaving a hole in the coverage. Every disagreement is recorded, not thrown, so
     * one run reports them all.
     *
     * @param role the caller, or null for nobody identified
     * @param body the JSON body, or null for none
     * @param type the problem type expected without its prefix, or null for a success
     */
    private JsonNode exchange(String operationId, String rawCustomerNumber, ActorRole role, String body,
                              int expectedStatus, String type) {
        var operation = CONTRACT.operation(operationId);
        var label = operationId + " " + expectedStatus + (type == null ? "" : " " + type);
        if (role == null) {
            caller = Optional.empty();
        } else {
            callAs(role);
        }
        if (expectedStatus == 200 && body != null) {
            var pointer = CONTRACT.requestSchemaPointer(operation);
            if (pointer != null) {
                CONTRACT.validate(pointer, parse(body)).forEach(error ->
                        DISAGREEMENTS.add(label + ": the request body the test sends is not valid against " + pointer + ": " + error));
            }
        }
        try {
            var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port
                            + operation.urlPath(rawCustomerNumber)))
                    .header("Content-Type", "application/json")
                    .method(operation.method(), body == null ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(body))
                    .build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());

            var parsed = parse(response.body());
            var actualType = parsed.path("type").isString() ? parsed.path("type").stringValue() : null;
            var answered = response.statusCode() == 200 ? operationId + " 200"
                    : operationId + " " + response.statusCode() + " " + actualType;
            OBSERVED.add(answered);

            if (response.statusCode() != expectedStatus) {
                DISAGREEMENTS.add(label + ": the test expected " + expectedStatus + " but the service answered "
                        + response.statusCode() + " " + response.body());
            } else if (type != null && !(PROBLEM + type).equals(actualType)) {
                DISAGREEMENTS.add(label + ": the test expected the problem " + type + " but the service answered "
                        + response.body());
            }
            var problems = CONTRACT.check(operation, response.statusCode(), response.headers(), response.body())
                    .stream().distinct().toList();
            if (!problems.isEmpty()) {
                DISAGREEMENTS.add(label + " answered " + response.statusCode() + " " + response.body());
                problems.forEach(problem -> DISAGREEMENTS.add("    " + problem));
            }
            return parsed;
        } catch (java.io.IOException | InterruptedException failed) {
            DISAGREEMENTS.add(label + ": the exchange failed: " + failed);
            return JSON.createObjectNode();
        }
    }

    private static JsonNode parse(String text) {
        try {
            return JSON.readTree(text);
        } catch (RuntimeException notJson) {
            return JSON.createObjectNode();
        }
    }

    // ================================================================== self-checks (first)

    @Test
    @Order(1)
    @DisplayName("self-check: the contract has exactly the four operations")
    void shouldDescribeExactlyTheFourOperations() {
        assertThat(CONTRACT.operations().stream().map(OpenApiContract.Operation::id))
                .containsExactlyInAnyOrder(EVALUATE, DECIDE, VIEW, STATUS);
    }

    @Test
    @Order(2)
    @DisplayName("self-check: every example of the contract validates against the schema it is an example of")
    void shouldHaveExamplesThatTheContractAccepts() {
        var problems = new ArrayList<String>();
        var checked = new AtomicInteger();
        for (var operation : CONTRACT.operations()) {
            CONTRACT.responseExamples(operation).forEach((place, value) -> {
                var parts = place.split(" ");
                CONTRACT.validate(CONTRACT.responseSchemaPointer(operation, parts[1], parts[2]), value)
                        .forEach(error -> problems.add(place + ": " + error));
                checked.incrementAndGet();
            });
            var requestSchema = CONTRACT.requestSchemaPointer(operation);
            CONTRACT.requestExamples(operation).forEach((place, value) -> {
                CONTRACT.validate(requestSchema, value).forEach(error -> problems.add(place + ": " + error));
                checked.incrementAndGet();
            });
        }
        assertThat(problems).as("examples that their own schema refuses").isEmpty();
        assertThat(checked.get()).as("examples checked").isGreaterThanOrEqualTo(20);
    }

    private ObjectNode example(String operationId, String status, String name) {
        var operation = CONTRACT.operation(operationId);
        var media = status.equals("200") ? "application/json" : "application/problem+json";
        var value = CONTRACT.response(operation, status).path("content").path(media).path("examples").path(name)
                .path("value");
        assertThat(value.isObject()).as("%s %s example %s", operationId, status, name).isTrue();
        return (ObjectNode) value.deepCopy();
    }

    static Stream<Arguments> answersTheContractMustRefuse() {
        return Stream.of(
                Arguments.of("a compliance view with a member the contract does not list",
                        VIEW, "200", "yellowAfterFreeze", (UnaryOperator<ObjectNode>) body -> body.put("id", "x")),
                Arguments.of("a compliance view without its version",
                        VIEW, "200", "yellowAfterFreeze", (UnaryOperator<ObjectNode>) body -> {
                            body.remove("version");
                            return body;
                        }),
                Arguments.of("a compliance view whose total score is text",
                        VIEW, "200", "yellowAfterFreeze", (UnaryOperator<ObjectNode>) body -> body.put("totalScore", "51.00")),
                Arguments.of("a compliance view whose evaluatedAt has nine fraction digits",
                        VIEW, "200", "yellowAfterFreeze",
                        (UnaryOperator<ObjectNode>) body -> body.put("evaluatedAt", "2026-11-27T21:52:53.552410932Z")),
                Arguments.of("a compliance view whose evaluatedAt is not a moment",
                        VIEW, "200", "yellowAfterFreeze",
                        (UnaryOperator<ObjectNode>) body -> body.put("evaluatedAt", "yesterday")),
                Arguments.of("a country-invalid problem without its field",
                        EVALUATE, "400", "countryInvalid", (UnaryOperator<ObjectNode>) body -> {
                            body.remove("field");
                            return body;
                        }),
                Arguments.of("a country-invalid problem naming a member that is not a country",
                        EVALUATE, "400", "countryInvalid", (UnaryOperator<ObjectNode>) body -> body.put("field", "sanctionsMatch")),
                Arguments.of("a critical-fact-missing problem naming a country",
                        EVALUATE, "400", "criticalFactMissing", (UnaryOperator<ObjectNode>) body -> body.put("field", "residence")),
                Arguments.of("a no-citizenship problem with a field",
                        EVALUATE, "400", "countryInvalid", (UnaryOperator<ObjectNode>) body ->
                                body.put("type", PROBLEM + "no-citizenship")),
                Arguments.of("a problem with a member of the RFC 9457 extension kind the contract does not list",
                        EVALUATE, "400", "countryInvalid", (UnaryOperator<ObjectNode>) body -> body.put("properties", "x")));
    }

    @ParameterizedTest(name = "[{index}] the contract refuses {0}")
    @MethodSource("answersTheContractMustRefuse")
    @Order(3)
    @DisplayName("self-check: the loaded schemas refuse what they must refuse")
    void shouldRefuseWhatTheContractDoesNotAllow(String what, String operationId, String status, String example,
                                                 UnaryOperator<ObjectNode> spoil) {
        // Given
        var operation = CONTRACT.operation(operationId);
        var pointer = CONTRACT.responseSchemaPointer(operation, status,
                status.equals("200") ? "application/json" : "application/problem+json");
        var valid = example(operationId, status, example);
        assertThat(CONTRACT.validate(pointer, valid)).as("the example is valid before it is spoiled").isEmpty();

        // When
        var errors = CONTRACT.validate(pointer, spoil.apply(valid.deepCopy()));

        // Then
        assertThat(errors).as("what the library says about %s", what).isNotEmpty();
    }

    @Test
    @Order(4)
    @DisplayName("self-check: the status check refuses a status the operation does not list")
    void shouldRefuseAStatusTheOperationDoesNotList() {
        // Given
        var operation = CONTRACT.operation(STATUS);
        var headers = HttpHeadersOf.of("Cache-Control", "no-store", "Content-Type", "application/problem+json");

        // When
        var problems = CONTRACT.check(operation, 500, headers, "{}");

        // Then
        assertThat(problems).hasSize(1);
        assertThat(problems.getFirst()).contains(STATUS).contains("500");
    }

    @Test
    @Order(5)
    @DisplayName("self-check: the checks of an exchange refuse a missing no-store, a media type not listed, and numbers of the wrong shape")
    void shouldCheckHeadersMediaTypesAndNumbers() {
        // Given
        var operation = CONTRACT.operation(VIEW);
        var view = example(VIEW, "200", "yellowAfterFreeze").toString();
        var ok = HttpHeadersOf.of("Cache-Control", "no-store", "Content-Type", "application/json");

        // When / Then
        assertThat(CONTRACT.check(operation, 200, ok, view)).as("the contract's own example, as the service would write it")
                .isEmpty();
        assertThat(CONTRACT.check(operation, 404, HttpHeadersOf.of("Content-Type", "application/problem+json"),
                notFound())).as("no Cache-Control").anyMatch(problem -> problem.contains("Cache-Control"));
        assertThat(CONTRACT.check(operation, 404, HttpHeadersOf.of("Cache-Control", "no-cache",
                "Content-Type", "application/problem+json"), notFound())).as("a Cache-Control that is not no-store")
                .anyMatch(problem -> problem.contains("Cache-Control"));
        assertThat(CONTRACT.check(operation, 404, HttpHeadersOf.of("Cache-Control", "no-store",
                "Content-Type", "text/html"), notFound())).as("media type").anyMatch(problem -> problem.contains("media type"));
        assertThat(CONTRACT.check(operation, 404, HttpHeadersOf.of("Cache-Control", "no-store",
                "Content-Type", "application/problem+json;charset=UTF-8"), notFound()))
                .as("a parameter is not part of the media type").isEmpty();
        assertThat(CONTRACT.check(operation, 200, ok, view.replace("\"version\":2", "\"version\":2.0")))
                .as("version 2.0 is not an integer token").anyMatch(problem -> problem.contains("integer"));
        assertThat(CONTRACT.check(operation, 200, ok, view.replace("\"totalScore\":51.00", "\"totalScore\":51.0")))
                .as("a decimal written with one place").anyMatch(problem -> problem.contains("two fraction digits"));
        assertThat(CONTRACT.check(operation, 200, ok, view.replace("\"totalScore\":51.00", "\"totalScore\":51")))
                .as("a decimal written as an integer").anyMatch(problem -> problem.contains("two fraction digits"));
    }

    /** Headers as the HTTP client would hand them over. */
    private static final class HttpHeadersOf {

        static java.net.http.HttpHeaders of(String... namesAndValues) {
            var headers = new java.util.LinkedHashMap<String, List<String>>();
            for (var i = 0; i < namesAndValues.length; i += 2) {
                headers.computeIfAbsent(namesAndValues[i], name -> new ArrayList<>()).add(namesAndValues[i + 1]);
            }
            return java.net.http.HttpHeaders.of(headers, (name, value) -> true);
        }
    }

    private static String notFound() {
        return "{\"type\":\"" + PROBLEM + "customer-not-found\",\"title\":\"Not Found\",\"status\":404,"
                + "\"detail\":\"The customer was not found.\",\"instance\":\"/api/risk-profiles/compliance-view\"}";
    }

    // ================================================================== the exchanges

    @Test
    @Order(10)
    @DisplayName("evaluateCustomerRisk: every answer the contract lists is the one the service gives")
    void shouldMatchTheContractOnTheEvaluation() {
        var onboarding = ActorRole.ONBOARDING_SYSTEM;

        exchange(EVALUATE, newNumber(), onboarding, e3(), 200, null);

        exchange(EVALUATE, newNumber(), onboarding, "[]", 400, "request-not-readable");
        exchange(EVALUATE, "a".repeat(65), onboarding, e3(), 400, "customer-number-too-long");
        exchange(EVALUATE, "C-%7F", onboarding, e3(), 400, "customer-number-control-character");
        exchange(EVALUATE, newNumber(), onboarding, with(e3(), "POLITICALLY_EXPOSED", "NO_SUCH"), 400,
                "profile-class-not-recognised");
        exchange(EVALUATE, newNumber(), onboarding, with(e3(), "\"residence\":" + DE_LOW,
                "\"residence\":{\"country\":\"QQ\",\"riskClass\":\"LOW\"}"), 400, "country-invalid");
        exchange(EVALUATE, newNumber(), onboarding, with(e3(), "[{\"country\":\"AE\",\"riskClass\":\"LOW\"}]",
                "[{\"country\":\"QQ\",\"riskClass\":\"LOW\"}]"), 400, "country-invalid");
        exchange(EVALUATE, newNumber(), onboarding, with(e3(), "\"birth\":" + DE_LOW,
                "\"birth\":{\"country\":\"QQ\",\"riskClass\":\"LOW\"}"), 400, "country-invalid");
        exchange(EVALUATE, newNumber(), onboarding, with(e3(), "\"loginCountry\":\"AE\"", "\"loginCountry\":\"QQ\""),
                400, "country-invalid");
        exchange(EVALUATE, newNumber(), onboarding, with(e3(), "\"residence\":" + DE_LOW,
                "\"residence\":{\"country\":\"DE\",\"riskClass\":\"NO_SUCH_CLASS\"}"), 400, "geographic-class-invalid");
        exchange(EVALUATE, newNumber(), onboarding, with(e3(), "[{\"country\":\"AE\",\"riskClass\":\"LOW\"}]",
                "[{\"country\":\"AE\",\"riskClass\":\"NO_SUCH_CLASS\"}]"), 400, "geographic-class-invalid");
        exchange(EVALUATE, newNumber(), onboarding, with(e3(), "\"birth\":" + DE_LOW,
                "\"birth\":{\"country\":\"DE\",\"riskClass\":\"NO_SUCH_CLASS\"}"), 400, "geographic-class-invalid");
        exchange(EVALUATE, newNumber(), onboarding, with(e3(), "\"sanctionsMatch\":false", "\"sanctionsMatch\":0"),
                400, "critical-fact-missing");
        exchange(EVALUATE, newNumber(), onboarding, with(e3(), "\"terroristLink\":false", "\"terroristLink\":0"),
                400, "critical-fact-missing");
        exchange(EVALUATE, newNumber(), onboarding, with(e3(), "\"forgedIdentity\":false", "\"forgedIdentity\":0"),
                400, "critical-fact-missing");
        exchange(EVALUATE, newNumber(), onboarding, with(e3(), "[{\"country\":\"AE\",\"riskClass\":\"LOW\"}]", "[]"),
                400, "no-citizenship");
        exchange(EVALUATE, newNumber(), onboarding, with(e3(), "[{\"country\":\"AE\",\"riskClass\":\"LOW\"}]",
                "[" + String.join(",", Collections.nCopies(11, DE_LOW)) + "]"), 400, "too-many-citizenships");
        exchange(EVALUATE, newNumber(), onboarding, with(e3(), "\"REMOTE\"", "\"NO_SUCH\""), 400,
                "channel-not-recognised");
        exchange(EVALUATE, newNumber(), onboarding, with(e3(), "\"highRiskProductRequest\":true",
                "\"highRiskProductRequest\":0"), 400, "product-request-missing");
        exchange(EVALUATE, newNumber(), onboarding, with(e3(), "UNCONFIRMED_FINANCIAL_CRIME", "NO_SUCH"), 400,
                "adverse-media-class-not-recognised");

        exchange(EVALUATE, newNumber(), null, e3(), 401, "caller-not-identified");
        exchange(EVALUATE, newNumber(), ActorRole.FRONT_OFFICE, e3(), 403, "permission-denied");
        var racing = newNumber();
        exchange(EVALUATE, racing, onboarding, e3(), 200, null);
        RacingRepository.armFor(racing);
        exchange(EVALUATE, racing, onboarding, e1(), 409, "risk-profile-changed-concurrently");
        exchange(EVALUATE, newNumber(), onboarding, paddedTo(e3(), 64 * 1024 + 1), 413, "request-too-large");

        assertNoDisagreement();
    }

    @Test
    @Order(11)
    @DisplayName("recordComplianceDecision: every answer the contract lists is the one the service gives")
    void shouldMatchTheContractOnTheDecision() {
        var onboarding = ActorRole.ONBOARDING_SYSTEM;
        var l2 = ActorRole.AML_ANALYST_L2;
        var frozen = newNumber();
        var fresh = newNumber();
        var sanctioned = newNumber();
        var escalated = newNumber();
        var clean = newNumber();
        for (var number : List.of(frozen, fresh, escalated, clean)) {
            exchange(EVALUATE, number, onboarding, e3(), 200, null);
        }
        exchange(EVALUATE, sanctioned, onboarding, e7(), 200, null);

        exchange(DECIDE, frozen, l2, decision("FREEZE_ASSETS", 1), 200, null);
        exchange(DECIDE, escalated, ActorRole.AML_ANALYST_L1, decision("ESCALATE_EDD", 1), 200, null);

        exchange(DECIDE, fresh, l2, "[]", 400, "request-not-readable");
        exchange(DECIDE, fresh, l2, decision("X", 1), 400, "decision-kind-not-recognised");
        exchange(DECIDE, fresh, l2, "{\"kind\":\"ESCALATE_EDD\",\"versionViewed\":1}", 400, "justification-missing");
        exchange(DECIDE, fresh, l2, decision("ESCALATE_EDD", "a".repeat(19), "1"), 400, "justification-too-short");
        exchange(DECIDE, fresh, l2, decision("ESCALATE_EDD", "a".repeat(2001), "1"), 400, "justification-too-long");
        exchange(DECIDE, fresh, l2, decision("ESCALATE_EDD", "Analyst reviewed\\tthe documents", "1"), 400,
                "justification-control-character");
        exchange(DECIDE, fresh, l2, decision("ESCALATE_EDD", REASON, "1.9"), 400, "version-viewed-not-valid");

        exchange(DECIDE, fresh, null, decision("ESCALATE_EDD", 1), 401, "caller-not-identified");
        exchange(DECIDE, fresh, ActorRole.AML_ANALYST_L1, decision("FREEZE_ASSETS", 1), 403, "permission-denied");
        exchange(DECIDE, "C-CT-UNKNOWN", l2, decision("FREEZE_ASSETS", 1), 404, "customer-not-found");

        exchange(DECIDE, fresh, l2, decision("ESCALATE_EDD", 7), 409, "risk-profile-changed-since-viewed");
        RacingRepository.armFor(fresh);
        exchange(DECIDE, fresh, l2, decision("ESCALATE_EDD", 1), 409, "risk-profile-changed-concurrently");
        exchange(DECIDE, fresh, l2, paddedTo(decision("ESCALATE_EDD", 1), 16 * 1024 + 1), 413, "request-too-large");

        exchange(DECIDE, sanctioned, l2, decision("CLEAR_FALSE_POSITIVE", 1), 422, "critical-fact-in-force");
        exchange(DECIDE, frozen, l2, decision("FREEZE_ASSETS", 2), 422, "already-frozen");
        exchange(DECIDE, escalated, l2, decision("ESCALATE_EDD", 2), 422, "already-escalated");
        exchange(DECIDE, clean, l2, decision("CLEAR_FALSE_POSITIVE", 1), 422, "nothing-to-clear");

        assertNoDisagreement();
    }

    @Test
    @Order(12)
    @DisplayName("getComplianceRiskView: every answer the contract lists is the one the service gives")
    void shouldMatchTheContractOnTheComplianceView() {
        var l2 = ActorRole.AML_ANALYST_L2;
        var undecided = newNumber();
        var decided = newNumber();
        var sanctioned = newNumber();
        exchange(EVALUATE, undecided, ActorRole.ONBOARDING_SYSTEM, e3(), 200, null);
        exchange(EVALUATE, decided, ActorRole.ONBOARDING_SYSTEM, e3(), 200, null);
        exchange(EVALUATE, sanctioned, ActorRole.ONBOARDING_SYSTEM, e7(), 200, null);
        relayEverything();
        exchange(DECIDE, decided, l2, decision("FREEZE_ASSETS", 1), 200, null);
        relayEverything();

        exchange(VIEW, undecided, l2, null, 200, null);
        exchange(VIEW, decided, l2, null, 200, null);
        exchange(VIEW, sanctioned, ActorRole.MLRO, null, 200, null);

        exchange(VIEW, undecided, null, null, 401, "caller-not-identified");
        exchange(VIEW, undecided, ActorRole.FRONT_OFFICE, null, 403, "permission-denied");
        exchange(VIEW, "C-CT-UNKNOWN", l2, null, 404, "customer-not-found");

        assertNoDisagreement();
    }

    @Test
    @Order(13)
    @DisplayName("getFrontOfficeStatus: every answer the contract lists is the one the service gives")
    void shouldMatchTheContractOnTheFrontOfficeStatus() {
        var active = newNumber();
        var pending = newNumber();
        exchange(EVALUATE, active, ActorRole.ONBOARDING_SYSTEM, e1(), 200, null);
        exchange(EVALUATE, pending, ActorRole.ONBOARDING_SYSTEM, e3(), 200, null);
        relayEverything();

        var green = exchange(STATUS, active, ActorRole.FRONT_OFFICE, null, 200, null);
        var yellow = exchange(STATUS, pending, ActorRole.FRONT_OFFICE, null, 200, null);
        assertThat(green.path("status").asString("")).isEqualTo("ACTIVE");
        assertThat(yellow.path("status").asString("")).isEqualTo("VERIFICATION_PENDING");

        exchange(STATUS, active, null, null, 401, "caller-not-identified");
        exchange(STATUS, "C-CT-UNKNOWN", ActorRole.FRONT_OFFICE, null, 404, "customer-not-found");

        assertNoDisagreement();
    }

    @Test
    @Order(14)
    @DisplayName("customer-number-missing is not reachable over HTTP: an empty segment is refused before the route, as the contract says")
    void shouldNotReachCustomerNumberMissingOverHttp() throws Exception {
        callAs(ActorRole.ONBOARDING_SYSTEM);

        var emptySegment = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port
                        + "/api/risk-profiles//evaluations")).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(e3())).build(), HttpResponse.BodyHandlers.ofString());
        var semicolon = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port
                        + "/api/risk-profiles/;/evaluations")).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(e3())).build(), HttpResponse.BodyHandlers.ofString());

        assertThat(emptySegment.statusCode()).as(emptySegment.body()).isEqualTo(400);
        assertThat(emptySegment.body()).contains(PROBLEM + "request-not-handled")
                .doesNotContain("customer-number-missing");
        assertThat(semicolon.statusCode()).as(semicolon.body()).isEqualTo(404);
        assertThat(semicolon.body()).contains(PROBLEM + "request-not-handled")
                .doesNotContain("customer-number-missing");
    }

    // ================================================================== what was observed, and what is listed (last)

    @Test
    @Order(99)
    @DisplayName("the answers observed are exactly the answers the contract lists, but for the ones that cannot be had over HTTP")
    void shouldHaveObservedExactlyWhatTheContractLists() {
        var listed = CONTRACT.answers();

        assertThat(listed).as("every excuse names an answer the contract lists").containsAll(NOT_REACHABLE_OVER_HTTP.keySet());
        var neverGiven = new TreeSet<>(listed);
        neverGiven.removeAll(OBSERVED);
        neverGiven.removeAll(NOT_REACHABLE_OVER_HTTP.keySet());
        var notListed = new TreeSet<>(OBSERVED);
        notListed.removeAll(listed);

        assertThat(neverGiven).as("answers the contract lists that the service never gave in this run").isEmpty();
        assertThat(notListed).as("answers the service gave that the contract does not list").isEmpty();
    }
}
