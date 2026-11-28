package com.gs5.kycaml.risk.adapters.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * D-13 to D-16, design addendum 2026-11-09 (3): the real identity source, end to end. No resolver is
 * replaced here: the token is checked by the resource server against a JWK set served locally, and the
 * claims are mapped by the production resolver.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.booking-centres.0de00000-0000-0000-0000-00000000000d=DE",
        "app.outbox.relay.poll-interval=PT1H"})
@Testcontainers
class IdentityIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    private static final TestTokens KEYS = TestTokens.generate("kid-1");
    private static final TestTokens STRANGER = TestTokens.generate("kid-1");
    private static final AtomicInteger NUMBERS = new AtomicInteger();
    private static final String CUSTOMER = """
            {"profileClass":"INDIVIDUAL_EMPLOYED","residence":{"country":"DE","riskClass":"LOW"},
             "citizenships":[{"country":"DE","riskClass":"LOW"}],"birth":{"country":"DE","riskClass":"LOW"},
             "loginCountry":"DE","channel":"BRANCH","highRiskProductRequest":false,"adverseMediaClass":"NONE",
             "sanctionsMatch":false,"terroristLink":false,"forgedIdentity":false}
            """;

    @DynamicPropertySource
    static void identity(DynamicPropertyRegistry registry) {
        var jwks = KEYS.serveJwks();
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", () -> jwks);
        registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> TestTokens.ISSUER);
        registry.add("spring.security.oauth2.resourceserver.jwt.audiences", () -> TestTokens.AUDIENCE);
    }

    @LocalServerPort
    private int port;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> send(String method, String path, String token, String contentType, String body)
            throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> view(String token) throws Exception {
        return send("GET", "/api/risk-profiles/C-ID-NOBODY", token, null, null);
    }

    private static void assertNotIdentified(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(401);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("application/problem+json");
        assertThat(response.body()).contains("\"type\":\"urn:problem-type:risk:caller-not-identified\"");
        assertThat(response.headers().allValues("Cache-Control")).anySatisfy(v -> assertThat(v).contains("no-store"));
    }

    // ------------------------------------------------------------------ accepted

    @Test
    @DisplayName("a valid token of the onboarding system evaluates (200)")
    void shouldAdmitAValidOnboardingToken() throws Exception {
        var token = KEYS.sign(TestTokens.claims("ONBOARDING_SYSTEM"));

        var response = send("POST", "/api/risk-profiles/C-ID-" + NUMBERS.incrementAndGet() + "/evaluations", token,
                "application/json", CUSTOMER);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    }

    @Test
    @DisplayName("a valid L2 token is identified: an unknown customer is 404, not 401")
    void shouldIdentifyAValidAnalystToken() throws Exception {
        var response = view(KEYS.sign(TestTokens.claims("AML_ANALYST_L2")));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(404);
    }

    @Test
    @DisplayName("a role claim that is a single string is accepted as one role")
    void shouldAcceptASingleStringRole() throws Exception {
        var claims = TestTokens.claims("MLRO");
        claims.put("roles", "MLRO");

        assertThat(view(KEYS.sign(claims)).statusCode()).isEqualTo(404);
    }

    @Test
    @DisplayName("a role the token grants decides what is allowed: front office may not view risk (403)")
    void shouldApplyTheRoleFromTheToken() throws Exception {
        assertThat(view(KEYS.sign(TestTokens.claims("FRONT_OFFICE"))).statusCode()).isEqualTo(403);
    }

    // ------------------------------------------------------------------ refused: no token, bad token

    @Test
    @DisplayName("no token: 401 caller-not-identified")
    void shouldRefuseNoToken() throws Exception {
        assertNotIdentified(view(null));
    }

    @Test
    @DisplayName("a token that is not a JWT: the same constant 401, no detail from the token parser")
    void shouldRefuseGarbage() throws Exception {
        var response = view("not-a-jwt");

        assertNotIdentified(response);
        assertThat(response.body()).doesNotContain("Malformed").doesNotContain("Jwt").doesNotContain("invalid_token");
        assertThat(response.headers().firstValue("WWW-Authenticate").orElse("")).startsWith("Bearer")
                .doesNotContain("error_description");
    }

    static Stream<Arguments> badTokens() {
        Function<Function<Map<String, Object>, Map<String, Object>>, String> signed =
                change -> KEYS.sign(change.apply(TestTokens.claims("AML_ANALYST_L2")));
        var now = Instant.now().getEpochSecond();
        return Stream.of(
                Arguments.of("expired", signed.apply(c -> with(c, "exp", now - 120))),
                Arguments.of("not yet valid", signed.apply(c -> with(c, "nbf", now + 600))),
                Arguments.of("wrong issuer", signed.apply(c -> with(c, "iss", "https://login.microsoftonline.com/other/v2.0"))),
                Arguments.of("wrong audience", signed.apply(c -> with(c, "aud", "api://someone-else"))),
                Arguments.of("signed by another key with the same kid", STRANGER.sign(TestTokens.claims("AML_ANALYST_L2"))),
                Arguments.of("alg none", TestTokens.unsigned(TestTokens.claims("AML_ANALYST_L2"))),
                Arguments.of("two roles of this service (D-15)", signed.apply(c -> with(c, "roles", List.of("AML_ANALYST_L1", "MLRO")))),
                Arguments.of("no role claim", signed.apply(c -> without(c, "roles"))),
                Arguments.of("no role of this service", signed.apply(c -> with(c, "roles", List.of("Directory.Read")))),
                Arguments.of("a role of another application beside one of this service (D-23, SR-02)",
                        signed.apply(c -> with(c, "roles", List.of("Directory.Read", "MLRO", "SomeOtherApp.Admin")))),
                Arguments.of("one role of another application beside one of this service, MLRO last (D-23)",
                        signed.apply(c -> with(c, "roles", List.of("MLRO", "SomeOtherApp.Admin")))),
                Arguments.of("an empty role list", signed.apply(c -> with(c, "roles", List.of()))),
                Arguments.of("role not matching exactly", signed.apply(c -> with(c, "roles", List.of("aml_analyst_l2")))),
                Arguments.of("role claim of the wrong type", signed.apply(c -> with(c, "roles", 7))),
                Arguments.of("no booking centre", signed.apply(c -> without(c, "booking_centre"))),
                Arguments.of("booking centre not a UUID", signed.apply(c -> with(c, "booking_centre", "DE"))),
                Arguments.of("booking centre of the wrong type", signed.apply(c -> with(c, "booking_centre", List.of(TestTokens.DE_CENTRE)))),
                Arguments.of("booking centre not in scope (D-16)", signed.apply(c -> with(c, "booking_centre", TestTokens.OUT_OF_SCOPE_CENTRE))),
                Arguments.of("no actor", signed.apply(c -> without(c, "oid"))),
                Arguments.of("blank actor", signed.apply(c -> with(c, "oid", "  "))),
                Arguments.of("actor of the wrong type", signed.apply(c -> with(c, "oid", 42))),
                Arguments.of("no expiry (I-02)", signed.apply(c -> without(c, "exp"))),
                Arguments.of("a non-text element among the roles (I-09)", signed.apply(c -> with(c, "roles", List.of("MLRO", 7)))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("badTokens")
    @DisplayName("an invalid token or claims that do not name exactly one identity, role and centre: 401")
    void shouldRefuseABadToken(String attack, String token) throws Exception {
        assertNotIdentified(view(token));
    }

    @Test
    @DisplayName("a token in the query string is not read")
    void shouldIgnoreATokenInTheQuery() throws Exception {
        var token = KEYS.sign(TestTokens.claims("AML_ANALYST_L2"));

        assertNotIdentified(send("GET", "/api/risk-profiles/C-ID-NOBODY?access_token=" + token, null, null, null));
    }

    @Test
    @DisplayName("a token in a form body is not read: the body stays unread before identification")
    void shouldIgnoreATokenInAFormBody() throws Exception {
        var token = KEYS.sign(TestTokens.claims("ONBOARDING_SYSTEM"));

        assertNotIdentified(send("POST", "/api/risk-profiles/C-ID-FORM/evaluations", null,
                "application/x-www-form-urlencoded", "access_token=" + token));
    }

    @Test
    @DisplayName("a POST with a valid token needs no CSRF token: the API is stateless")
    void shouldNotRequireCsrf() throws Exception {
        var token = KEYS.sign(TestTokens.claims("ONBOARDING_SYSTEM"));

        var response = send("POST", "/api/risk-profiles/C-ID-" + NUMBERS.incrementAndGet() + "/evaluations", token,
                "application/json", CUSTOMER);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(response.headers().allValues("Set-Cookie")).as("no session").isEmpty();
    }

    private static Map<String, Object> with(Map<String, Object> claims, String name, Object value) {
        var copy = new HashMap<>(claims);
        copy.put(name, value);
        return copy;
    }

    private static Map<String, Object> without(Map<String, Object> claims, String name) {
        var copy = new HashMap<>(claims);
        copy.remove(name);
        return copy;
    }

    // ------------------------------------------------------------------ review round I-01 to I-10

    private static String everythingOf(HttpResponse<String> response) {
        return response.statusCode() + " | " + response.headers().firstValue("Content-Type").orElse("-") + " | "
                + response.headers().allValues("WWW-Authenticate") + " | "
                + response.headers().allValues("Cache-Control") + " | " + response.body();
    }

    @Test
    @DisplayName("I-04: every 'not identified' answer is identical: no token, a broken token, valid token with unusable claims")
    void shouldAnswerEveryNotIdentifiedCaseIdentically() throws Exception {
        var twoRoles = TestTokens.claims("MLRO");
        twoRoles.put("roles", List.of("MLRO", "AML_ANALYST_L1"));

        var noToken = everythingOf(view(null));
        var garbage = everythingOf(view("not-a-jwt"));
        var forged = everythingOf(view(STRANGER.sign(TestTokens.claims("MLRO"))));
        var unusableClaims = everythingOf(view(KEYS.sign(twoRoles)));

        assertThat(noToken).contains("401").contains("[Bearer]").contains("\"instance\":\"/api/risk-profiles\"");
        assertThat(garbage).isEqualTo(noToken);
        assertThat(forged).isEqualTo(noToken);
        assertThat(unusableClaims).isEqualTo(noToken);
    }

    @Test
    @DisplayName("I-04: the same identical answer on the other three routes")
    void shouldAnswerNotIdentifiedIdenticallyOnEveryRoute() throws Exception {
        var expected = everythingOf(view(null));

        assertThat(everythingOf(send("GET", "/api/risk-profiles/C-ID-X/front-office-status", null, null, null)))
                .isEqualTo(expected);
        assertThat(everythingOf(send("POST", "/api/risk-profiles/C-ID-X/evaluations", null, "application/json", "{}")))
                .isEqualTo(expected);
        assertThat(everythingOf(send("POST", "/api/risk-profiles/C-ID-X/decisions", "not-a-jwt", "application/json", "{}")))
                .isEqualTo(expected);
    }

    @Test
    @DisplayName("I-06: tokens with unknown key ids do not make the service fetch the key set at the caller's rate")
    void shouldNotFetchTheKeySetForEveryUnknownKeyId() throws Exception {
        assertThat(view(KEYS.sign(TestTokens.claims("MLRO"))).statusCode()).isEqualTo(404);
        var before = KEYS.fetches.get();

        for (var i = 0; i < 25; i++) {
            var token = STRANGER.sign(Map.of("alg", "RS256", "typ", "JWT", "kid", "unknown-" + i),
                    TestTokens.claims("MLRO"));
            assertNotIdentified(view(token));
        }

        assertThat(KEYS.fetches.get() - before).as("outbound key set fetches caused by 25 unknown key ids")
                .isLessThanOrEqualTo(2);
        assertThat(view(KEYS.sign(TestTokens.claims("MLRO"))).statusCode()).as("known keys keep working").isEqualTo(404);
    }

    @ParameterizedTest(name = "GET {0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"/.well-known/oauth-protected-resource",
            "/.well-known/oauth-protected-resource/api/risk-profiles/C-ID-SECRET", "/logout", "/login"})
    @DisplayName("I-07, I-09: Spring Security's own endpoints do not exist here: the constant 404")
    void shouldNotServeSpringSecurityEndpoints(String path) throws Exception {
        var response = send("GET", path, null, null, null);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(404);
        assertThat(response.body()).contains("urn:problem-type:risk:request-not-handled")
                .doesNotContain("resource").doesNotContain("localhost").doesNotContain("C-ID-SECRET");
    }

    // ------------------------------------------------------------------ review round 2026-11-28 (SR-04, SR-03, CR-03)

    /** What a raw HTTP/1.1 exchange put on the wire: the status line, the header lines but Date, the body bytes. */
    private record Wire(String statusLine, List<String> headers, String body) {
    }

    /**
     * One request on a raw socket, the response read to the end of the connection, so that the framing the
     * server chose (Content-Length, or chunked) is what is compared, not what an HTTP client makes of it.
     */
    private Wire raw(String requestLine, String token, String body) throws IOException {
        var headers = new StringBuilder();
        if (token != null) {
            headers.append("Authorization: Bearer ").append(token).append("\r\n");
        }
        if (body != null) {
            headers.append("Content-Type: application/json\r\nContent-Length: ")
                    .append(body.getBytes(StandardCharsets.UTF_8).length).append("\r\n");
        }
        return exchange(requestLine, headers.toString(), body);
    }

    private Wire exchange(String requestLine, String headerLines, String body) throws IOException {
        try (var socket = new Socket("localhost", port)) {
            socket.setSoTimeout(10_000);
            var request = requestLine + " HTTP/1.1\r\nHost: localhost:" + port + "\r\nConnection: close\r\n"
                    + headerLines + "\r\n" + (body == null ? "" : body);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            var text = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
            var split = text.indexOf("\r\n\r\n");
            assertThat(split).as("a complete response head in: " + text).isPositive();
            var lines = new ArrayList<>(List.of(text.substring(0, split).split("\r\n")));
            var statusLine = lines.removeFirst();
            lines.removeIf(line -> line.regionMatches(true, 0, "Date:", 0, "Date:".length()));
            lines.sort(String::compareTo);
            return new Wire(statusLine, lines, text.substring(split + 4));
        }
    }

    private static final String VIEW = "GET /api/risk-profiles/C-ID-FRAME";

    @Test
    @DisplayName("SR-04: every not-identified answer has the same HTTP framing, whoever writes it: no token, forged, garbage, expired, unusable claims")
    void shouldFrameEveryNotIdentifiedAnswerTheSame() throws Exception {
        // Given
        var twoRoles = TestTokens.claims("MLRO");
        twoRoles.put("roles", List.of("MLRO", "AML_ANALYST_L1"));
        var expired = TestTokens.claims("MLRO");
        expired.put("exp", Instant.now().getEpochSecond() - 120);

        // When
        var noToken = raw(VIEW, null, null);

        // Then
        assertThat(noToken.statusLine()).isEqualTo("HTTP/1.1 401 ");
        assertThat(noToken.headers()).anyMatch(h -> h.equalsIgnoreCase("WWW-Authenticate: Bearer"));
        assertThat(raw(VIEW, STRANGER.sign(TestTokens.claims("MLRO")), null)).as("forged token").isEqualTo(noToken);
        assertThat(raw(VIEW, "not-a-jwt", null)).as("garbage token").isEqualTo(noToken);
        assertThat(raw(VIEW, KEYS.sign(expired), null)).as("expired token").isEqualTo(noToken);
        assertThat(raw(VIEW, KEYS.sign(twoRoles), null)).as("valid token, unusable claims").isEqualTo(noToken);
    }

    @Test
    @DisplayName("SR-04: the same framing on the other three routes, with a token the resource server refuses and with none")
    void shouldFrameTheNotIdentifiedAnswerTheSameOnEveryRoute() throws Exception {
        var reference = raw(VIEW, null, null);
        var forged = STRANGER.sign(TestTokens.claims("MLRO"));

        for (var route : List.of("GET /api/risk-profiles/C-ID-FRAME/front-office-status",
                "POST /api/risk-profiles/C-ID-FRAME/evaluations", "POST /api/risk-profiles/C-ID-FRAME/decisions")) {
            assertThat(raw(route, null, "{}")).as("no token, " + route).isEqualTo(reference);
            assertThat(raw(route, forged, "{}")).as("forged token, " + route).isEqualTo(reference);
        }
    }

    static Stream<String> requestsToARouteThatTheRouteDoesNotTake() {
        return Stream.of(
                "OPTIONS /api/risk-profiles/C-ID-FRAME",
                "OPTIONS /api/risk-profiles/C-ID-FRAME/evaluations",
                "OPTIONS /api/risk-profiles/C-ID-FRAME/decisions",
                "OPTIONS /api/risk-profiles/C-ID-FRAME/front-office-status",
                "GET /api/risk-profiles/C-ID-FRAME/evaluations", "PUT /api/risk-profiles/C-ID-FRAME/evaluations",
                "DELETE /api/risk-profiles/C-ID-FRAME/evaluations", "PATCH /api/risk-profiles/C-ID-FRAME/evaluations",
                "GET /api/risk-profiles/C-ID-FRAME/decisions", "PUT /api/risk-profiles/C-ID-FRAME/decisions",
                "DELETE /api/risk-profiles/C-ID-FRAME/decisions", "PATCH /api/risk-profiles/C-ID-FRAME/decisions",
                "POST /api/risk-profiles/C-ID-FRAME", "PUT /api/risk-profiles/C-ID-FRAME",
                "DELETE /api/risk-profiles/C-ID-FRAME", "PATCH /api/risk-profiles/C-ID-FRAME",
                "POST /api/risk-profiles/C-ID-FRAME/front-office-status",
                "PUT /api/risk-profiles/C-ID-FRAME/front-office-status",
                "DELETE /api/risk-profiles/C-ID-FRAME/front-office-status",
                "PATCH /api/risk-profiles/C-ID-FRAME/front-office-status");
    }

    @ParameterizedTest(name = "no token: {0}")
    @MethodSource("requestsToARouteThatTheRouteDoesNotTake")
    @DisplayName("CR-03, SR-03 (D-36): OPTIONS, or a method the route does not take, with no token is the constant 401, framed like every other")
    void shouldAnswerTheConstantNotIdentifiedWhenNoTokenUsesAMethodTheRouteDoesNotTake(String request) throws Exception {
        var constant = raw(VIEW, null, null);

        var answer = raw(request, null, request.startsWith("POST") || request.startsWith("PUT")
                || request.startsWith("PATCH") ? "{}" : null);

        assertThat(constant.statusLine()).isEqualTo("HTTP/1.1 401 ");
        assertThat(answer).isEqualTo(constant);
    }

    @Test
    @DisplayName("SR-03: a CORS preflight with no token is the constant 401 too")
    void shouldAnswerAPreflightWithNoTokenWithTheConstantNotIdentified() throws Exception {
        var constant = raw(VIEW, null, null);

        var preflight = exchange("OPTIONS /api/risk-profiles/C-ID-FRAME/evaluations",
                "Origin: https://attacker.example\r\nAccess-Control-Request-Method: POST\r\n", null);

        assertThat(preflight).isEqualTo(constant);
    }

    @ParameterizedTest(name = "valid token: {0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"DELETE /api/risk-profiles/C-ID-FRAME",
            "GET /api/risk-profiles/C-ID-FRAME/evaluations", "PUT /api/risk-profiles/C-ID-FRAME/decisions"})
    @DisplayName("SR-03, as before: with a valid token a method the route does not take is still the constant request-not-handled (405)")
    void shouldKeepAnsweringAWrongMethodWithAValidTokenAsNotHandled(String request) throws Exception {
        var answer = raw(request, KEYS.sign(TestTokens.claims("AML_ANALYST_L2")), null);

        assertThat(answer.statusLine()).isEqualTo("HTTP/1.1 405 ");
        assertThat(answer.body()).contains("urn:problem-type:risk:request-not-handled")
                .doesNotContain("C-ID-FRAME").doesNotContain("\"path\"").doesNotContain("timestamp");
    }

    @Test
    @DisplayName("SR-11 (D-36): a validly signed token whose caller is not identified gets the constant 401 for OPTIONS and a method the route does not take, like no token")
    void shouldAnswerTheConstantNotIdentifiedToASignedTokenWhoseCallerIsNotIdentified() throws Exception {
        var constant = raw(VIEW, null, null);
        var withoutCentre = new java.util.LinkedHashMap<>(TestTokens.claims("MLRO"));
        withoutCentre.remove("booking_centre");
        var variants = new java.util.LinkedHashMap<String, Map<String, Object>>();
        variants.put("a role of another application", with(TestTokens.claims("MLRO"), "roles", List.of("Directory.Read")));
        variants.put("our role beside another application's", with(TestTokens.claims("MLRO"), "roles",
                List.of("MLRO", "Directory.Read")));
        variants.put("the same role twice", with(TestTokens.claims("MLRO"), "roles", List.of("MLRO", "MLRO")));
        variants.put("no booking centre", withoutCentre);
        variants.put("a booking centre that is not in scope", with(TestTokens.claims("MLRO"), "booking_centre",
                "05000000-0000-0000-0000-000000000005"));

        variants.forEach((name, claims) -> requestsToARouteThatTheRouteDoesNotTake().forEach(request -> {
            try {
                var answer = raw(request, KEYS.sign(claims), request.startsWith("POST") || request.startsWith("PUT")
                        || request.startsWith("PATCH") ? "{}" : null);
                assertThat(answer).as(name + ": " + request).isEqualTo(constant);
            } catch (IOException unreachable) {
                throw new java.io.UncheckedIOException(unreachable);
            }
        }));
    }

    @ParameterizedTest(name = "no token: {0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"GET /nothing-here", "GET /api/risk-profiles",
            "GET /api/risk-profiles/C-ID-FRAME/unknown", "POST /api/risk-profiles/C-ID-FRAME/evaluations/extra"})
    @DisplayName("SR-03, as before: an unknown path stays the constant 404 for a caller with no token (it is no route)")
    void shouldKeepAnsweringAnUnknownPathAsNotHandled(String request) throws Exception {
        var answer = raw(request, null, request.startsWith("POST") ? "{}" : null);

        assertThat(answer.statusLine()).isEqualTo("HTTP/1.1 404 ");
        assertThat(answer.body()).contains("urn:problem-type:risk:request-not-handled");
    }

    @Test
    @DisplayName("D-36, as before: TRACE and OPTIONS * stay the container's refusals; they are not the not-identified answer")
    void shouldLeaveTraceAndOptionsStarToTheContainer() throws Exception {
        var trace = raw("TRACE /api/risk-profiles/C-ID-FRAME", null, null);
        var star = raw("OPTIONS *", null, null);

        assertThat(trace.statusLine()).isEqualTo("HTTP/1.1 405 ");
        assertThat(trace.body()).doesNotContain("caller-not-identified");
        assertThat(star.statusLine()).doesNotContain("401");
        assertThat(star.body()).doesNotContain("caller-not-identified");
    }
}
