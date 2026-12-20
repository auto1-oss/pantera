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
import com.auto1.pantera.LogCapture;
import com.auto1.pantera.auth.AuthFromDb;
import com.auto1.pantera.db.DbManager;
import com.auto1.pantera.db.PostgreSQLTestConfig;
import com.auto1.pantera.db.dao.SettingsDao;
import com.auto1.pantera.db.dao.UserDao;
import com.auto1.pantera.http.auth.LoginSource;
import com.auto1.pantera.http.auth.PasswordCheck;
import com.auto1.pantera.scheduling.QuartzService;
import com.auto1.pantera.settings.YamlSettings;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import javax.json.Json;
import javax.json.JsonObjectBuilder;
import org.apache.commons.codec.digest.DigestUtils;
import org.hamcrest.Matcher;
import org.hamcrest.MatcherAssert;
import org.hamcrest.collection.IsIterableContainingInOrder;
import org.hamcrest.core.AllOf;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsNot;
import org.hamcrest.core.StringContains;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mindrot.jbcrypt.BCrypt;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * A user of {@code security/users} signs in after {@link YamlToDbMigrator}
 * imported it into the database: through the sign-in chain that
 * {@link YamlSettings} builds for a server with a database, called the way
 * the token endpoint calls it ({@link PasswordCheck}), where
 * {@link com.auto1.pantera.auth.AuthFromDb} checks the stored hash.
 */
@Testcontainers
final class YamlUserSignInIT {

    /**
     * Database.
     */
    @Container
    static final PostgreSQLContainer<?> PG = PostgreSQLTestConfig.createContainer();

    /**
     * Logger of the start-up check of imported passwords.
     */
    private static final String LOGGER = "com.auto1.pantera.db.migration";

    /**
     * Logger of the sign-in from the database.
     */
    private static final String AUTH = "com.auto1.pantera.auth";

    /**
     * Password of the {@code sha256} user bob.
     */
    private static final String BOB = "Bob-Secret-1";

    /**
     * The digest the file of bob holds.
     */
    private static final String DIGEST = DigestUtils.sha256Hex(YamlUserSignInIT.BOB);

    /**
     * Where the logins come from: the token endpoint of the REST API.
     */
    private static final LoginSource API = new LoginSource("192.0.2.10", "curl/8", "api");

    /**
     * Connection pool of the test itself.
     */
    private static HikariDataSource source;

    /**
     * Directory with {@code security/} and {@code repo/}.
     */
    @TempDir
    Path dir;

    /**
     * Settings of the server, once a test signs in.
     */
    private YamlSettings settings;

    @BeforeAll
    static void migrate() {
        YamlUserSignInIT.source = YamlUserSignInIT.pool();
        DbManager.migrate(YamlUserSignInIT.source);
    }

    @AfterAll
    static void close() {
        if (YamlUserSignInIT.source != null) {
            YamlUserSignInIT.source.close();
        }
    }

    @BeforeEach
    void clean() throws SQLException {
        try (Connection conn = YamlUserSignInIT.source.getConnection();
            Statement stmt = conn.createStatement()) {
            stmt.execute("DELETE FROM user_roles");
            stmt.execute("DELETE FROM users");
            stmt.execute("DELETE FROM roles");
            stmt.execute("DELETE FROM settings");
            stmt.execute("DELETE FROM auth_providers");
            stmt.execute("DELETE FROM login_failures");
        }
    }

    @AfterEach
    void stop() {
        if (this.settings != null) {
            this.settings.close();
        }
    }

    @Test
    void plainUserSignsInAfterTheImport() throws Exception {
        this.user("alice", "type: plain", "pass: Alice-Secret-1");
        this.importUsers();
        MatcherAssert.assertThat(
            this.signsIn("alice", "Alice-Secret-1"), new IsEqual<>(true)
        );
    }

    @Test
    void plainPasswordIsStoredAsOneBcryptHash() throws Exception {
        this.user("alice", "type: plain", "pass: Alice-Secret-1");
        this.importUsers();
        MatcherAssert.assertThat(
            BCrypt.checkpw("Alice-Secret-1", YamlUserSignInIT.stored("alice")),
            new IsEqual<>(true)
        );
    }

    @Test
    void sha256UserSignsInWithThePasswordAfterTheImport() throws Exception {
        this.bob();
        this.importUsers();
        MatcherAssert.assertThat(
            this.signsIn("bob", YamlUserSignInIT.BOB), new IsEqual<>(true)
        );
    }

