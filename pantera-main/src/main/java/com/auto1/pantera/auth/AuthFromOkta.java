/*
 * Copyright (c) 2025-2026 Auto1 Group
 * Maintainers: Auto1 DevOps Team
 * Lead Maintainer: Ayd Asraf
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License v3.0.
 *
 * Originally based on Artipie (https://github.com/artipie/artipie), MIT License.
 */
package com.auto1.pantera.auth;

import com.auto1.pantera.http.auth.AuthUser;
import com.auto1.pantera.http.auth.Authentication;
import com.auto1.pantera.http.log.EcsLogger;
import java.io.IOException;
import java.util.Optional;

/**
 * Authentication based on Okta OIDC (Authorization Code flow with sessionToken).
 */
public final class AuthFromOkta implements Authentication {

    private final OktaOidcClient client;

    private final OktaUserProvisioning provisioning;

    public AuthFromOkta(final OktaOidcClient client,
        final OktaUserProvisioning provisioning) {
        this.client = client;
        this.provisioning = provisioning;
    }

    @Override
    public Optional<AuthUser> user(final String username, final String password) {
        Optional<AuthUser> res = Optional.empty();
        if (username == null || password == null) {
            return res;
        }
        try {
            final OktaOidcClient.OktaAuthResult okta = this.client.authenticate(
                username, password, OktaAuthContext.mfaCode(), OktaAuthContext.interactive()
            );
            if (okta != null) {
                this.provisioning.provision(okta.username(), okta.email(), okta.groups());
                res = Optional.of(new AuthUser(okta.username(), "okta"));
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            OktaOidcClient.unavailable().note();
            EcsLogger.error("com.auto1.pantera.auth")
                .message("Okta authentication interrupted")
                .eventCategory("authentication")
                .eventAction("login")
                .eventOutcome("failure")
                .field("user.name", username)
                .error(interrupted)
                .field("log.source", "application")
                .log();
        } catch (final IOException err) {
            // Okta cannot be reached: not a failed login of this user.
            OktaOidcClient.unavailable().note();
            EcsLogger.error("com.auto1.pantera.auth")
                .message("Okta authentication failed")
                .eventCategory("authentication")
                .eventAction("login")
                .eventOutcome("failure")
                .field("user.name", username)
                .error(err)
                .field("log.source", "application")
                .log();
        }
        return res;
    }

    @Override
    public String toString() {
        return String.format("%s()", this.getClass().getSimpleName());
    }
}
