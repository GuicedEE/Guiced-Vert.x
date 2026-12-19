// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.auth.otp;

import com.guicedee.client.utils.Discovery;

import com.guicedee.client.utils.ClassLoading;

import com.guicedee.client.Environment;
import com.guicedee.client.IGuiceContext;
import com.guicedee.vertx.auth.IGuicedAuthenticationProvider;
import io.vertx.ext.auth.authentication.AuthenticationProvider;
import lombok.extern.log4j.Log4j2;

import java.util.ServiceLoader;
import java.util.Set;

/**
 * Auto-discovered OTP authentication provider for Guiced.
 * <p>
 * Activated <strong>only</strong> when an {@link OtpAuthOptions} annotation is found
 * on a class or {@code package-info.java}. Creates either a {@link io.vertx.ext.auth.otp.hotp.HotpAuth} or
 * {@link io.vertx.ext.auth.otp.totp.TotpAuth} instance based on the configured {@link OtpType}.
 * <p>
 * <strong>Requires</strong> an {@link IOtpAuthenticatorService} SPI implementation
 * to provide authenticator fetch/update callbacks for the storage backend.
 *
 * <h2>Environment variable overrides</h2>
 * <ul>
 *   <li>{@code VERTX_AUTH_OTP_TYPE} — {@code TOTP} or {@code HOTP}</li>
 *   <li>{@code VERTX_AUTH_OTP_PASSWORD_LENGTH} — 6, 7, or 8</li>
 *   <li>{@code VERTX_AUTH_OTP_AUTH_ATTEMPTS_LIMIT}</li>
 *   <li>{@code VERTX_AUTH_OTP_PERIOD} — TOTP period in seconds</li>
 *   <li>{@code VERTX_AUTH_OTP_LOOK_AHEAD_WINDOW} — HOTP resync window</li>
 *   <li>{@code VERTX_AUTH_OTP_COUNTER} — HOTP initial counter</li>
 * </ul>
 */
@Log4j2
public class OtpAuthenticationProvider implements IGuicedAuthenticationProvider {
    /**
     * Default Constructor for OtpAuthenticationProvider
     */
    public OtpAuthenticationProvider() {
        // No config required
    }

    private static AuthenticationProvider otpAuth;

    public static synchronized AuthenticationProvider getOtpAuth() {
        return otpAuth;
    }

    private static OtpAuthOptions otpAuthOptions;

    public static synchronized OtpAuthOptions getOtpAuthOptions() {
        return otpAuthOptions;
    }

    @Override
    public AuthenticationProvider getAuthenticationProvider() {
        return initializeProvider();
    }

    private static synchronized AuthenticationProvider initializeProvider() {
        otpAuthOptions = Discovery.singleAnnotation(OtpAuthOptions.class).orElse(null);

        if (otpAuthOptions == null) {
            log.debug("No @OtpAuthOptions annotation found — OTP provider not activated");
            return null;
        }

        // Discover the authenticator service SPI
        IOtpAuthenticatorService authService = discoverAuthenticatorService();
        if (authService == null) {
            log.error("@OtpAuthOptions found but no IOtpAuthenticatorService SPI registered — "
                    + "OTP provider cannot function without authenticator fetch/update callbacks");
            return null;
        }

        try {
            OtpType type = OtpType.valueOf(env("TYPE", otpAuthOptions.type().name()));
            int passwordLength =
                    Integer.parseInt(env("PASSWORD_LENGTH", String.valueOf(otpAuthOptions.passwordLength())));
            int authAttemptsLimit =
                    Integer.parseInt(env("AUTH_ATTEMPTS_LIMIT", String.valueOf(otpAuthOptions.authAttemptsLimit())));

            otpAuth = switch (type) {
                case TOTP -> {
                    int period = Integer.parseInt(env("PERIOD", String.valueOf(otpAuthOptions.period())));
                    var opts = new io.vertx.ext.auth.otp.totp.TotpAuthOptions()
                            .setPasswordLength(passwordLength)
                            .setAuthAttemptsLimit(authAttemptsLimit)
                            .setPeriod(period);
                    var totp = io.vertx.ext.auth.otp.totp.TotpAuth.create(opts);
                    totp.authenticatorFetcher(authService.authenticatorFetcher());
                    totp.authenticatorUpdater(authService.authenticatorUpdater());
                    log.info(
                            "TOTP authentication provider created: passwordLength={}, period={}s, attemptsLimit={}",
                            passwordLength,
                            period,
                            authAttemptsLimit);
                    yield totp;
                }
                case HOTP -> {
                    int lookAheadWindow = Integer.parseInt(
                            env("LOOK_AHEAD_WINDOW", String.valueOf(otpAuthOptions.lookAheadWindow())));
                    long counter = Long.parseLong(env("COUNTER", String.valueOf(otpAuthOptions.counter())));
                    var opts = new io.vertx.ext.auth.otp.hotp.HotpAuthOptions()
                            .setPasswordLength(passwordLength)
                            .setAuthAttemptsLimit(authAttemptsLimit)
                            .setLookAheadWindow(lookAheadWindow)
                            .setCounter(counter);
                    var hotp = io.vertx.ext.auth.otp.hotp.HotpAuth.create(opts);
                    hotp.authenticatorFetcher(authService.authenticatorFetcher());
                    hotp.authenticatorUpdater(authService.authenticatorUpdater());
                    log.info(
                            "HOTP authentication provider created: passwordLength={}, lookAheadWindow={}, counter={}, attemptsLimit={}",
                            passwordLength,
                            lookAheadWindow,
                            counter,
                            authAttemptsLimit);
                    yield hotp;
                }
            };

            return otpAuth;
        } catch (Exception e) {
            log.error("Failed to create OTP authentication provider", e);
            return null;
        }
    }

    // ── SPI discovery ───────────────────────────────────

    private static IOtpAuthenticatorService discoverAuthenticatorService() {
        Set<IOtpAuthenticatorService> services = IGuiceContext.instance()
                .getLoader(IOtpAuthenticatorService.class, true, ServiceLoader.load(IOtpAuthenticatorService.class));
        if (services.isEmpty()) {
            return null;
        }
        IOtpAuthenticatorService service = services.iterator().next();
        log.info("Discovered IOtpAuthenticatorService: {}", service.getClass().getName());
        return service;
    }

    // ── Env helpers ─────────────────────────────────────

    static String env(String property, String defaultValue) {
        return Environment.getSystemPropertyOrEnvironment("VERTX_AUTH_OTP_" + property, defaultValue);
    }

    /**
     * Resets all state — for testing purposes.
     */
    public static synchronized void reset() {
        otpAuth = null;
        otpAuthOptions = null;
    }

    @Override
    public Integer sortOrder() {
        return 110;
    }
}
