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
package com.auto1.pantera.auth.signin;

import java.time.Instant;
import java.util.List;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * What every {@link SignInFailureStore} does.
 *
 * @since 2.2.15
 */
abstract class SignInFailureStoreContract {

    /**
     * A time to count from.
     */
    static final Instant START = Instant.parse("2026-01-01T10:00:00Z");

    /**
     * A new, empty store.
     *
     * @return Store
     */
    abstract SignInFailureStore store();

    @Test
    void eventOfANewLineIsKeptAsItIs() {
        final SignInFailureStore store = this.store();
        final SignInFailure event = SignInFailureStoreContract.key("alice", "192.0.2.7", 1);
        store.save(List.of(event));
        MatcherAssert.assertThat(
            store.list(SignInFailureStoreContract.all(SignInFailure.API_KEY)),
            new IsEqual<>(new SignInFailureStore.Page(List.of(event), 1))
        );
    }

    @Test
    void laterEventOfTheSameLineAddsItsCountsAndBringsItsTexts() {
        final SignInFailureStore store = this.store();
        store.save(List.of(SignInFailureStoreContract.key("alice", "192.0.2.7", 2)));
        store.save(
            List.of(
                new SignInFailure(
                    SignInFailure.API_KEY, "alice", "192.0.2.7", "key-1", "api_key_revoked",
                    true, "Gradle/8.9", "repository", 3L, 1L,
                    SignInFailureStoreContract.START.plusSeconds(60),
                    SignInFailureStoreContract.START.plusSeconds(90), 0, null, ""
                )
            )
        );
        MatcherAssert.assertThat(
            store.list(SignInFailureStoreContract.all(SignInFailure.API_KEY)).items(),
            new IsEqual<>(
                List.of(
                    new SignInFailure(
                        SignInFailure.API_KEY, "alice", "192.0.2.7", "key-1", "api_key_revoked",
                        true, "Gradle/8.9", "repository", 5L, 1L,
                        SignInFailureStoreContract.START,
                        SignInFailureStoreContract.START.plusSeconds(90), 0, null, ""
                    )
                )
            )
        );
    }

    @Test
    void userAddressKeyAndKindEachMakeALineOfTheirOwn() {
        final SignInFailureStore store = this.store();
        store.save(
            List.of(
                SignInFailureStoreContract.key("alice", "192.0.2.7", 1),
                SignInFailureStoreContract.key("alice", "192.0.2.8", 1),
                SignInFailureStoreContract.key("bob", "192.0.2.7", 1),
                new SignInFailure(
                    SignInFailure.API_KEY, "alice", "192.0.2.7", "key-2", "api_key_expired",
                    true, "", "repository", 1L, 0L, SignInFailureStoreContract.START,
                    SignInFailureStoreContract.START, 0, null, ""
                ),
                new SignInFailure(
                    SignInFailure.PASSWORD, "alice", "192.0.2.7", "", "wrong_credentials",
                    true, "", "ui", 1L, 0L, SignInFailureStoreContract.START,
                    SignInFailureStoreContract.START, 0, null, ""
                )
            )
        );
        MatcherAssert.assertThat(
            "four lines of rejected keys",
            store.list(SignInFailureStoreContract.all(SignInFailure.API_KEY)).total(),
            new IsEqual<>(4)
        );
        MatcherAssert.assertThat(
            "one of failed passwords",
            store.list(SignInFailureStoreContract.all(SignInFailure.PASSWORD)).total(),
            new IsEqual<>(1)
        );
    }

    @Test
    void linesAreListedMostRecentFirstAndInPages() {
        final SignInFailureStore store = this.store();
        for (int idx = 0; idx < 5; idx += 1) {
            store.save(
                List.of(
                    new SignInFailure(
                        SignInFailure.PASSWORD, "user-" + idx, "192.0.2.7", "",
                        "wrong_credentials", true, "", "ui", 1L, 0L,
                        SignInFailureStoreContract.START.plusSeconds(idx),
                        SignInFailureStoreContract.START.plusSeconds(idx), 0, null, ""
                    )
                )
            );
        }
        final SignInFailureStore.Page page = store.list(
            new SignInFailureStore.Query(SignInFailure.PASSWORD, "", false, "", 2, 1)
        );
        MatcherAssert.assertThat(
            "the second and third most recent",
            page.items().stream().map(SignInFailure::username).toList(),
            new IsEqual<>(List.of("user-3", "user-2"))
        );
        MatcherAssert.assertThat("of five", page.total(), new IsEqual<>(5));
    }