    @Test
    void sha256UserStillSignsInWithTheDigestAfterTheImport() throws Exception {
        this.bob();
        this.importUsers();
        MatcherAssert.assertThat(
            this.signsIn("bob", YamlUserSignInIT.DIGEST), new IsEqual<>(true)
        );
    }

    @Test
    void sha256UserIsStoredAsAnEarlierVersionReadsIt() throws Exception {
        this.bob();
        this.importUsers();
        final String stored = YamlUserSignInIT.stored("bob");
        // How 2.2.20 checks a stored password against what a client sends.
        MatcherAssert.assertThat(
            stored.startsWith("$2") && BCrypt.checkpw(YamlUserSignInIT.DIGEST, stored),
            new IsEqual<>(true)
        );
    }

    @Test
    void signInWithTheDigestIsLoggedOnceAnHourPerUser() throws Exception {
        // A user no other test signs in with the digest: the record is
        // de-duplicated on the node, across tests too.
        final String digest = DigestUtils.sha256Hex("Frank-Secret-1");
        this.user("frank", "type: sha256", "pass: " + digest);
        this.importUsers();
        final AuthFromDb auth = new AuthFromDb(YamlUserSignInIT.source);
        try (LogCapture logs = LogCapture.of(YamlUserSignInIT.AUTH)) {
            auth.user("frank", digest);
            auth.user("frank", digest);
            MatcherAssert.assertThat(
                "two sign-ins with the digest log one warning naming the user",
                logs.action("digest_sign_in").stream()
                    .map(event -> String.valueOf(event.get("user.name")))
                    .toList(),
                new IsEqual<>(List.of("frank"))
            );
            MatcherAssert.assertThat(
                "which does not write the digest",
                YamlUserSignInIT.messages(logs, "digest_sign_in").get(0),
                new IsNot<>(new StringContains(digest))
            );
        }
    }

    @Test
    void digestInTheOldPasswordOfAPasswordChangeIsLoggedWithTheSignIns() throws Exception {
        final String digest = DigestUtils.sha256Hex("Erin-Secret-1");
        this.user("erin", "type: sha256", "pass: " + digest);
        this.importUsers();
        try (LogCapture logs = LogCapture.of(YamlUserSignInIT.AUTH)) {
            new AuthFromDb(YamlUserSignInIT.source).user("erin", digest);
            // The REST API checks the old password of a password change
            // through UserDao, with an AuthFromDb of its own each time.
            MatcherAssert.assertThat(
                "the digest is the old password",
                new UserDao(YamlUserSignInIT.source).passwordMatches("erin", digest),
                new IsEqual<>(true)
            );
            new UserDao(YamlUserSignInIT.source).passwordMatches("erin", digest);
            MatcherAssert.assertThat(
                "a sign-in and two old-password checks log one warning",
                logs.action("digest_sign_in").stream()
                    .map(event -> String.valueOf(event.get("user.name")))
                    .toList(),
                new IsEqual<>(List.of("erin"))
            );
        }
    }

    @Test
    void passwordSetAgainEndsSignInWithTheDigest() throws Exception {
        this.bob();
        this.importUsers();
        new UserDao(YamlUserSignInIT.source).alterPassword(
            "bob", Json.createObjectBuilder().add("new_pass", "Bob-Set-Again-1!").build()
        );
        MatcherAssert.assertThat(
            "the digest no longer signs in",
            this.signsIn("bob", YamlUserSignInIT.DIGEST), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the password set again does",
            this.signsIn("bob", "Bob-Set-Again-1!"), new IsEqual<>(true)
        );
    }

    @Test
    void passwordAnEarlierVersionSetSignsIn() throws Exception {
        this.bob();
        this.importUsers();
        // A 2.2.20 node sets a password: it writes only password_hash.
        YamlUserSignInIT.setStored("bob", BCrypt.hashpw("Bob-Set-On-2-2-20!", BCrypt.gensalt()));
        MatcherAssert.assertThat(
            this.signsIn("bob", "Bob-Set-On-2-2-20!"), new IsEqual<>(true)
        );
    }

