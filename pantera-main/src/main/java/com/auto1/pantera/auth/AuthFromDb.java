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
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.Optional;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.apache.commons.codec.digest.DigestUtils;
import org.mindrot.jbcrypt.BCrypt;

/**
 * Database-backed authentication.
 * Authenticates users by querying the {@code users} table for username
 * and comparing the password against the stored {@code password_hash}:
 * see {@link #accepts(String, String)} for the stored forms.
 *
 * <p>A user of a {@code security/users} file of type {@code sha256} is
 * stored as a bcrypt hash of the digest the file holds, as 2.2.0 to 2.2.20
 * stored it, with a copy in {@code digest_hash}. While the two are equal,
 * a value that is a digest ({@link #isDigest(String)}) is checked as the
 * digest, as before, which is deprecated and logged, and any other value
 * as the password, by its digest: one bcrypt check either way. A password
 * set in any other way changes {@code password_hash} and ends this.</p>
 *
 * @since 1.21
 */
public final class AuthFromDb implements Authentication {

    /**
     * Auth context name.
     */
    private static final String ARTIPIE = "local";

    /**
     * SQL query to fetch password hash and provider for an enabled user.
     */
    private static final String SQL = String.join(" ",
        "SELECT password_hash, auth_provider, digest_hash",
        "FROM users",
        "WHERE username = ? AND enabled = true"
    );

    /**
     * A hex SHA-256 digest, as {@code DigestUtils.sha256Hex} writes it.
     */
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");

    /**
     * Users whose sign-in with a digest was logged in the last hour on this
     * node. Shared by every instance: the sign-in chain has one, and the
     * old-password check of a password change ({@code UserDao}) makes its own
     * each time.
     */
    private static final Cache<String, Boolean> DIGESTS = Caffeine.newBuilder()
        .expireAfterWrite(Duration.ofHours(1))
        .maximumSize(10_000)
        .build();

    /**
     * Database data source.
     */
    private final DataSource source;

    /**
     * Ctor.
     * @param source Database data source
     */
    public AuthFromDb(final DataSource source) {
        this.source = source;
    }

    /**
     * SQL query to check whether a username exists as a local-provider
     * user with an actual password set. Used by {@link #isAuthoritative}
     * to tell the authentication chain that SSO fallthrough is forbidden
     * for this username.
     *
     * <p>Critically requires {@code password_hash IS NOT NULL AND <> ''}.
     * Users provisioned by SSO (e.g. Okta callback) live in the
     * {@code users} table with {@code auth_provider='local'} OR a
     * specific provider name, but with an empty password_hash. We must
     * NOT claim authority over those users — that would block them from
     * authenticating via the SSO provider that owns them.</p>
     */
    private static final String EXISTS_SQL = String.join(" ",
        "SELECT 1 FROM users",
        "WHERE username = ?",
        "  AND enabled = true",
        "  AND auth_provider = 'local'",
        "  AND password_hash IS NOT NULL",
        "  AND password_hash <> ''",
        "LIMIT 1"
    );

    @Override
    public boolean isAuthoritative(final String name) {
        // Claim authority ONLY over local users who have an actual password
        // hash set. This blocks SSO fall-through for "real" local accounts
        // (e.g. the bootstrap admin) while still letting SSO authenticate
        // users whose local row is just a placeholder with no password.
        if (name == null || name.isEmpty()) {
            return false;
        }
        try (Connection conn = this.source.getConnection();
             PreparedStatement ps = conn.prepareStatement(AuthFromDb.EXISTS_SQL)) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (final Exception ex) {
            EcsLogger.warn("com.auto1.pantera.auth")
                .message("isAuthoritative lookup failed — defaulting to false")
                .eventCategory("authentication")
                .eventAction("db_auth_authoritative")
                .field("user.name", name)
                .error(ex)
                .field("log.source", "application")
                .log();
            return false;
        }
    }