    @Test
    void linesAreFoundByAPartOfTheUserNameAndOfTheAddress() {
        final SignInFailureStore store = this.store();
        store.save(
            List.of(
                SignInFailureStoreContract.key("alice@example.com", "192.0.2.7", 1),
                SignInFailureStoreContract.key("alice_100%", "198.51.100.9", 1),
                SignInFailureStoreContract.key("bob@example.com", "192.0.2.8", 1)
            )
        );
        MatcherAssert.assertThat(
            "a part of the name, whatever its case",
            store.list(
                new SignInFailureStore.Query(SignInFailure.API_KEY, "ALICE", false, "", 10, 0)
            ).total(),
            new IsEqual<>(2)
        );
        MatcherAssert.assertThat(
            "the whole name only when asked for exactly that",
            store.list(
                new SignInFailureStore.Query(SignInFailure.API_KEY, "alice", true, "", 10, 0)
            ).total(),
            new IsEqual<>(0)
        );
        MatcherAssert.assertThat(
            "a part of the address",
            store.list(
                new SignInFailureStore.Query(SignInFailure.API_KEY, "", false, "192.0.2.", 10, 0)
            ).total(),
            new IsEqual<>(2)
        );
        MatcherAssert.assertThat(
            "a percent sign is a character to look for, not a wildcard",
            store.list(
                new SignInFailureStore.Query(SignInFailure.API_KEY, "100%", false, "", 10, 0)
            ).total(),
            new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "and so is an underscore",
            store.list(
                new SignInFailureStore.Query(SignInFailure.API_KEY, "e_1", false, "", 10, 0)
            ).total(),
            new IsEqual<>(1)
        );
    }

    @Test
    void secondFactorKeepsItsPauseAndAnUnlockItsActor() {
        final SignInFailureStore store = this.store();
        final SignInFailure hit = new SignInFailure(
            SignInFailure.SECOND_FACTOR, "alice", "192.0.2.7", "", "second_factor_failed", true,
            "Mozilla/5.0", "ui", 1L, 0L, SignInFailureStoreContract.START,
            SignInFailureStoreContract.START, 5,
            SignInFailureStoreContract.START.plusSeconds(900), ""
        );
        final SignInFailure unlock = new SignInFailure(
            SignInFailure.UNLOCK, "alice", "", "", "unlocked", true, "", "", 1L, 0L,
            SignInFailureStoreContract.START, SignInFailureStoreContract.START, 0, null, "admin"
        );
        store.save(List.of(hit, unlock));
        MatcherAssert.assertThat(
            "the unconfirmed second factor",
            store.list(SignInFailureStoreContract.all(SignInFailure.SECOND_FACTOR)).items(),
            new IsEqual<>(List.of(hit))
        );
        MatcherAssert.assertThat(
            "the unlock",
            store.list(SignInFailureStoreContract.all(SignInFailure.UNLOCK)).items(),
            new IsEqual<>(List.of(unlock))
        );
    }

