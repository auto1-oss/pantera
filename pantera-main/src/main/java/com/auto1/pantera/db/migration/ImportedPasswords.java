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
package com.auto1.pantera.db.migration;

import com.amihaiemil.eoyaml.Yaml;
import com.amihaiemil.eoyaml.YamlMapping;
import com.auto1.pantera.auth.AuthFromDb;
import com.auto1.pantera.auth.Sha256Bcrypt;
import com.auto1.pantera.http.log.EcsLogger;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;
import org.mindrot.jbcrypt.BCrypt;

/**
 * The passwords an import of 2.2.0 to 2.2.20 stored for the users of
 * {@code security/users}, checked at every start of a server whose import
 * such a version made.
 *
 * <p>Those versions stored a {@code plain} password as a bcrypt hash of its
 * own bcrypt hash, with a random salt inside: no password matches it, and
 * nothing can prove which password it was made of. Such a row is kept as
 * it is, and one {@code WARN} per start names the users whose stored
 * password does not match their file (it may also have been set again
 * since, which nothing tells apart). An administrator sets their password
 * again.</p>
 *
 * <p>Those versions stored a {@code sha256} digest as a bcrypt hash of the
 * digest, which the digest matched instead of the password. A row whose
 * hash the digest of the file matches was written by that import: the
 * password policy refuses a hex digest (it has no upper-case letter and no
 * special character), so no password set through the UI or the API is one.
 * Its hash is kept and marked as a {@link Sha256Bcrypt}, so the password
 * signs in; one {@code WARN} names those users.</p>
 *
 * @since 2.2.21
 */
final class ImportedPasswords {

    /**
     * Logger.
     */
    private static final String LOGGER = "com.auto1.pantera.db.migration";

    /**
     * Database.
     */
    private final DataSource source;

    /**
     * The {@code security/users} directory.
     */
    private final Path users;

    /**
     * Ctor.
     * @param source Database
     * @param users The {@code security/users} directory
     */
    ImportedPasswords(final DataSource source, final Path users) {
        this.source = source;
        this.users = users;
    }

    /**
     * Check the users of the files against their stored passwords, mark the
     * provable {@code sha256} rows and name the users that do not match.
     */
    void check() {
        if (!Files.isDirectory(this.users)) {
            return;
        }
        final List<String> repaired = new ArrayList<>();
        final List<String> unmatched = new ArrayList<>();
        for (final Path file : this.files()) {
            final String name = file.getFileName().toString().replaceAll("\\.(yaml|yml)$", "");
            try {
                final YamlMapping yaml = Yaml.createYamlInput(Files.readString(file))
                    .readYamlMapping();
                final String type = yaml.string("type");
                final String pass = yaml.string("pass");
                if (pass == null || !"plain".equals(type) && !"sha256".equals(type)) {
                    continue;
                }
                final Optional<String> stored = this.stored(name);
                if (stored.isEmpty()) {
                    continue;
                }
                final String hash = stored.get();
                if ("plain".equals(type)) {
                    if (!AuthFromDb.accepts(hash, pass)) {
                        unmatched.add(name);
                    }
                } else if (Sha256Bcrypt.holds(hash, pass) || hash.equals(pass)) {
                    continue;
                } else if (hash.startsWith("$2") && BCrypt.checkpw(pass, hash)) {
                    if (this.mark(name, hash)) {
                        repaired.add(name);
                    }
                } else {
                    unmatched.add(name);
                }
            } catch (final Exception ex) {
                // A file that cannot be read, a malformed stored hash or a
                // database error: this user is not checked, the others are.
                EcsLogger.warn(ImportedPasswords.LOGGER)
                    .message("Cannot check the stored password of a user of security/users")
                    .eventCategory("authentication")
                    .eventAction("imported_password_check")
                    .eventOutcome("failure")
                    .field("user.name", name)
                    .error(ex)
                    .field("log.source", "application")
                    .log();
            }
        }
        if (!repaired.isEmpty()) {
            EcsLogger.warn(ImportedPasswords.LOGGER)
                .message(
                    String.format(
                        "%d users of security/users with type sha256 sign in with their "
                            + "password again: %s. An import of Pantera 2.2.0 to 2.2.20 stored "
                            + "their password so that the digest in the file signed in instead "
                            + "of the password; the stored hash is kept and now checks the "
                            + "password",
                        repaired.size(), String.join(", ", repaired)
                    )
                )
                .eventCategory("authentication")
                .eventAction("imported_password_repair")
                .eventOutcome("success")
                .field("log.source", "application")
                .log();
        }
        if (!unmatched.isEmpty()) {
            EcsLogger.warn(ImportedPasswords.LOGGER)
                .message(
                    String.format(
                        "The stored password of %d users of security/users does not match "
                            + "their file: %s. Either an import of Pantera 2.2.0 to 2.2.20 "
                            + "stored a plain password so that no password signs in, or the "
                            + "password was set again since. A user who cannot sign in needs "
                            + "an administrator to set the password again: Reset password on "
                            + "the user's page in the UI, or POST /api/v1/users/<name>/password. "
                            + "With a database the file of a user is "
                            + "read only by the import and this check: once the password is "
                            + "set, remove the file to leave the user out of this warning",
                        unmatched.size(), String.join(", ", unmatched)
                    )
                )
                .eventCategory("authentication")
                .eventAction("imported_password_check")
                .eventOutcome("failure")
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * The user files, by name.
     * @return Files
     */
    private List<Path> files() {
        final List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> stream =
            Files.newDirectoryStream(this.users, "*.{yaml,yml}")) {
            stream.forEach(files::add);
        } catch (final IOException ex) {
            EcsLogger.warn(ImportedPasswords.LOGGER)
                .message("Cannot list security/users to check the imported passwords")
                .eventCategory("authentication")
                .eventAction("imported_password_check")
                .eventOutcome("failure")
                .error(ex)
                .field("log.source", "application")
                .log();
        }
        files.sort(null);
        return files;
    }

    /**
     * The stored password of a user that signs in with a password stored in
     * the database.
     * @param name User name
     * @return Stored password, empty for no such user or none stored
     * @throws SQLException On a database error
     */
    private Optional<String> stored(final String name) throws SQLException {
        try (Connection conn = this.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "SELECT password_hash FROM users WHERE username = ? AND auth_provider = 'local'"
            )) {
            stmt.setString(1, name);
            try (ResultSet rows = stmt.executeQuery()) {
                Optional<String> hash = Optional.empty();
                if (rows.next()) {
                    hash = Optional.ofNullable(rows.getString(1)).filter(val -> !val.isEmpty());
                }
                return hash;
            }
        }
    }

    /**
     * Mark a stored bcrypt hash of a digest, unless the row changed since
     * it was read.
     * @param name User name
     * @param hash Stored hash
     * @return Whether the row was marked
     * @throws SQLException On a database error
     */
    private boolean mark(final String name, final String hash) throws SQLException {
        try (Connection conn = this.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "UPDATE users SET password_hash = ?, updated_at = NOW() "
                    + "WHERE username = ? AND password_hash = ?"
            )) {
            stmt.setString(1, Sha256Bcrypt.marked(hash));
            stmt.setString(2, name);
            stmt.setString(3, hash);
            return stmt.executeUpdate() == 1;
        }
    }
}