    @Test
    void sha256FileWithoutALowerCaseDigestIsNamedAtTheImport() throws Exception {
        final String upper = YamlUserSignInIT.DIGEST.toUpperCase(Locale.ROOT);
        this.user("bob", "type: sha256", "pass: " + upper);
        try (LogCapture logs = LogCapture.of(YamlUserSignInIT.LOGGER)) {
            this.importUsers();
            final List<String> warned = YamlUserSignInIT.messages(
                logs, "imported_password_check"
            );
            MatcherAssert.assertThat(
                "the import names the user", warned, YamlUserSignInIT.naming("bob")
            );
            MatcherAssert.assertThat(
                "it advises what helps after the import, which does not read the file again",
                warned.get(0),
                new AllOf<>(
                    new StringContains("may keep signing in with it"),
                    new StringContains("set the password in the UI or the API"),
                    new IsNot<>(new StringContains("in the file, or"))
                )
            );
        }
        MatcherAssert.assertThat(
            "the value in the file signs in, as with 2.2.0 to 2.2.20",
            this.signsIn("bob", upper), new IsEqual<>(true)
        );
    }

    @Test
    void userTheFileDisablesDoesNotSignIn() throws Exception {
        this.user("dave", "type: plain", "pass: Dave-Secret-1", "enabled: false");
        this.importUsers();
        MatcherAssert.assertThat(
            this.signsIn("dave", "Dave-Secret-1"), new IsEqual<>(false)
        );
    }

    @Test
    void onlyFalseDisablesAUserAsInTheFileProvider() throws Exception {
        this.user("erin", "type: plain", "pass: Erin-Secret-1", "enabled: yes");
        this.importUsers();
        MatcherAssert.assertThat(
            this.signsIn("erin", "Erin-Secret-1"), new IsEqual<>(true)
        );
    }

    @Test
    void importAgainNeverEnablesAUserTheDatabaseDisabled() throws Exception {
        this.user("alice", "type: plain", "pass: Alice-Secret-1");
        this.importUsers();
        new UserDao(YamlUserSignInIT.source).disable("alice");
        // The import runs again on a database an earlier version imported
        // at a lower import version.
        new SettingsDao(YamlUserSignInIT.source).delete("migration_completed");
        this.importUsers();
        MatcherAssert.assertThat(
            this.signsIn("alice", "Alice-Secret-1"), new IsEqual<>(false)
        );
    }

    @Test
    void sha256UserOfAnEarlierImportSignsInWithThePassword() throws Exception {
        this.bob();
        YamlUserSignInIT.earlierImport("bob", YamlUserSignInIT.DIGEST);
        final String before = YamlUserSignInIT.stored("bob");
        try (LogCapture logs = LogCapture.of(YamlUserSignInIT.LOGGER)) {
            this.importUsers();
            MatcherAssert.assertThat(
                "the start names the user whose password signs in again",
                YamlUserSignInIT.messages(logs, "imported_password_repair"),
                YamlUserSignInIT.naming("bob")
            );
        }
        MatcherAssert.assertThat(
            "the password whose digest the file holds signs in",
            this.signsIn("bob", YamlUserSignInIT.BOB), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the digest still does",
            this.signsIn("bob", YamlUserSignInIT.DIGEST), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the stored hash is the one an earlier version reads",
            YamlUserSignInIT.stored("bob"), new IsEqual<>(before)
        );
    }

    @Test
    void sha256FileWithThePasswordInsteadOfTheDigestIsNamedAndKept() throws Exception {
        this.user("bob", "type: sha256", "pass: " + YamlUserSignInIT.BOB);
        YamlUserSignInIT.earlierImport("bob", YamlUserSignInIT.BOB);
        this.namedAndKept(YamlUserSignInIT.BOB);
    }

    @Test
    void sha256FileWithAnUpperCaseDigestIsNamedAndKept() throws Exception {
        final String upper = YamlUserSignInIT.DIGEST.toUpperCase(Locale.ROOT);
        this.user("bob", "type: sha256", "pass: " + upper);
        YamlUserSignInIT.earlierImport("bob", upper);
        this.namedAndKept(upper);
    }

    @Test
    void sha256UserWhosePasswordWasSetAgainKeepsIt() throws Exception {
        this.bob();
        YamlUserSignInIT.earlierImport("bob", YamlUserSignInIT.DIGEST);
        new UserDao(YamlUserSignInIT.source).alterPassword(
            "bob", Json.createObjectBuilder().add("new_pass", "Bob-Set-Again-1!").build()
        );
        final String before = YamlUserSignInIT.stored("bob");
        try (LogCapture logs = LogCapture.of(YamlUserSignInIT.LOGGER)) {
            this.importUsers();
            MatcherAssert.assertThat(
                "the start repairs nothing",
                YamlUserSignInIT.messages(logs, "imported_password_repair"),
                new IsEqual<>(List.of())
            );
            MatcherAssert.assertThat(
                "and names the user whose password does not match the file",
                YamlUserSignInIT.messages(logs, "imported_password_check"),
                YamlUserSignInIT.naming("bob")
            );
        }
        MatcherAssert.assertThat(
            "the password set again is kept",
            YamlUserSignInIT.stored("bob"), new IsEqual<>(before)
        );
        MatcherAssert.assertThat(
            "and signs in",
            this.signsIn("bob", "Bob-Set-Again-1!"), new IsEqual<>(true)
        );
    }

