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
 * {@code security/users}, checked at the start of a server whose import
 * such a version made, until a check finds every user matching.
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
 * digest, which the digest matched instead of the password, so the clients
 * of these users send the digest. When the file holds a digest (64
 * lower-case hex characters) that the stored hash matches, the hash is kept
 * as it is, which 2.2.20 still reads, and copied to {@code digest_hash}: the
 * password signs in as well as the digest ({@link AuthFromDb}). The import
 * is not the only writer such a hash can have: 2.2.0 to 2.2.8 stored any
 * password sent to {@code PUT /api/v1/users/<name>} without the password
 * policy, so it may have been set to that very digest. The digest keeps
 * signing in either way, and the password it was made of, which the author
 * of the file knows, signs in as well. One {@code WARN} names these users.
 * A {@code sha256} file without a digest gets no such password: its user is
 * named with the users that do not match.</p>
 *
 * <p>For a local user that the database holds without a password
 * ({@code NULL} or empty) no password signs in, the empty one included
 * ({@link AuthFromDb}), and the file sets none: it is named in a
 * {@code WARN} of its own ({@link #withoutPassword(String)}), here and when
 * the import keeps such a user.</p>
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
     * Check the users of the files against their stored passwords, give the
     * provable {@code sha256} rows the password, and name the users that do
     * not match. Without the directory nothing is checked, and nothing is
     * proven either: a directory mounted later is checked at the next start.
     * @return Whether every user of the files matches, without an error;
     *  false when there is no directory
     */
    boolean check() {
        if (!Files.isDirectory(this.users)) {
            return false;
        }
        final List<String> repaired = new ArrayList<>();
        final List<String> unmatched = new ArrayList<>();
        boolean failed = false;
        final Optional<List<Path>> files = this.files();
        for (final Path file : files.orElse(List.of())) {
            final String name = file.getFileName().toString().replaceAll("\\.(yaml|yml)$", "");
            try {
                final YamlMapping yaml = Yaml.createYamlInput(Files.readString(file))
                    .readYamlMapping();
                final String type = yaml.string("type");
                final String pass = yaml.string("pass");
                if (pass == null || !"plain".equals(type) && !"sha256".equals(type)) {
                    continue;
                }
                final Optional<Row> stored = this.stored(name);
                if (stored.isEmpty()) {
                    continue;
                }
                final Row row = stored.get();
                if (row.hash().isEmpty()) {
                    // Not what an import of 2.2.0 to 2.2.20 stored for a
                    // file with a password, and nothing to repair: named on
                    // its own, as the import names a user it keeps so.
                    ImportedPasswords.withoutPassword(name);
                } else if ("plain".equals(type)) {
                    if (!AuthFromDb.accepts(row.hash(), pass)) {
                        unmatched.add(name);
                    }
                } else if (!AuthFromDb.isDigest(pass)) {
                    unmatched.add(name);
                } else if (row.hash().equals(row.digest()) || row.hash().equals(pass)) {
                    // The password signs in already: the hash of the digest
                    // with its copy, or the bare digest an import before
                    // 2.2.0 stored.
                    continue;
                } else if (row.hash().startsWith("$2") && BCrypt.checkpw(pass, row.hash())) {
                    if (this.copy(name, row.hash())) {
                        repaired.add(name);
                    }
                } else {
                    unmatched.add(name);
                }
            } catch (final Exception ex) {
                // A file that cannot be read, a malformed stored hash or a
                // database error: this user is not checked, the others are.
                failed = true;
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
                            + "password from now on, as well as with the digest in the file: "
                            + "%s. An import of Pantera 2.2.0 to 2.2.20 stored them so that "
                            + "only the digest signed in. Signing in with the digest is "
                            + "deprecated and will be removed in a later release",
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
                            + "their file: %s. An import of Pantera 2.2.0 to 2.2.20 stored a "
                            + "plain password so that no password signs in, a file of type "
                            + "sha256 holds no SHA-256 digest (64 lower-case hex characters), "
                            + "or the password was set again since. A sha256 user whose file "
                            + "holds no digest may keep signing in with what the file holds. A "
                            + "user who cannot sign in needs an administrator to set the "
                            + "password again (Reset password on the user's page in the UI, or "
                            + "POST /api/v1/users/<name>/password) or to delete the user. With "
                            + "a database the file of a user is read only by the import, which "
                            + "does not run again, and by this check, so changing the file "
                            + "changes no password: once the password is set, remove the file "
                            + "to leave the user out of this warning. The check runs at every "
                            + "start until every user of the files matches",
                        unmatched.size(), String.join(", ", unmatched)
                    )
                )
                .eventCategory("authentication")
                .eventAction("imported_password_check")
                .eventOutcome("failure")
                .field("log.source", "application")
                .log();
        }
        return files.isPresent() && !failed && unmatched.isEmpty();
    }

    /**
     * Name a local user of {@code security/users} that the database holds
     * without a password ({@code NULL} or empty): {@link AuthFromDb} accepts
     * no password for it, the empty one included, and the file sets none.
     * One {@code WARN} per user.
     * @param name User name
     */
    static void withoutPassword(final String name) {
        EcsLogger.warn(ImportedPasswords.LOGGER)
            .message(
                String.format(
                    "User %s of security/users has no password in the database, so it "
                        + "cannot sign in with a password until one is set: Reset password "
                        + "on the user's page in the UI, or POST /api/v1/users/%s/password. "
                        + "With a database the file of a user is read only by the import, "
                        + "so changing the file sets no password",
                    name, name
                )
            )
            .eventCategory("authentication")
            .eventAction("imported_password_check")
            .eventOutcome("failure")
            .userContext(name)
            .field("log.source", "application")
            .log();
    }

    /**
     * Copy a stored bcrypt hash of a digest to {@code digest_hash}, unless
     * the row changed since it was read.
     * @param name User name
     * @param hash Stored hash, as read
     * @return Whether the row was changed
     * @throws SQLException On a database error
     */
    boolean copy(final String name, final String hash) throws SQLException {
        try (Connection conn = this.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "UPDATE users SET digest_hash = password_hash "
                    + "WHERE username = ? AND password_hash = ?"
            )) {
            stmt.setString(1, name);
            stmt.setString(2, hash);
            return stmt.executeUpdate() == 1;
        }
    }

    /**
     * The user files, by name.
     * @return Files, empty when the directory cannot be listed
     */
    private Optional<List<Path>> files() {
        final List<Path> files = new ArrayList<>();
        Optional<List<Path>> listed = Optional.of(files);
        try (DirectoryStream<Path> stream =
            Files.newDirectoryStream(this.users, "*.{yaml,yml}")) {
            stream.forEach(files::add);
        } catch (final IOException ex) {
            listed = Optional.empty();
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
        return listed;
    }

    /**
     * The stored password of a user that signs in with a password stored in
     * the database.
     * @param name User name
     * @return Stored password, empty for no such user; a user stored without
     *  a password has the empty hash
     * @throws SQLException On a database error
     */
    private Optional<Row> stored(final String name) throws SQLException {
        try (Connection conn = this.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "SELECT password_hash, digest_hash FROM users "
                    + "WHERE username = ? AND auth_provider = 'local'"
            )) {
            stmt.setString(1, name);
            try (ResultSet rows = stmt.executeQuery()) {
                Optional<Row> row = Optional.empty();
                if (rows.next()) {
                    final String hash = rows.getString(1);
                    if (hash == null) {
                        row = Optional.of(new Row("", rows.getString(2)));
                    } else {
                        row = Optional.of(new Row(hash, rows.getString(2)));
                    }
                }
                return row;
            }
        }
    }

    /**
     * A stored password.
     * @param hash Stored hash, empty when none is stored
     * @param digest Its copy when the password signs in by its digest, or
     *  {@code null}
     */
    private record Row(String hash, String digest) {
    }
}
