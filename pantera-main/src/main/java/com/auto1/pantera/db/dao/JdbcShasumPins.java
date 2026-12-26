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
package com.auto1.pantera.db.dao;

import com.auto1.pantera.terraform.ShasumPins;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * The {@link ShasumPins} in the {@code terraform_package_pins} table (V156),
 * shared by every node.
 *
 * <p>A pin is one {@code INSERT ... ON CONFLICT DO NOTHING} followed by a
 * read of the stored sum, in one transaction. When two nodes pin different
 * sums of one package at once, the second insert waits for the first to
 * commit and does nothing; its read then sees the first sum, so both nodes
 * agree on one pin. Scope, provider, platform and the sum are kept in lower
 * case.</p>
 *
 * @since 2.2.21
 */
public final class JdbcShasumPins implements ShasumPins {

    /**
     * Pins a sum unless the package has one.
     */
    private static final String PIN = String.join(
        " ",
        "INSERT INTO terraform_package_pins (scope, provider, version, platform, shasum)",
        "VALUES (?, ?, ?, ?, ?)",
        "ON CONFLICT (scope, provider, version, platform) DO NOTHING"
    );

    /**
     * Reads the pinned sum of a package.
     */
    private static final String READ = String.join(
        " ",
        "SELECT shasum FROM terraform_package_pins",
        "WHERE scope = ? AND provider = ? AND version = ? AND platform = ?"
    );

    /**
     * Database.
     */
    private final DataSource source;

    /**
     * Ctor.
     *
     * @param source Database
     */
    public JdbcShasumPins(final DataSource source) {
        this.source = source;
    }

    @Override
    public Optional<String> pinIfAbsent(
        final String scope, final String provider, final String version,
        final String platform, final String shasum
    ) {
        final String sum = ShasumPins.sum(shasum);
        final Pin pin = new Pin(scope, provider, version, platform);
        try (Connection conn = this.source.getConnection()) {
            final boolean auto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement stmt = conn.prepareStatement(JdbcShasumPins.PIN)) {
                    pin.bind(stmt);
                    stmt.setString(5, sum);
                    stmt.executeUpdate();
                }
                final Optional<String> held = JdbcShasumPins.read(conn, pin);
                conn.commit();
                final String stored = held.orElseThrow(
                    () -> new IllegalStateException("A pinned sum was not found after the pin")
                );
                final Optional<String> res;
                if (stored.equals(sum)) {
                    res = Optional.empty();
                } else {
                    res = Optional.of(stored);
                }
                return res;
            } catch (final SQLException | RuntimeException err) {
                conn.rollback();
                throw err;
            } finally {
                conn.setAutoCommit(auto);
            }
        } catch (final SQLException err) {
            throw new IllegalStateException("Failed to pin the sum of a provider package", err);
        }
    }

    @Override
    public Optional<String> pinned(
        final String scope, final String provider, final String version, final String platform
    ) {
        try (Connection conn = this.source.getConnection()) {
            return JdbcShasumPins.read(conn, new Pin(scope, provider, version, platform));
        } catch (final SQLException err) {
            throw new IllegalStateException("Failed to read the pinned sum of a provider package", err);
        }
    }

    /**
     * Read the pinned sum of a package.
     *
     * @param conn Connection
     * @param pin Package
     * @return Sum in lower case, empty when none is pinned
     * @throws SQLException On a database failure
     */
    private static Optional<String> read(final Connection conn, final Pin pin)
        throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement(JdbcShasumPins.READ)) {
            pin.bind(stmt);
            try (ResultSet rows = stmt.executeQuery()) {
                final Optional<String> res;
                if (rows.next()) {
                    res = Optional.of(rows.getString("shasum").trim().toLowerCase(Locale.ROOT));
                } else {
                    res = Optional.empty();
                }
                return res;
            }
        }
    }

    /**
     * The package a pin is for, as the table keys it.
     *
     * @param scope Scope
     * @param provider Provider
     * @param version Version
     * @param platform Platform
     * @since 2.2.21
     */
    private record Pin(String scope, String provider, String version, String platform) {

        /**
         * Ctor: scope, provider and platform in lower case.
         *
         * @param scope Scope
         * @param provider Provider
         * @param version Version
         * @param platform Platform
         */
        Pin {
            scope = scope.toLowerCase(Locale.ROOT); // NOPMD UnusedAssignment - normalises the component
            provider = provider.toLowerCase(Locale.ROOT); // NOPMD UnusedAssignment - normalises the component
            platform = platform.toLowerCase(Locale.ROOT); // NOPMD UnusedAssignment - normalises the component
        }

        /**
         * Bind the key to the first four parameters.
         *
         * @param stmt Statement
         * @throws SQLException On a database failure
         */
        void bind(final PreparedStatement stmt) throws SQLException {
            stmt.setString(1, this.scope);
            stmt.setString(2, this.provider);
            stmt.setString(3, this.version);
            stmt.setString(4, this.platform);
        }
    }
}
