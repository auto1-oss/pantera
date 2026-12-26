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
package com.auto1.pantera.http.cache;

import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.headers.Header;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * Test case for {@link ListRevalidation}.
 *
 * @since 2.2.21
 */
final class ListRevalidationTest {

    /**
     * Lifetime of a confirmed list.
     */
    private static final Duration LIFETIME = Duration.ofMinutes(10);

    @Test
    void asksWithTheValidatorsOfTheStoredList() {
        final ListRevalidation lists = new ListRevalidation();
        lists.stored(
            "vendor/pkg",
            Headers.from(
                new Header("ETag", "\"abc\""),
                new Header("Last-Modified", "Mon, 21 Dec 2026 12:25:38 GMT")
            )
        );
        MatcherAssert.assertThat(
            lists.conditional("vendor/pkg").values("If-None-Match"),
            new IsEqual<>(List.of("\"abc\""))
        );
        MatcherAssert.assertThat(
            lists.conditional("vendor/pkg").values("If-Modified-Since"),
            new IsEqual<>(List.of("Mon, 21 Dec 2026 12:25:38 GMT"))
        );
    }

    @Test
    void asksWithoutConditionForAListItDoesNotKnow() {
        MatcherAssert.assertThat(
            new ListRevalidation().conditional("vendor/pkg").isEmpty(),
            new IsEqual<>(true)
        );
    }

    @Test
    void aNotModifiedAnswerConfirmsTheStoredListForTheLifetime() {
        final Moving clock = new Moving(Instant.parse("2026-12-21T12:00:00Z"));
        final ListRevalidation lists = new ListRevalidation(clock);
        lists.stored("vendor/pkg", Headers.from(new Header("ETag", "\"abc\"")));
        lists.notModified("vendor/pkg");
        clock.advance(Duration.ofMinutes(9));
        MatcherAssert.assertThat(
            "confirmed nine minutes ago",
            lists.confirmedWithin("vendor/pkg", ListRevalidationTest.LIFETIME),
            new IsEqual<>(true)
        );
        clock.advance(Duration.ofMinutes(2));
        MatcherAssert.assertThat(
            "confirmed eleven minutes ago",
            lists.confirmedWithin("vendor/pkg", ListRevalidationTest.LIFETIME),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the validators are kept",
            lists.conditional("vendor/pkg").values("If-None-Match"),
            new IsEqual<>(List.of("\"abc\""))
        );
    }

    @Test
    void storingAListDoesNotConfirmIt() {
        final ListRevalidation lists = new ListRevalidation();
        lists.stored("vendor/pkg", Headers.from(new Header("ETag", "\"abc\"")));
        MatcherAssert.assertThat(
            lists.confirmedWithin("vendor/pkg", ListRevalidationTest.LIFETIME),
            new IsEqual<>(false)
        );
    }

    @Test
    void aNewListReplacesTheValidatorsAndTheConfirmation() {
        final ListRevalidation lists = new ListRevalidation();
        lists.stored("vendor/pkg", Headers.from(new Header("ETag", "\"old\"")));
        lists.notModified("vendor/pkg");
        lists.stored("vendor/pkg", Headers.from(new Header("ETag", "\"new\"")));
        MatcherAssert.assertThat(
            "the new validator",
            lists.conditional("vendor/pkg").values("If-None-Match"),
            new IsEqual<>(List.of("\"new\""))
        );
        MatcherAssert.assertThat(
            "the storage time of the new list decides",
            lists.confirmedWithin("vendor/pkg", ListRevalidationTest.LIFETIME),
            new IsEqual<>(false)
        );
    }

    @Test
    void notModifiedForAListItDoesNotKnowConfirmsNothing() {
        final ListRevalidation lists = new ListRevalidation();
        lists.notModified("vendor/pkg");
        MatcherAssert.assertThat(
            lists.confirmedWithin("vendor/pkg", ListRevalidationTest.LIFETIME),
            new IsEqual<>(false)
        );
    }

    /**
     * Clock the test moves forward.
     */
    private static final class Moving extends Clock {
        /**
         * Current instant.
         */
        private Instant now;

        Moving(final Instant start) {
            this.now = start;
        }

        void advance(final Duration step) {
            this.now = this.now.plus(step);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return this.now;
        }
    }
}