    @Test
    void plainUserOfAnEarlierImportIsNamedAtEveryStartAndKept() throws Exception {
        this.user("alice", "type: plain", "pass: Alice-Secret-1");
        this.user("carol", "type: plain", "pass: Carol-Secret-1");
        YamlUserSignInIT.earlierImport("alice", BCrypt.hashpw("Alice-Secret-1", BCrypt.gensalt()));
        YamlUserSignInIT.earlierImport("carol", BCrypt.hashpw("Carol-Secret-1", BCrypt.gensalt()));
        final String before = YamlUserSignInIT.stored("alice");
        for (int start = 1; start <= 2; start += 1) {
            try (LogCapture logs = LogCapture.of(YamlUserSignInIT.LOGGER)) {
                this.importUsers();
                final List<String> warned = YamlUserSignInIT.messages(
                    logs, "imported_password_check"
                );
                MatcherAssert.assertThat(
                    "start " + start + " names the users in one warning",
                    warned, YamlUserSignInIT.naming("alice, carol")
                );
                MatcherAssert.assertThat(
                    "start " + start + " writes neither the password nor the hash",
                    warned.get(0),
                    new AllOf<>(
                        new IsNot<>(new StringContains("Alice-Secret-1")),
                        new IsNot<>(new StringContains(before))
                    )
                );
                MatcherAssert.assertThat(
                    "start " + start + " advises the UI, the API or deleting the user;"
                        + " a changed file changes no password",
                    warned.get(0),
                    new AllOf<>(
                        new StringContains("POST /api/v1/users/<name>/password"),
                        new StringContains("delete the user"),
                        new StringContains("changing the file changes no password"),
                        new IsNot<>(new StringContains("correct it"))
                    )
                );
                MatcherAssert.assertThat(
                    "start " + start + " repairs nothing",
                    YamlUserSignInIT.messages(logs, "imported_password_repair"),
                    new IsEqual<>(List.of())
                );
            }
        }
        MatcherAssert.assertThat(
            "the stored password is not reset",
            YamlUserSignInIT.stored("alice"), new IsEqual<>(before)
        );
    }

    @Test
    void directoryMountedAfterAStartWithoutItIsChecked() throws Exception {
        YamlUserSignInIT.earlierImport("alice", BCrypt.hashpw("Alice-Secret-1", BCrypt.gensalt()));
        try (LogCapture logs = LogCapture.of(YamlUserSignInIT.LOGGER)) {
            this.importUsers();
            MatcherAssert.assertThat(
                "a start without security/users has nothing to name",
                YamlUserSignInIT.messages(logs, "imported_password_check"),
                new IsEqual<>(List.of())
            );
        }
        this.user("alice", "type: plain", "pass: Alice-Secret-1");
        try (LogCapture logs = LogCapture.of(YamlUserSignInIT.LOGGER)) {
            this.importUsers();
            MatcherAssert.assertThat(
                "the start after the directory is mounted checks it and names the user",
                YamlUserSignInIT.messages(logs, "imported_password_check"),
                YamlUserSignInIT.naming("alice")
            );
        }
    }

    @Test
    void passwordSetAgainAfterAnEarlierImportSignsIn() throws Exception {
        this.user("alice", "type: plain", "pass: Alice-Secret-1");
        YamlUserSignInIT.earlierImport("alice", BCrypt.hashpw("Alice-Secret-1", BCrypt.gensalt()));
        new UserDao(YamlUserSignInIT.source).updateWithPassword(
            Json.createObjectBuilder().build(), "alice", "Alice-Set-Again-1!"
        );
        final String before = YamlUserSignInIT.stored("alice");
        this.importUsers();
        MatcherAssert.assertThat(
            "the start keeps the password set again",
            YamlUserSignInIT.stored("alice"), new IsEqual<>(before)
        );
        MatcherAssert.assertThat(
            "and it signs in",
            this.signsIn("alice", "Alice-Set-Again-1!"), new IsEqual<>(true)
        );
    }

