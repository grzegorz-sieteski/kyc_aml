package com.gs5.kycaml.risk.adapters.web;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The three identity settings without which a token check is silently absent (I-01), read from the same
 * prefix as Spring Boot's own resource-server properties. Spring Boot adds the issuer and the audience
 * validator only for a non-empty value, and falls back to issuer discovery when the JWK set URI is empty;
 * so each of them must be present and not blank, or the service does not start. The failure names the
 * setting.
 *
 * <p>The issuer and the key set are named or fetched over HTTPS (CR-08, SR-05): on plain {@code http://}
 * whoever sits on the path could hand the service its own keys, and so any caller. A loopback host over
 * {@code http://} is allowed, which is where the tests serve their keys. The messages name the setting and
 * never print the URL, which can carry a credential.
 *
 * <p>A missing property arrives as {@code null} and is kept as an empty value, which the constraints
 * refuse just the same; {@link ConfiguredIdentityValidator} then has no null to consider.
 */
@Validated
@ConfigurationProperties(prefix = IdentitySettings.PREFIX)
record IdentitySettings(
        @NotBlank(message = IdentitySettings.PREFIX + ".issuer-uri (ISSUER_URI) must be set and not blank")
        String issuerUri,
        @NotEmpty(message = IdentitySettings.PREFIX + ".audiences (TOKEN_AUDIENCE) must name at least one audience")
        List<@NotBlank(message = IdentitySettings.PREFIX + ".audiences (TOKEN_AUDIENCE) must not hold a blank audience")
                String> audiences,
        @NotBlank(message = IdentitySettings.PREFIX + ".jwk-set-uri (JWK_SET_URI) must be set and not blank")
        String jwkSetUri) {

    static final String PREFIX = "spring.security.oauth2.resourceserver.jwt";

    private static final Set<String> LOOPBACK_HOSTS = Set.of("127.0.0.1", "localhost", "[::1]");

    IdentitySettings {
        issuerUri = issuerUri == null ? "" : issuerUri;
        audiences = audiences == null ? List.of() : List.copyOf(audiences);
        jwkSetUri = jwkSetUri == null ? "" : jwkSetUri;
    }

    /** True for a blank value too: {@code @NotBlank} already refuses that one, by its own message. */
    @AssertTrue(message = IdentitySettings.PREFIX + ".issuer-uri (ISSUER_URI) must be an https URL, or a loopback host over http")
    boolean isIssuerUriSecure() {
        return issuerUri.isBlank() || isHttpsOrLoopback(issuerUri);
    }

    /** True for a blank value too: {@code @NotBlank} already refuses that one, by its own message. */
    @AssertTrue(message = IdentitySettings.PREFIX + ".jwk-set-uri (JWK_SET_URI) must be an https URL, or a loopback host over http")
    boolean isJwkSetUriSecure() {
        return jwkSetUri.isBlank() || isHttpsOrLoopback(jwkSetUri);
    }

    /** The scheme and the host are those of the parsed URI, so userinfo, path and query cannot pose as a host. */
    private static boolean isHttpsOrLoopback(String text) {
        try {
            var uri = new URI(text);
            var host = uri.getHost();
            if (uri.getScheme() == null || host == null) {
                return false;
            }
            return "https".equalsIgnoreCase(uri.getScheme())
                    || "http".equalsIgnoreCase(uri.getScheme()) && LOOPBACK_HOSTS.contains(host.toLowerCase(Locale.ROOT));
        } catch (URISyntaxException notAUri) {
            return false;
        }
    }
}
