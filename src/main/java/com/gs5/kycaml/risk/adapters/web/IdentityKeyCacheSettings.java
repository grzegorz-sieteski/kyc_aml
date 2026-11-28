package com.gs5.kycaml.risk.adapters.web;

import jakarta.validation.constraints.AssertTrue;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * How long the identity provider's keys are cached before they are fetched again (CR-04, SR-09, D-21): the
 * Nimbus cache time-to-live, set explicitly instead of left to the library's default. A key the provider
 * has revoked stops verifying tokens after at most this long, so the value is bounded: above zero and at
 * most {@link #MAXIMUM}. The property is required; a missing, empty, zero or too large value stops startup,
 * and the message names the property.
 *
 * <p>A missing property arrives as {@code null} and is kept as zero, which the constraint refuses just the
 * same. Below the minimum the cache would be refreshed on nearly every token (CR-11, SR-12).
 */
@Validated
@ConfigurationProperties(prefix = "app.identity")
record IdentityKeyCacheSettings(Duration keyCacheTtl) {

    /** The shortest time a key set is cached. */
    static final Duration MINIMUM = Duration.ofSeconds(1);

    /** The longest time a key set may be served from the cache. */
    static final Duration MAXIMUM = Duration.ofMinutes(5);

    IdentityKeyCacheSettings {
        keyCacheTtl = keyCacheTtl == null ? Duration.ZERO : keyCacheTtl;
    }

    @AssertTrue(message = "app.identity.key-cache-ttl must be set, at least {@link #MINIMUM} and at most PT5M")
    boolean isKeyCacheTtlWithinBounds() {
        return keyCacheTtl.compareTo(MINIMUM) >= 0 && keyCacheTtl.compareTo(MAXIMUM) <= 0;
    }
}