    @Test
    void usersMatchingTheirFileAreNotNamed() throws Exception {
        this.user("alice", "type: plain", "pass: Alice-Secret-1");
        this.bob();
        YamlUserSignInIT.earlierImport("alice", null);
        YamlUserSignInIT.earlierImport("bob", null);
        // Stored as an import before 2.2.0 stored them, which a 2.2 start
        // did not import again because the files were not there then.
        YamlUserSignInIT.setStored("alice", BCrypt.hashpw("Alice-Secret-1", BCrypt.gensalt()));
        YamlUserSignInIT.setStored("bob", YamlUserSignInIT.DIGEST);
        try (LogCapture logs = LogCapture.of(YamlUserSignInIT.LOGGER)) {
            this.importUsers();
            MatcherAssert.assertThat(
                YamlUserSignInIT.messages(logs, "imported_password_check"),
                new IsEqual<>(List.of())
            );
        }
    }

    @Test
    void importOfThisVersionIsNotChecked() throws Exception {
        this.user("alice", "type: plain", "pass: Alice-Secret-1");
        this.importUsers();
        new UserDao(YamlUserSignInIT.source).alterPassword(
            "alice", Json.createObjectBuilder().add("new_pass", "Alice-Set-Again-1!").build()
        );
        try (LogCapture logs = LogCapture.of(YamlUserSignInIT.LOGGER)) {
            this.importUsers();
            MatcherAssert.assertThat(
                YamlUserSignInIT.messages(logs, "imported_password_check"),
                new IsEqual<>(List.of())
            );
        }
    }

    @Test
    void startAfterTheAdminWhoCannotSignInIsDeletedCreatesTheBootstrapAdmin()
        throws Exception {
        this.user("admin", "type: plain", "pass: Admin-Secret-1");
        YamlUserSignInIT.earlierImport("admin", BCrypt.hashpw("Admin-Secret-1", BCrypt.gensalt()));
        // The recovery the upgrade notes give.
        try (Connection conn = YamlUserSignInIT.source.getConnection();
            Statement stmt = conn.createStatement()) {
            stmt.execute("DELETE FROM users WHERE username = 'admin'");
        }
        final String home = System.getProperty("pantera.home");
        System.setProperty("pantera.home", this.dir.toString());
        try {
            this.importUsers();
        } finally {
            if (home == null) {
                System.clearProperty("pantera.home");
            } else {
                System.setProperty("pantera.home", home);
            }
        }
        MatcherAssert.assertThat(
            this.signsIn(
                "admin",
                Files.readString(this.dir.resolve("bootstrap-admin-password")).strip()
            ),
            new IsEqual<>(true)
        );
    }

    @Test
    void copyLosesToAPasswordSetMeanwhile() throws Exception {
        this.bob();
        YamlUserSignInIT.earlierImport("bob", YamlUserSignInIT.DIGEST);
        final String read = YamlUserSignInIT.stored("bob");
        // The password is set again between the check's read and its copy.
        new UserDao(YamlUserSignInIT.source).alterPassword(
            "bob", Json.createObjectBuilder().add("new_pass", "Bob-Set-Again-1!").build()
        );
        MatcherAssert.assertThat(
            "the copy of the hash as read changes nothing",
            new ImportedPasswords(
                YamlUserSignInIT.source, this.dir.resolve("security").resolve("users")
            ).copy("bob", read),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the password set meanwhile signs in",
            this.signsIn("bob", "Bob-Set-Again-1!"), new IsEqual<>(true)
        );
    }

    @Test
    void checkThatFindsEveryUserMatchingIsNotRunAgain() throws Exception {
        this.user("alice", "type: plain", "pass: Alice-Secret-1");
        YamlUserSignInIT.earlierImport("alice", null);
        YamlUserSignInIT.setStored("alice", BCrypt.hashpw("Alice-Secret-1", BCrypt.gensalt()));
        this.importUsers();
        YamlUserSignInIT.setStored(
            "alice",
            BCrypt.hashpw(BCrypt.hashpw("Alice-Secret-1", BCrypt.gensalt()), BCrypt.gensalt())
        );
        try (LogCapture logs = LogCapture.of(YamlUserSignInIT.LOGGER)) {
            this.importUsers();
            MatcherAssert.assertThat(
                YamlUserSignInIT.messages(logs, "imported_password_check"),
                new IsEqual<>(List.of())
            );
        }
    }

