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

import com.auto1.pantera.http.log.EcsLogger;
import java.io.StringReader;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.json.Json;
import javax.json.JsonArray;
import javax.json.JsonArrayBuilder;
import javax.json.JsonObject;
import javax.json.JsonObjectBuilder;
import javax.sql.DataSource;
import com.auto1.pantera.settings.users.CrudUsers;
import com.auto1.pantera.settings.users.UserAccounts;
import org.mindrot.jbcrypt.BCrypt;

/**
 * PostgreSQL-backed user storage.
 * Drop-in replacement for ManageUsers.
 */
public final class UserDao implements CrudUsers {

    private final DataSource source;

    public UserDao(final DataSource source) {
        this.source = source;
    }

    @Override
    public JsonArray list() {
        final JsonArrayBuilder arr = Json.createArrayBuilder();
        final String sql = String.join(" ",
            "SELECT u.username, u.email, u.enabled, u.auth_provider, u.must_change_password, u.sso_subject,",
            "COALESCE(json_agg(r.name) FILTER (WHERE r.name IS NOT NULL), '[]') AS roles",
            "FROM users u",
            "LEFT JOIN user_roles ur ON u.id = ur.user_id",
            "LEFT JOIN roles r ON ur.role_id = r.id",
            "GROUP BY u.id ORDER BY u.username"
        );
        try (Connection conn = this.source.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                arr.add(userFromRow(rs));
            }
        } catch (final Exception ex) {
            throw new IllegalStateException("Failed to list users", ex);
        }
        return arr.build();
    }

    /**
     * The users among names, whatever the case of either: which names of
     * the sign-in failures report are Pantera users.
     *
     * @param names Names to look for
     * @return Users by the name in lower case; a name no user has is missing
     */
    public Map<String, UserAccounts.Account> accounts(final Collection<String> names) {
        final Map<String, UserAccounts.Account> found = new java.util.HashMap<>();
        if (names.isEmpty()) {
            return found;
        }
        final String[] lower = names.stream()
            .map(name -> name.toLowerCase(Locale.ROOT)).distinct().toArray(String[]::new);
        try (Connection conn = this.source.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                 "SELECT username, enabled FROM users WHERE LOWER(username) = ANY(?)"
             )) {
            ps.setArray(1, conn.createArrayOf("varchar", lower));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    final String name = rs.getString(1);
                    final String key = name.toLowerCase(Locale.ROOT);
                    // Two users that differ only in case: the one spelled
                    // as the report spells it.
                    if (!found.containsKey(key) || name.equals(key)) {
                        found.put(key, new UserAccounts.Account(name, rs.getBoolean(2)));
                    }
                }
            }
        } catch (final java.sql.SQLException ex) {
            throw new IllegalStateException("Failed to look up users", ex);
        }
        return found;
    }

    /**
     * Return a paginated, filtered, sorted page of users.
     * @param query Optional search string matched against username and email (ILIKE).
     * @param sortField Column to sort by; validated against allowlist, defaults to "username".
     * @param ascending Sort direction.
     * @param limit Page size.
     * @param offset Row offset.
     * @return PagedResult containing the requested page and the unfiltered total count.
     */
    public PagedResult<JsonObject> listPaged(final String query, final String sortField,
        final boolean ascending, final int limit, final int offset) {
        final Set<String> allowed = Set.of("username", "email", "enabled", "auth_provider");
        final String col = allowed.contains(sortField) ? sortField : "username";
        final String dir = ascending ? "ASC" : "DESC";
        final String sql = String.join(" ",
            "SELECT u.username, u.email, u.enabled, u.auth_provider, u.must_change_password, u.sso_subject,",
            "COALESCE(json_agg(r.name) FILTER (WHERE r.name IS NOT NULL), '[]') AS roles,",
            "COUNT(*) OVER() AS total_count",
            "FROM users u",
            "LEFT JOIN user_roles ur ON u.id = ur.user_id",
            "LEFT JOIN roles r ON ur.role_id = r.id",
            "WHERE (? IS NULL OR LOWER(u.username) LIKE ? OR LOWER(u.email) LIKE ?)",
            "GROUP BY u.id",
            "ORDER BY u." + col + " " + dir,
            "LIMIT ? OFFSET ?"
        );
        final String pattern = query == null ? null : "%" + query.toLowerCase(Locale.ROOT) + "%";
        final List<JsonObject> items = new ArrayList<>();
        int total = 0;
        try (Connection conn = this.source.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, pattern);
            ps.setString(2, pattern);
            ps.setString(3, pattern);
            ps.setInt(4, limit);
            ps.setInt(5, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (total == 0) {
                        total = rs.getInt("total_count");
                    }
                    items.add(userFromRow(rs));
                }
            }
        } catch (final Exception ex) {
            throw new IllegalStateException("Failed to list users (paged)", ex);
        }
        return new PagedResult<>(items, total);
    }

    @Override
    public Optional<JsonObject> get(final String uname) {
        final String sql = String.join(" ",
            "SELECT u.username, u.email, u.enabled, u.auth_provider, u.must_change_password, u.sso_subject,",
            "COALESCE(json_agg(r.name) FILTER (WHERE r.name IS NOT NULL), '[]') AS roles",
            "FROM users u",
            "LEFT JOIN user_roles ur ON u.id = ur.user_id",
            "LEFT JOIN roles r ON ur.role_id = r.id",
            "WHERE u.username = ?",
            "GROUP BY u.id"
        );
        try (Connection conn = this.source.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, uname);
            final ResultSet rs = ps.executeQuery();
            if (rs.next()) {
                return Optional.of(userFromRow(rs));
            }
            return Optional.empty();
        } catch (final Exception ex) {
            throw new IllegalStateException("Failed to get user: " + uname, ex);
        }
    }

    /**
     * Add or update a user. A password in {@code pass} (or {@code password})
     * is the password itself: it is stored as its bcrypt hash.
     *
     * @param info User fields
     * @param uname Username
     */
    @Override
    public void addOrUpdate(final JsonObject info, final String uname) {
        this.write(info, uname, new Write(UserDao.bcrypt(info), null, null, false));
    }

    /**
     * Add or update the user of a {@code security/users} file: the import.
     * The import knows whether the file holds the password or its digest,
     * so it gives the stored form of the password, which is written as it
     * is; the password fields of {@code info} are ignored. A file can
     * disable a user, never enable one that is disabled. One transaction.
     * It is not part of {@link CrudUsers}, so the REST API cannot store a
     * hash a client sends.
     *
     * @param info Other user fields
     * @param uname Username
     * @param imported Password and state the file gives the user
     * @param again Whether an earlier version imported the files already:
     *  a stored user then keeps its password and its state
     */
    public void addOrUpdateImported(final JsonObject info, final String uname,
        final Imported imported, final boolean again) {
        final JsonObjectBuilder rest = Json.createObjectBuilder(info);
        rest.remove("pass");
        rest.remove("password");
        final String digest;
        if (imported.digest()) {
            digest = imported.hash();
        } else {
            digest = null;
        }
        this.write(
            rest.build(), uname, new Write(imported.hash(), digest, imported.enabled(), again)
        );
    }

    /**
     * The upsert in its own transaction.
     *
     * @param info User fields
     * @param uname Username
     * @param write What the upsert writes besides the user fields
     */
    private void write(final JsonObject info, final String uname, final Write write) {
        try (Connection conn = this.source.getConnection()) {
            conn.setAutoCommit(false);
            try {
                UserDao.upsert(conn, info, uname, write);
                conn.commit();
            } catch (final Exception ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (final Exception ex) {
            throw new IllegalStateException("Failed to add/update user: " + uname, ex);
        }
    }

    /**
     * Update an existing user and replace their password in ONE transaction
     * (B48: the reset used to be two writes, so a failure between them left
     * a partial update). The new password is validated first; the password
     * fields of {@code info} are ignored.
     *
     * @param info Other fields to update (email, roles, ...)
     * @param uname Existing username
     * @param newPass New password
     * @throws IllegalArgumentException When the password fails the policy
     * @throws IllegalStateException When the user does not exist or the write fails
     */
    @Override
    public void updateWithPassword(final JsonObject info, final String uname, final String newPass) {
        final String failure = com.auto1.pantera.auth.PasswordPolicy.validate(uname, newPass);
        if (failure != null) {
            throw new IllegalArgumentException(failure);
        }
        final JsonObjectBuilder rest = Json.createObjectBuilder(info);
        rest.remove("pass");
        rest.remove("password");
        rest.remove("type");
        final String hashed = BCrypt.hashpw(newPass, BCrypt.gensalt());
        try (Connection conn = this.source.getConnection()) {
            conn.setAutoCommit(false);
            try {
                UserDao.upsert(conn, rest.build(), uname, new Write(null, null, null, false));
                try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE users SET password_hash = ?, digest_hash = NULL, must_change_password = FALSE, "
                        + "updated_at = NOW() WHERE username = ?"
                )) {
                    ps.setString(1, hashed);
                    ps.setString(2, uname);
                    ps.executeUpdate();
                }
                conn.commit();
            } catch (final Exception ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (final Exception ex) {
            throw new IllegalStateException("Failed to update user: " + uname, ex);
        }
    }

    /**
     * Whether {@code pass} is the user's current LOCAL password: checked
     * against the stored hash only — never a token or an external identity
     * provider (B13).
     *
     * @param uname Username
     * @param pass Candidate password
     * @return True on a match
     */
    @Override
    public boolean passwordMatches(final String uname, final String pass) {
        return new com.auto1.pantera.auth.AuthFromDb(this.source).user(uname, pass).isPresent();
    }

    /**
     * The bcrypt hash of the password a user document carries.
     *
     * @param info User fields
     * @return Hash, or {@code null} when the document has no password
     */
    private static String bcrypt(final JsonObject info) {
        final String raw;
        if (info.containsKey("pass")) {
            raw = info.getString("pass");
        } else if (info.containsKey("password")) {
            raw = info.getString("password");
        } else {
            raw = null;
        }
        return raw != null ? BCrypt.hashpw(raw, BCrypt.gensalt()) : null;
    }

    /**
     * The user upsert, inside the caller's transaction.
     *
     * @param conn Connection with auto-commit off
     * @param info User fields; a password in them is not read
     * @param uname Username
     * @param write What it writes besides the user fields
     * @throws Exception On a database error
     */
    private static void upsert(final Connection conn, final JsonObject info, final String uname,
        final Write write) throws Exception {
        final String sql = String.join(" ",
            "INSERT INTO users (username, password_hash, email, auth_provider, sso_subject,",
            "enabled, digest_hash)",
            "VALUES (?, ?, ?, ?, ?, COALESCE(?, TRUE), ?)",
            "ON CONFLICT (username) DO UPDATE SET",
            "password_hash = COALESCE(?, users.password_hash),",
            // The copy goes with the hash: written with it, kept without it.
            "digest_hash = CASE WHEN ?::text IS NULL THEN users.digest_hash ELSE ? END,",
            "email = COALESCE(?, users.email),",
            "auth_provider = COALESCE(?, users.auth_provider),",
            "sso_subject = COALESCE(?, users.sso_subject),",
            "enabled = users.enabled AND COALESCE(?, TRUE),",
            "updated_at = NOW()"
        );
        final String email = info.containsKey("email")
            ? info.getString("email") : null;
        // Map password format types (plain, sha256) to "local" provider.
        // Only actual provider names (keycloak, okta) are stored literally.
        final String rawType = info.containsKey("type")
            ? info.getString("type") : "local";
        final String provider = "plain".equals(rawType) || "sha256".equals(rawType)
            ? "local" : rawType;
        // SSO identity binding (2.2.9): only the SSO callback supplies
        // this; it is never cleared by a later upsert without it.
        final String ssoSubject = info.containsKey("sso_subject")
            ? info.getString("sso_subject") : null;
        final String hash;
        final Boolean enabled;
        if (write.keep()) {
            hash = null;
            enabled = null;
        } else {
            hash = write.hash();
            enabled = write.enabled();
        }
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, uname);
            ps.setString(2, write.hash());
            ps.setString(3, email);
            ps.setString(4, provider);
            ps.setString(5, ssoSubject);
            ps.setObject(6, write.enabled(), java.sql.Types.BOOLEAN);
            ps.setString(7, write.digest());
            ps.setString(8, hash);
            ps.setString(9, hash);
            ps.setString(10, write.digest());
            ps.setString(11, email);
            // An update without an explicit type (e.g. a roles-only
            // edit from the UI) keeps the stored provider: turning an
            // SSO user into "local" made the 2.2.9 SSO identity
            // binding reject that user's next login.
            ps.setString(12, info.containsKey("type") ? provider : null);
            ps.setString(13, ssoSubject);
            ps.setObject(14, enabled, java.sql.Types.BOOLEAN);
            ps.executeUpdate();
        }
        // Update role assignments if roles are provided
        if (info.containsKey("roles")) {
            updateUserRoles(conn, uname, info.getJsonArray("roles"));
        }
    }

    @Override
    public void disable(final String uname) {
        setEnabled(uname, false);
    }

    @Override
    public void enable(final String uname) {
        setEnabled(uname, true);
    }

    @Override
    public void remove(final String uname) {
        try (Connection conn = this.source.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                 "DELETE FROM users WHERE username = ?"
             )) {
            ps.setString(1, uname);
            if (ps.executeUpdate() == 0) {
                // Callers map IllegalStateException to 404 (as for roles).
                throw new IllegalStateException("User not found: " + uname);
            }
        } catch (final IllegalStateException ex) { // NOPMD AvoidRethrowingException - rethrow preserves the "not-found" marker so callers can distinguish it from the generic Exception catch wrapped below
            throw ex;
        } catch (final Exception ex) {
            throw new IllegalStateException("Failed to remove user: " + uname, ex);
        }
    }

    @Override
    public void alterPassword(final String uname, final JsonObject info) {
        final String newPass = info.getString("new_pass");
        // Server-side complexity validation. Throws IllegalArgumentException
        // (mapped to 400 by the handler) on policy failure.
        final String policyFailure =
            com.auto1.pantera.auth.PasswordPolicy.validate(uname, newPass);
        if (policyFailure != null) {
            throw new IllegalArgumentException(policyFailure);
        }
        final String hashed = BCrypt.hashpw(newPass, BCrypt.gensalt());
        try (Connection conn = this.source.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                 "UPDATE users SET password_hash = ?, digest_hash = NULL, must_change_password = FALSE, "
                     + "updated_at = NOW() WHERE username = ?"
             )) {
            ps.setString(1, hashed);
            ps.setString(2, uname);
            final int rows = ps.executeUpdate();
            if (rows == 0) {
                throw new IllegalStateException("User not found: " + uname);
            }
        } catch (final IllegalStateException ex) { // NOPMD AvoidRethrowingException - rethrow preserves the "not-found" marker so callers can distinguish it from the generic Exception catch wrapped below
            throw ex;
        } catch (final Exception ex) {
            throw new IllegalStateException("Failed to alter password: " + uname, ex);
        }
    }

    /**
     * Check if the given user has the {@code must_change_password} flag set.
     * Returns false if the user is not found (so absent users don't gate the
     * caller — auth failure is reported separately by the auth chain).
     *
     * @param uname Username
     * @return true if the user must change their password before any other action
     */
    public boolean mustChangePassword(final String uname) {
        try (Connection conn = this.source.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                 "SELECT must_change_password FROM users WHERE username = ?"
             )) {
            ps.setString(1, uname);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        } catch (final Exception ex) {
            throw new IllegalStateException(
                "Failed to read must_change_password for user: " + uname, ex
            );
        }
    }

    private void setEnabled(final String uname, final boolean enabled) {
        try (Connection conn = this.source.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                 "UPDATE users SET enabled = ?, updated_at = NOW() WHERE username = ?"
             )) {
            ps.setBoolean(1, enabled);
            ps.setString(2, uname);
            ps.executeUpdate();
        } catch (final Exception ex) {
            throw new IllegalStateException("Failed to toggle user: " + uname, ex);
        }
    }

    private static void updateUserRoles(final Connection conn, final String uname,
        final JsonArray roles) throws Exception {
        // Get user ID
        final int userId;
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT id FROM users WHERE username = ?")) {
            ps.setString(1, uname);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    EcsLogger.warn("com.auto1.pantera.db")
                        .message("updateUserRoles: user not found in DB after insert")
                        .eventCategory("iam")
                        .eventAction("role_assignment")
                        .eventOutcome("failure")
                        .field("user.name", uname)
                        .field("log.source", "application")
                        .log();
                    return;
                }
                userId = rs.getInt("id");
            }
        }
        // Delete existing role assignments
        try (PreparedStatement ps = conn.prepareStatement(
            "DELETE FROM user_roles WHERE user_id = ?")) {
            ps.setInt(1, userId);
            final int deleted = ps.executeUpdate();
            EcsLogger.info("com.auto1.pantera.db")
                .message("updateUserRoles: cleared existing roles, " + deleted + " records removed")
                .eventCategory("iam")
                .eventAction("role_assignment")
                .field("user.name", uname)
                .field("user.id", String.valueOf(userId))
                .field("log.source", "application")
                .log();
        }
        // Insert new role assignments
        if (roles != null && !roles.isEmpty()) {
            final java.util.List<String> roleNames = new java.util.ArrayList<>();
            for (int idx = 0; idx < roles.size(); idx++) {
                roleNames.add(roles.getString(idx));
            }
            EcsLogger.info("com.auto1.pantera.db")
                .message("updateUserRoles: assigning " + roleNames.size() + " roles [" + String.join(",", roleNames) + "]")
                .eventCategory("iam")
                .eventAction("role_assignment")
                .field("user.name", uname)
                .field("user.id", String.valueOf(userId))
                .field("log.source", "application")
                .log();
            // Filter to only roles that actually exist in the DB. Previously
            // we auto-created missing roles with permissions='{}', which
            // silently produced "user has role X but X grants nothing" —
            // a confusing source of permission bugs. Now unknown roles are
            // logged and skipped instead.
            final java.util.List<String> existingRoleNames = new java.util.ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                "SELECT name FROM roles WHERE name = ANY(?)")) {
                final java.sql.Array sqlArr = conn.createArrayOf(
                    "varchar", roleNames.toArray(new String[0])
                );
                ps.setArray(1, sqlArr);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        existingRoleNames.add(rs.getString(1));
                    }
                }
            }
            final java.util.List<String> unknown = new java.util.ArrayList<>(roleNames);
            unknown.removeAll(existingRoleNames);
            if (!unknown.isEmpty()) {
                EcsLogger.warn("com.auto1.pantera.db")
                    .message("updateUserRoles: skipping unknown roles "
                        + "(must be pre-created with permissions): ["
                        + String.join(",", unknown) + "]")
                    .eventCategory("iam")
                    .eventAction("role_assignment")
                    .eventOutcome("failure")
                    .field("user.name", uname)
                    .field("log.source", "application")
                    .log();
            }
            if (existingRoleNames.isEmpty()) {
                return;
            }
            // Batch-assign all known roles in one round-trip per role.
            try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO user_roles (user_id, role_id) "
                + "SELECT ?, id FROM roles WHERE name = ?")) {
                for (final String roleName : existingRoleNames) {
                    ps.setInt(1, userId);
                    ps.setString(2, roleName);
                    ps.addBatch();
                }
                final int[] results = ps.executeBatch();
                EcsLogger.info("com.auto1.pantera.db")
                    .message("updateUserRoles: batch role assignment complete, batch_size=" + results.length + " roles=[" + String.join(",", existingRoleNames) + "]")
                    .eventCategory("iam")
                    .eventAction("role_assignment")
                    .field("user.name", uname)
                    .field("log.source", "application")
                    .log();
            }
        } else {
            EcsLogger.warn("com.auto1.pantera.db")
                .message("updateUserRoles: no roles to assign (roles_null=" + (roles == null) + ")")
                .eventCategory("iam")
                .eventAction("role_assignment")
                .field("user.name", uname)
                .field("log.source", "application")
                .log();
        }
    }

    private static JsonObject userFromRow(final ResultSet rs) throws Exception {
        final JsonObjectBuilder bld = Json.createObjectBuilder()
            .add("name", rs.getString("username"))
            .add("enabled", rs.getBoolean("enabled"))
            .add("auth_provider", rs.getString("auth_provider"))
            .add("must_change_password", rs.getBoolean("must_change_password"));
        final String email = rs.getString("email");
        if (email != null) {
            bld.add("email", email);
        }
        final String ssoSubject = rs.getString("sso_subject");
        if (ssoSubject != null) {
            bld.add("sso_subject", ssoSubject);
        }
        final String rolesJson = rs.getString("roles");
        if (rolesJson != null) {
            bld.add("roles",
                Json.createReader(new StringReader(rolesJson)).readArray());
        }
        return bld.build();
    }

    /**
     * The password and the state the import gives a user of a
     * {@code security/users} file.
     *
     * @param hash Stored form of the password, or {@code null} for none
     * @param digest Whether the hash is a bcrypt hash of the SHA-256 digest
     *  of the password, from a file of type {@code sha256}: the password
     *  then signs in as well as the digest
     * @param enabled Whether the file lets the user sign in
     */
    public record Imported(String hash, boolean digest, boolean enabled) {
    }

    /**
     * What an upsert writes besides the user fields.
     *
     * @param hash Stored form of the password, or {@code null} to keep it
     * @param digest The hash again when it is a bcrypt hash of the digest of
     *  the password ({@link Imported#digest()}), else {@code null}; written
     *  with the hash
     * @param enabled {@code false} to disable the user, else {@code null} or
     *  {@code true}: a new user is enabled, a stored one keeps its state
     * @param keep Whether a stored user keeps its password and its state
     */
    private record Write(String hash, String digest, Boolean enabled, boolean keep) {
    }
}