    @Override
    public Optional<AuthUser> user(final String name, final String pass) {
        if (name == null || pass == null) {
            return Optional.empty();
        }
        try (Connection conn = this.source.getConnection();
             PreparedStatement ps = conn.prepareStatement(AuthFromDb.SQL)) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    final String hash = rs.getString("password_hash");
                    final String provider = rs.getString("auth_provider");
                    if (hash == null || hash.isEmpty()) {
                        return Optional.empty();
                    }
                    // Only authenticate pantera-managed users (not SSO)
                    if (!AuthFromDb.ARTIPIE.equals(provider)) {
                        return Optional.empty();
                    }
                    if (hash.equals(rs.getString("digest_hash"))) {
                        return this.sha256File(name, pass, hash);
                    }
                    if (AuthFromDb.accepts(hash, pass)) {
                        // A bare SHA-256 digest (imported before 2.2.0) is
                        // upgraded to bcrypt on a successful login.
                        if (AuthFromDb.bareDigest(hash, pass)) {
                            this.upgradeHashToBcrypt(name, pass);
                        }
                        return Optional.of(new AuthUser(name, AuthFromDb.ARTIPIE));
                    }
                }
            }
            return Optional.empty();
        } catch (final Exception ex) {
            EcsLogger.error("com.auto1.pantera.auth")
                .message("Failed to authenticate user from database")
                .eventCategory("authentication")
                .eventAction("db_auth")
                .eventOutcome("failure")
                .field("user.name", name)
                .error(ex)
                .field("log.source", "application")
                .log();
            return Optional.empty();
        }
    }

    /**
     * Whether a stored password accepts a password, by the rule a login
     * follows for every user but one of a {@code sha256} file: a bcrypt hash
     * of the password, or a bare SHA-256 digest imported before 2.2.0.
     *
     * @param hash Stored password, not empty
     * @param pass Password
     * @return True on a match
     */
    public static boolean accepts(final String hash, final String pass) {
        return hash.startsWith("$2") && BCrypt.checkpw(pass, hash)
            || AuthFromDb.bareDigest(hash, pass);
    }

    /**
     * Whether a value is a hex SHA-256 digest: 64 lower-case hex characters.
     * The password policy refuses such a password.
     *
     * @param value Value
     * @return True for a digest
     */
    public static boolean isDigest(final String value) {
        return AuthFromDb.DIGEST.matcher(value).matches();
    }

    /**
     * Sign in a user of a {@code sha256} file: a digest is checked as the
     * digest and logged, any other value as the password.
     *
     * @param name User name
     * @param pass What the client sent
     * @param hash Stored bcrypt hash of the digest
     * @return The user on a match
     */
    private Optional<AuthUser> sha256File(final String name, final String pass,
        final String hash) {
        final boolean digest = AuthFromDb.isDigest(pass);
        final Optional<AuthUser> user;
        if (BCrypt.checkpw(digest ? pass : DigestUtils.sha256Hex(pass), hash)) {
            if (digest && AuthFromDb.DIGESTS.asMap().putIfAbsent(name, Boolean.TRUE) == null) {
                EcsLogger.warn("com.auto1.pantera.auth")
                    .message(
                        "A user of security/users with type sha256 signed in with the digest "
                            + "the file holds instead of the password. Signing in with the "
                            + "digest is deprecated and will be removed in a later release: "
                            + "sign in with the password. Logged once an hour per user and node"
                    )
                    .eventCategory("authentication")
                    .eventAction("digest_sign_in")
                    .eventOutcome("success")
                    .field("user.name", name)
                    .field("log.source", "application")
                    .log();
            }
            user = Optional.of(new AuthUser(name, AuthFromDb.ARTIPIE));
        } else {
            user = Optional.empty();
        }
        return user;
    }

    /**
     * Whether a stored password is the bare SHA-256 digest of a password.
     * @param hash Stored password
     * @param pass Password
     * @return True on a match
     */
    private static boolean bareDigest(final String hash, final String pass) {
        return hash.equals(DigestUtils.sha256Hex(pass));
    }

    /**
     * Transparently upgrade a legacy SHA-256 hash to bcrypt.
     * Runs asynchronously to avoid slowing down the login response.
     *
     * @param username User whose hash to upgrade
     * @param plaintext Current plaintext password (already verified)
     */
    private void upgradeHashToBcrypt(final String username, final String plaintext) {
        try (Connection conn = this.source.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                 "UPDATE users SET password_hash = ?, updated_at = NOW() "
                     + "WHERE username = ? AND password_hash = ?"
             )) {
            final String bcryptHash = BCrypt.hashpw(plaintext, BCrypt.gensalt());
            ps.setString(1, bcryptHash);
            ps.setString(2, username);
            ps.setString(3, DigestUtils.sha256Hex(plaintext));
            ps.executeUpdate();
            EcsLogger.info("com.auto1.pantera.auth")
                .message("Upgraded password hash from SHA-256 to bcrypt")
                .eventCategory("authentication")
                .eventAction("hash_upgrade")
                .field("user.name", username)
                .field("log.source", "application")
                .log();
        } catch (final Exception ex) {
            EcsLogger.warn("com.auto1.pantera.auth")
                .message("Failed to upgrade password hash to bcrypt")
                .eventCategory("authentication")
                .eventAction("hash_upgrade")
                .eventOutcome("failure")
                .field("user.name", username)
                .error(ex)
                .field("log.source", "application")
                .log();
        }
    }

    @Override
    public String toString() {
        return this.getClass().getSimpleName();
    }
}