    @Test
    void importAgainKeepsAPasswordSetSince() throws Exception {
        this.user("alice", "type: plain", "pass: Alice-Secret-1");
        new UserDao(YamlUserSignInIT.source).addOrUpdate(
            Json.createObjectBuilder().add("type", "local").add("pass", "Alice-Set-In-Ui-1!")
                .build(),
            "alice"
        );
        YamlUserSignInIT.importedBy(4);
        this.importUsers();
        MatcherAssert.assertThat(
            this.signsIn("alice", "Alice-Set-In-Ui-1!"), new IsEqual<>(true)
        );
    }

    @Test
    void importAgainKeepsTheStateOfAUser() throws Exception {
        this.user("alice", "type: plain", "pass: Alice-Secret-1", "enabled: false");
        new UserDao(YamlUserSignInIT.source).addOrUpdate(
            Json.createObjectBuilder().add("type", "local").add("pass", "Alice-Secret-1").build(),
            "alice"
        );
        YamlUserSignInIT.importedBy(4);
        this.importUsers();
        MatcherAssert.assertThat(
            this.signsIn("alice", "Alice-Secret-1"), new IsEqual<>(true)
        );
    }

    @Test
    void importAgainAddsTheUserOfANewFile() throws Exception {
        this.user("carol", "type: plain", "pass: Carol-Secret-1");
        YamlUserSignInIT.importedBy(4);
        this.importUsers();
        MatcherAssert.assertThat(
            this.signsIn("carol", "Carol-Secret-1"), new IsEqual<>(true)
        );
    }

    @Test
    void userTheImportAgainKeepsWithoutAPasswordSignsInWithNone() throws Exception {
        this.keptWithoutPassword();
        YamlUserSignInIT.importedBy(4);
        this.importUsers();
        MatcherAssert.assertThat(
            "the import keeps what is stored: no password",
            Arrays.asList(YamlUserSignInIT.stored("hank"), YamlUserSignInIT.stored("ivy")),
            new IsEqual<>(Arrays.asList(null, ""))
        );
        final List<String> answers = new ArrayList<>(6);
        final List<String> expected = new ArrayList<>(6);
        for (final String name : List.of("hank", "ivy")) {
            final String file = String.format(
                "%s-Secret-1", name.substring(0, 1).toUpperCase(Locale.ROOT) + name.substring(1)
            );
            for (final String pass : List.of(file, "", "Other-Secret-1")) {
                // Each sign-in is checked, never delayed by the one before.
                YamlUserSignInIT.forgetFailures();
                final PasswordCheck.Outcome outcome = this.check(name, pass);
                String answer = "wrong password";
                if (outcome.user().isPresent()) {
                    answer = "signed in";
                } else if (outcome.refusal().isPresent()) {
                    answer = "refused: " + outcome.refusal().get().reason();
                }
                answers.add(String.format("%s with '%s': %s", name, pass, answer));
                expected.add(String.format("%s with '%s': wrong password", name, pass));
            }
        }
        MatcherAssert.assertThat(
            "no password signs in, the one of the file and the empty one included",
            answers, new IsEqual<>(expected)
        );
    }

    @Test
    void importAgainNamesEachUserItKeepsWithoutAPassword() throws Exception {
        this.keptWithoutPassword();
        // Kept with a password: not named.
        this.user("jack", "type: plain", "pass: Jack-Secret-1");
        new UserDao(YamlUserSignInIT.source).addOrUpdate(
            Json.createObjectBuilder().add("type", "local").add("pass", "Jack-Set-In-Ui-1!")
                .build(),
            "jack"
        );
        // A user of an identity provider has no password here: not named.
        this.user("kim", "type: okta");
        new UserDao(YamlUserSignInIT.source).addOrUpdate(
            Json.createObjectBuilder().add("type", "okta").build(), "kim"
        );
        // A new user whose file gives no password is not kept: not named.
        this.user("lena", "type: plain");
        YamlUserSignInIT.importedBy(4);
        try (LogCapture logs = LogCapture.of(YamlUserSignInIT.LOGGER)) {
            this.importUsers();
            final List<Map<String, Object>> warned = logs.action("imported_password_check");
            MatcherAssert.assertThat(
                "one warning per user kept without a password, naming the user",
                warned.stream()
                    .map(event -> event.get("log.level") + " " + event.get("user.name"))
                    .sorted()
                    .toList(),
                new IsEqual<>(List.of("WARN hank", "WARN ivy"))
            );
            MatcherAssert.assertThat(
                "each says that the user cannot sign in with a password until one is set",
                warned.stream()
                    .map(event -> String.valueOf(event.get("message")))
                    .filter(
                        msg -> msg.contains("cannot sign in with a password until one is set")
                    )
                    .count(),
                new IsEqual<>(2L)
            );
        }
    }

