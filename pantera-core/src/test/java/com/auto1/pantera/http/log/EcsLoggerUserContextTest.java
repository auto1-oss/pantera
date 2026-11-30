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

import org.apache.logging.log4j.ThreadContext;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A record that names its user carries that user, whatever user the thread
 * it is written on last worked for: {@link EcsLogger#userContext(String)}.
 *
 * @since 2.2.18
 */
final class EcsLoggerUserContextTest {

    /**
     * Logger of the test.
     */
    private static final String LOGGER = "com.auto1.pantera.test.usercontext";

    /**
     * Action of the test's records.
     */
    private static final String ACTION = "user_context_test";

    @BeforeEach
    @AfterEach
    void clean() {
        ThreadContext.remove(EcsMdc.USER_NAME);
    }

    @Test
    void recordNamesItsUserOverTheUserTheThreadHolds() {
        ThreadContext.put(EcsMdc.USER_NAME, "someone-else");
        try (LogCapture logs = LogCapture.of(EcsLoggerUserContextTest.LOGGER)) {
            EcsLogger.info(EcsLoggerUserContextTest.LOGGER)
                .message("Settings saved")
                .eventAction(EcsLoggerUserContextTest.ACTION)
                .userContext("admin")
                .log();
            MatcherAssert.assertThat(
                "the record carries the user it names",
                logs.action(EcsLoggerUserContextTest.ACTION).get(0).get(EcsMdc.USER_NAME),
                new IsEqual<>("admin")
            );
        }
        MatcherAssert.assertThat(
            "the thread has its own user back",
            ThreadContext.get(EcsMdc.USER_NAME), new IsEqual<>("someone-else")
        );
    }

    @Test
    void recordNamesItsUserOnAThreadThatHoldsNone() {
        try (LogCapture logs = LogCapture.of(EcsLoggerUserContextTest.LOGGER)) {
            EcsLogger.info(EcsLoggerUserContextTest.LOGGER)
                .message("Settings saved")
                .eventAction(EcsLoggerUserContextTest.ACTION)
                .userContext("admin")
                .log();
            MatcherAssert.assertThat(
                "the record carries the user it names",
                logs.action(EcsLoggerUserContextTest.ACTION).get(0).get(EcsMdc.USER_NAME),
                new IsEqual<>("admin")
            );
        }
        MatcherAssert.assertThat(
            "nothing is left on the thread",
            ThreadContext.get(EcsMdc.USER_NAME), new IsNull<>()
        );
    }

    @Test
    void recordWithoutAUserKeepsTheUserOfTheThread() {
        ThreadContext.put(EcsMdc.USER_NAME, "request-user");
        try (LogCapture logs = LogCapture.of(EcsLoggerUserContextTest.LOGGER)) {
            EcsLogger.info(EcsLoggerUserContextTest.LOGGER)
                .message("Settings saved")
                .eventAction(EcsLoggerUserContextTest.ACTION)
                .userContext("")
                .log();
            MatcherAssert.assertThat(
                logs.action(EcsLoggerUserContextTest.ACTION).get(0).get(EcsMdc.USER_NAME),
                new IsEqual<>("request-user")
            );
        }
    }
}