    @Test
    void linesAreSortedByTheColumnAskedFor() {
        final SignInFailureStore store = this.store();
        store.save(
            List.of(
                SignInFailureStoreContract.line("carol", "192.0.2.30", 5L, 2L, 30, 300),
                SignInFailureStoreContract.line("alice", "192.0.2.10", 50L, 0L, 10, 100),
                SignInFailureStoreContract.line("bob", "192.0.2.20", 1L, 9L, 20, 200)
            )
        );
        MatcherAssert.assertThat(
            "most rejected first",
            SignInFailureStoreContract.users(
                store, SignInFailureStore.Sort.COUNT, true
            ),
            new IsEqual<>(List.of("alice", "carol", "bob"))
        );
        MatcherAssert.assertThat(
            "least rejected first",
            SignInFailureStoreContract.users(
                store, SignInFailureStore.Sort.COUNT, false
            ),
            new IsEqual<>(List.of("bob", "carol", "alice"))
        );
        MatcherAssert.assertThat(
            "most refused first",
            SignInFailureStoreContract.users(
                store, SignInFailureStore.Sort.REFUSED, true
            ),
            new IsEqual<>(List.of("bob", "carol", "alice"))
        );
        MatcherAssert.assertThat(
            "by user name",
            SignInFailureStoreContract.users(
                store, SignInFailureStore.Sort.USER, false
            ),
            new IsEqual<>(List.of("alice", "bob", "carol"))
        );
        MatcherAssert.assertThat(
            "by client address, last first",
            SignInFailureStoreContract.users(
                store, SignInFailureStore.Sort.CLIENT_IP, true
            ),
            new IsEqual<>(List.of("carol", "bob", "alice"))
        );
        MatcherAssert.assertThat(
            "first seen earliest first",
            SignInFailureStoreContract.users(
                store, SignInFailureStore.Sort.FIRST_SEEN, false
            ),
            new IsEqual<>(List.of("alice", "bob", "carol"))
        );
        MatcherAssert.assertThat(
            "last seen earliest first",
            SignInFailureStoreContract.users(
                store, SignInFailureStore.Sort.LAST_SEEN, false
            ),
            new IsEqual<>(List.of("alice", "bob", "carol"))
        );
    }

    @Test
    void equalValuesKeepTheMostRecentFirstAcrossPages() {
        final SignInFailureStore store = this.store();
        for (int idx = 0; idx < 5; idx += 1) {
            store.save(
                List.of(
                    SignInFailureStoreContract.line(
                        "user-" + idx, "192.0.2.7", 3L, 0L, idx, idx
                    )
                )
            );
        }
        final SignInFailureStore.Page page = store.list(
            new SignInFailureStore.Query(
                SignInFailure.API_KEY, "", false, "", null, "",
                SignInFailureStore.Sort.COUNT, true, 2, 1
            )
        );
        MatcherAssert.assertThat(
            page.items().stream().map(SignInFailure::username).toList(),
            new IsEqual<>(List.of("user-3", "user-2"))
        );
    }

    @Test
    void linesAreFilteredByWhetherTheKeyWasIssuedHereAndByReason() {
        final SignInFailureStore store = this.store();
        store.save(
            List.of(
                SignInFailureStoreContract.key("alice", "192.0.2.7", 1),
                new SignInFailure(
                    SignInFailure.API_KEY, "", "192.0.2.8", "", "api_key_unknown", false,
                    "npm/11.0.0", "repository", 7L, 0L, SignInFailureStoreContract.START,
                    SignInFailureStoreContract.START, 0, null, ""
                ),
                new SignInFailure(
                    SignInFailure.API_KEY, "bob", "192.0.2.9", "key-2", "api_key_revoked", true,
                    "npm/11.0.0", "repository", 2L, 0L, SignInFailureStoreContract.START,
                    SignInFailureStoreContract.START, 0, null, ""
                )
            )
        );
        MatcherAssert.assertThat(
            "the keys issued here",
            SignInFailureStoreContract.users(store, true, ""),
            new IsEqual<>(List.of("alice", "bob"))
        );
        MatcherAssert.assertThat(
            "the keys issued elsewhere",
            SignInFailureStoreContract.users(store, false, ""),
            new IsEqual<>(List.of(""))
        );
        MatcherAssert.assertThat(
            "one reason",
            SignInFailureStoreContract.users(store, null, "api_key_revoked"),
            new IsEqual<>(List.of("bob"))
        );
        MatcherAssert.assertThat(
            "both filters at once",
            SignInFailureStoreContract.users(store, false, "api_key_revoked"),
            new IsEqual<>(List.of())
        );
    }