    @Test
    void startCheckNamesAUserOfAnEarlierImportWithoutAPassword() throws Exception {
        this.user("hank", "type: plain", "pass: Hank-Secret-1");
        YamlUserSignInIT.earlierImport("hank", null);
        YamlUserSignInIT.setStored("hank", "");
        try (LogCapture logs = LogCapture.of(YamlUserSignInIT.LOGGER)) {
            this.importUsers();
            MatcherAssert.assertThat(
                "the start names the user who has no password",
                logs.action("imported_password_check").stream()
                    .map(
                        event -> event.get("user.name") + ": " + String.valueOf(
                            event.get("message")
                        ).contains("cannot sign in with a password until one is set")
                    )
                    .toList(),
                new IsEqual<>(List.of("hank: true"))
            );
        }
        MatcherAssert.assertThat(
            "and the password of the file does not sign in",
            this.signsIn("hank", "Hank-Secret-1"), new IsEqual<>(false)
        );
    }

    @Test
    void sha256UserOfAnImportBefore22SignsInWithThePassword() throws Exception {
        this.bob();
        new UserDao(YamlUserSignInIT.source).addOrUpdate(
            Json.createObjectBuilder().add("type", "local").build(), "bob"
        );
        // 2.0 and 2.1 stored the digest of a sha256 file as it is.
        YamlUserSignInIT.setStored("bob", YamlUserSignInIT.DIGEST);
        YamlUserSignInIT.importedBy(4);
        this.importUsers();
        MatcherAssert.assertThat(
            this.signsIn("bob", YamlUserSignInIT.BOB), new IsEqual<>(true)
        );
    }

    /**
     * Check that a start names bob, marks nothing, and leaves him signing in
     * with what the file holds, as before.
     * @param value What the file of bob holds
     * @throws Exception On an error
     */
    private void namedAndKept(final String value) throws Exception {
        try (LogCapture logs = LogCapture.of(YamlUserSignInIT.LOGGER)) {
            this.importUsers();
            MatcherAssert.assertThat(
                "the start names the user",
                YamlUserSignInIT.messages(logs, "imported_password_check"),
                YamlUserSignInIT.naming("bob")
            );
            MatcherAssert.assertThat(
                "and gives him no password",
                YamlUserSignInIT.messages(logs, "imported_password_repair"),
                new IsEqual<>(List.of())
            );
        }
        MatcherAssert.assertThat(
            "what the file holds signs in, as before",
            this.signsIn("bob", value), new IsEqual<>(true)
        );
    }

    /**
     * Two users of files of type plain that an import of 2.0 or 2.1 left
     * without a password: hank with none ({@code NULL}), ivy with an empty
     * one.
     * @throws Exception On an error
     */
    private void keptWithoutPassword() throws Exception {
        for (final String name : List.of("hank", "ivy")) {
            this.user(
                name, "type: plain",
                String.format(
                    "pass: %s-Secret-1",
                    name.substring(0, 1).toUpperCase(Locale.ROOT) + name.substring(1)
                )
            );
            new UserDao(YamlUserSignInIT.source).addOrUpdate(
                Json.createObjectBuilder().add("type", "local").build(), name
            );
        }
        YamlUserSignInIT.setStored("hank", null);
        YamlUserSignInIT.setStored("ivy", "");
    }

    /**
     * Write the file of bob: type sha256 with the digest of his password.
     * @throws IOException On a write error
     */
    private void bob() throws IOException {
        this.user("bob", "type: sha256", "pass: " + YamlUserSignInIT.DIGEST);
    }

    /**
     * Write a user file.
     * @param name User name
     * @param lines Lines of the file
     * @throws IOException On a write error
     */
    private void user(final String name, final String... lines) throws IOException {
        final Path users = this.dir.resolve("security").resolve("users");
        Files.createDirectories(users);
        Files.writeString(users.resolve(name + ".yaml"), String.join("\n", lines));
    }

    /**
     * Start as a server with a database starts: the import runs.
     */
    private void importUsers() {
        new YamlToDbMigrator(
            YamlUserSignInIT.source, this.dir.resolve("security"), this.dir.resolve("repo")
        ).migrate();
    }

    /**
     * Sign in through the chain of the server's settings.
     * @param name User name
     * @param pass Password
     * @return Whether the chain accepted the login
     * @throws IOException On a settings error
     */
    private boolean signsIn(final String name, final String pass) throws IOException {
        return this.check(name, pass).user().isPresent();
    }

