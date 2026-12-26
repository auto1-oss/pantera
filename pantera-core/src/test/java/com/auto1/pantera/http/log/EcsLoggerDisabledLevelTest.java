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
package com.auto1.pantera.http.log;

import java.util.concurrent.atomic.AtomicInteger;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * A record of a level the logger does not write is not built: hot paths log
 * at DEBUG per file or per link, and building those records (masking every
 * URL, rendering stack traces) cost more than the work they describe.
 * The test configuration writes DEBUG and above, so TRACE is off.
 *
 * @since 2.2.21
 */
final class EcsLoggerDisabledLevelTest {

    /**
     * Logger of the test.
     */
    private static final String LOGGER = "com.auto1.pantera.test.disabledlevel";

    @Test
    void recordOfALevelThatIsOffDoesNotReadItsError() {
        final AtomicInteger reads = new AtomicInteger();
        EcsLogger.trace(EcsLoggerDisabledLevelTest.LOGGER)
            .message("never written")
            .error(new CountingFailure(reads))
            .errorSummary(new CountingFailure(reads))
            .log();
        MatcherAssert.assertThat(
            "the error of a record that is not written is never read",
            reads.get(), new IsEqual<>(0)
        );
    }

    @Test
    void recordOfALevelThatIsOnKeepsItsError() {
        final AtomicInteger reads = new AtomicInteger();
        try (LogCapture logs = LogCapture.of(EcsLoggerDisabledLevelTest.LOGGER)) {
            EcsLogger.debug(EcsLoggerDisabledLevelTest.LOGGER)
                .message("written")
                .eventAction("disabled_level_test")
                .field("url.path", "/repo/pkg")
                .error(new CountingFailure(reads))
                .log();
            MatcherAssert.assertThat(
                "the record carries the error message",
                logs.action("disabled_level_test").get(0).get("error.message"),
                new IsEqual<>("boom")
            );
            MatcherAssert.assertThat(
                "the record carries its fields",
                logs.action("disabled_level_test").get(0).get("url.path"),
                new IsEqual<>("/repo/pkg")
            );
        }
    }

    /**
     * Failure that counts how often its message is read.
     *
     * @since 2.2.21
     */
    private static final class CountingFailure extends IllegalStateException {

        private static final long serialVersionUID = 1L;

        /**
         * Reads of the message.
         */
        private final transient AtomicInteger reads;

        CountingFailure(final AtomicInteger reads) {
            super("boom");
            this.reads = reads;
        }

        @Override
        public String getMessage() {
            this.reads.incrementAndGet();
            return super.getMessage();
        }
    }
}