    @Test
    void linesNotSeenSinceATimeArePurged() {
        final SignInFailureStore store = this.store();
        store.save(
            List.of(
                SignInFailureStoreContract.key("old", "192.0.2.7", 1),
                new SignInFailure(
                    SignInFailure.API_KEY, "recent", "192.0.2.7", "key-1", "api_key_expired",
                    true, "", "repository", 1L, 0L,
                    SignInFailureStoreContract.START.plusSeconds(3600),
                    SignInFailureStoreContract.START.plusSeconds(3600), 0, null, ""
                )
            )
        );
        MatcherAssert.assertThat(
            "one line is removed",
            store.purge(SignInFailureStoreContract.START.plusSeconds(60)), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "the recent one stays",
            store.list(SignInFailureStoreContract.all(SignInFailure.API_KEY)).items()
                .stream().map(SignInFailure::username).toList(),
            new IsEqual<>(List.of("recent"))
        );
    }

    @Test
    void overlongTextsAreCutNotRefused() {
        final SignInFailureStore store = this.store();
        store.save(
            List.of(
                new SignInFailure(
                    SignInFailure.PASSWORD, "alice", "192.0.2.7", "", "wrong_credentials",
                    true, "a".repeat(5000), "repository", 1L, 0L,
                    SignInFailureStoreContract.START, SignInFailureStoreContract.START, 0,
                    null, ""
                )
            )
        );
        MatcherAssert.assertThat(
            store.list(SignInFailureStoreContract.all(SignInFailure.PASSWORD)).items().get(0)
                .userAgent().length(),
            new IsEqual<>(512)
        );
    }

    /**
     * A rejected key of a user from an address, first and last seen at
     * {@link #START}.
     *
     * @param user User name
     * @param address Client address
     * @param hits Times rejected
     * @return Event
     */
    static SignInFailure key(final String user, final String address, final long hits) {
        return new SignInFailure(
            SignInFailure.API_KEY, user, address, "key-1", "api_key_expired", true,
            "Apache-Maven/3.9.9", "repository", hits, 0L, SignInFailureStoreContract.START,
            SignInFailureStoreContract.START, 0, null, ""
        );
    }

    /**
     * A rejected key with its own counts and times.
     *
     * @param user User name
     * @param address Client address
     * @param hits Times rejected
     * @param refused Times refused
     * @param first Seconds after {@link #START} it was first seen
     * @param last Seconds after {@link #START} it was last seen
     * @return Event
     */
    private static SignInFailure line(
        final String user, final String address, final long hits, final long refused,
        final int first, final int last
    ) {
        return new SignInFailure(
            SignInFailure.API_KEY, user, address, "key-1", "api_key_expired", true,
            "Apache-Maven/3.9.9", "repository", hits, refused,
            SignInFailureStoreContract.START.plusSeconds(first),
            SignInFailureStoreContract.START.plusSeconds(last), 0, null, ""
        );
    }

    /**
     * Users of the rejected keys in the order asked for.
     *
     * @param store Store
     * @param sort Column
     * @param descending Whether the largest value comes first
     * @return User names
     */
    private static List<String> users(
        final SignInFailureStore store, final SignInFailureStore.Sort sort,
        final boolean descending
    ) {
        return store.list(
            new SignInFailureStore.Query(
                SignInFailure.API_KEY, "", false, "", null, "", sort, descending, 100, 0
            )
        ).items().stream().map(SignInFailure::username).toList();
    }

    /**
     * Users of the rejected keys that match the filters, by user name.
     *
     * @param store Store
     * @param verified Whether the key was issued here; null for both
     * @param reason Reason, empty for all
     * @return User names
     */
    private static List<String> users(
        final SignInFailureStore store, final Boolean verified, final String reason
    ) {
        return store.list(
            new SignInFailureStore.Query(
                SignInFailure.API_KEY, "", false, "", verified, reason,
                SignInFailureStore.Sort.USER, false, 100, 0
            )
        ).items().stream().map(SignInFailure::username).toList();
    }

    private static SignInFailureStore.Query all(final String kind) {
        return new SignInFailureStore.Query(kind, "", false, "", 100, 0);
    }
}