    /**
     * Check a login through the chain of the server's settings.
     * @param name User name
     * @param pass Password
     * @return What the chain answered
     * @throws IOException On a settings error
     */
    private PasswordCheck.Outcome check(final String name, final String pass)
        throws IOException {
        if (this.settings == null) {
            this.settings = new YamlSettings(
                Yaml.createYamlInput(
                    String.join(
                        "\n",
                        "meta:",
                        "  storage:",
                        "    type: fs",
                        "    path: " + this.dir.resolve("repo"),
                        "  credentials:",
                        "    - type: local",
                        "  policy:",
                        "    type: local",
                        "    storage:",
                        "      type: fs",
                        "      path: " + this.dir.resolve("security")
                    )
                ).readYamlMapping(),
                this.dir, new QuartzService(), Optional.of(YamlUserSignInIT.pool())
            );
        }
        return new PasswordCheck(this.settings.authz().authentication(), YamlUserSignInIT.API)
            .now(name, pass);
    }

    /**
     * Forget every failed login, so that the next login is checked.
     * @throws SQLException On a database error
     */
    private static void forgetFailures() throws SQLException {
        try (Connection conn = YamlUserSignInIT.source.getConnection();
            Statement stmt = conn.createStatement()) {
            stmt.execute("DELETE FROM login_failures");
        }
    }

    /**
     * Store a user and the end of the import the way 2.2.0 to 2.2.20 did:
     * the import handed {@code UserDao} a bcrypt hash of a plain password,
     * or the digest of a sha256 one, and {@code UserDao} hashed it.
     * @param name User name
     * @param pass What that import handed over, or {@code null} for none
     */
    private static void earlierImport(final String name, final String pass) {
        final JsonObjectBuilder info = Json.createObjectBuilder().add("type", "local");
        if (pass != null) {
            info.add("pass", pass);
        }
        new UserDao(YamlUserSignInIT.source).addOrUpdate(info.build(), name);
        YamlUserSignInIT.importedBy(6);
    }

    /**
     * Store the end of an import the way an earlier version did.
     * @param version Import version: 4 and 5 for 2.0 and 2.1, 6 for 2.2.0 to 2.2.20
     */
    private static void importedBy(final int version) {
        new SettingsDao(YamlUserSignInIT.source).put(
            "migration_completed",
            Json.createObjectBuilder()
                .add("completed", true)
                .add("version", version)
                .add("timestamp", System.currentTimeMillis())
                .build(),
            "system"
        );
    }

    /**
     * Replace the stored password of a user.
     * @param name User name
     * @param hash Stored password
     * @throws SQLException On a database error
     */
    private static void setStored(final String name, final String hash) throws SQLException {
        try (Connection conn = YamlUserSignInIT.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "UPDATE users SET password_hash = ? WHERE username = ?"
            )) {
            stmt.setString(1, hash);
            stmt.setString(2, name);
            stmt.executeUpdate();
        }
    }

    /**
     * Messages of the records with an action.
     * @param logs Captured records
     * @param action ECS event.action
     * @return Messages
     */
    private static List<String> messages(final LogCapture logs, final String action) {
        return logs.action(action).stream()
            .map(event -> String.valueOf(event.get("message")))
            .toList();
    }

    /**
     * One message that names users.
     * @param names Names, as the message lists them
     * @return Matcher
     */
    private static Matcher<Iterable<? extends String>> naming(final String names) {
        return new IsIterableContainingInOrder<>(
            List.<Matcher<? super String>>of(new StringContains(names))
        );
    }

    /**
     * The stored password hash of a user.
     * @param name User name
     * @return Stored hash
     * @throws SQLException On a database error
     */
    private static String stored(final String name) throws SQLException {
        try (Connection conn = YamlUserSignInIT.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "SELECT password_hash FROM users WHERE username = ?"
            )) {
            stmt.setString(1, name);
            try (ResultSet rows = stmt.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalStateException("No user " + name);
                }
                return rows.getString(1);
            }
        }
    }

    /**
     * A new connection pool to the database. The settings of a server
     * close theirs.
     * @return Pool
     */
    private static HikariDataSource pool() {
        final HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(YamlUserSignInIT.PG.getJdbcUrl());
        cfg.setUsername(YamlUserSignInIT.PG.getUsername());
        cfg.setPassword(YamlUserSignInIT.PG.getPassword());
        cfg.setMaximumPoolSize(4);
        return new HikariDataSource(cfg);
    }
}
