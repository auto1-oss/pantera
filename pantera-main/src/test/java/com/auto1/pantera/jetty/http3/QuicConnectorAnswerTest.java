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
package com.auto1.pantera.jetty.http3;

import com.auto1.pantera.LogCapture;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;

/**
 * {@link QuicConnector} sends for every connection that received packets once the
 * socket has none left to read, then asks for more packets, whatever one send does.
 *
 * @since 2.2.21
 */
final class QuicConnectorAnswerTest {

    @Test
    void sendsForEverySessionThenAsksForMore() {
        final Set<String> fed = new LinkedHashSet<>(List.of("a", "b"));
        final List<String> sent = new ArrayList<>();
        final AtomicBoolean more = new AtomicBoolean();
        QuicConnector.answer(fed, sent::add, () -> more.set(true));
        MatcherAssert.assertThat(sent, Matchers.contains("a", "b"));
        MatcherAssert.assertThat("sessions forgotten", fed, Matchers.empty());
        MatcherAssert.assertThat("asked for more packets", more.get(), Matchers.is(true));
    }

    @Test
    void aFailedSendIsLoggedAndTheOthersAndTheReadGoOn() {
        final Set<String> fed = new LinkedHashSet<>(List.of("a", "broken", "c"));
        final List<String> sent = new ArrayList<>();
        final AtomicBoolean more = new AtomicBoolean();
        try (LogCapture logs = LogCapture.of(Http3Exchange.LOGGER)) {
            QuicConnector.answer(
                fed,
                session -> {
                    if ("broken".equals(session)) {
                        throw new IllegalStateException("quiche_conn_send failed");
                    }
                    sent.add(session);
                },
                () -> more.set(true)
            );
            final List<Map<String, Object>> warns = logs.action("http3_send");
            MatcherAssert.assertThat("one WARN", warns, Matchers.hasSize(1));
            MatcherAssert.assertThat(
                warns.get(0).get("error.message"), Matchers.equalTo("quiche_conn_send failed")
            );
        }
        MatcherAssert.assertThat(sent, Matchers.contains("a", "c"));
        MatcherAssert.assertThat("sessions forgotten", fed, Matchers.empty());
        MatcherAssert.assertThat("asked for more packets", more.get(), Matchers.is(true));
    }
}
