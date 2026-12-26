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
package com.auto1.pantera;

import com.amihaiemil.eoyaml.Yaml;
import com.amihaiemil.eoyaml.YamlSequence;
import com.auto1.pantera.test.vertxmain.TestVertxMain;
import com.auto1.pantera.test.vertxmain.TestVertxMainBuilder;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Once the main port listens, a failure of the start that is not a port does
 * not stop Pantera: it logs an ERROR and keeps serving, as it did before the
 * start waited for its ports. A crontab that does not load stands for them.
 *
 * @since 2.2.21
 */
@Timeout(180)
final class VertxMainAfterMainPortTest {

    @TempDir
    private Path temp;

    @Test
    void aCrontabThatDoesNotLoadLeavesTheServerServing() throws Exception {
        final int main = TestVertxMainBuilder.freePort();
        try (LogCapture capture = LogCapture.of("com.auto1.pantera");
            TestVertxMain server = new TestVertxMainBuilder(this.temp)
                .withCrontab(VertxMainAfterMainPortTest.broken())
                .build(main, TestVertxMainBuilder.freePort())) {
            final List<Map<String, Object>> errors = capture.action("server_start").stream()
                .filter(event -> "ERROR".equals(event.get("log.level")))
                .collect(Collectors.toList());
            MatcherAssert.assertThat(
                "one ERROR record says the start did not complete", errors.size(), new IsEqual<>(1)
            );
            MatcherAssert.assertThat(
                "and that Pantera keeps serving",
                String.valueOf(errors.get(0).get("message")),
                Matchers.containsString("keeps serving")
            );
            final HttpResponse<String> version = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10)).build()
                .send(
                    HttpRequest.newBuilder(
                        URI.create(String.format("http://127.0.0.1:%d/.version", server.port()))
                    ).timeout(Duration.ofSeconds(30)).GET().build(),
                    HttpResponse.BodyHandlers.ofString()
                );
            MatcherAssert.assertThat(
                "the main port serves", version.statusCode(), new IsEqual<>(200)
            );
        }
    }

    /**
     * A crontab whose entry is not a mapping: its load fails.
     * @return Crontab
     */
    static YamlSequence broken() {
        return Yaml.createYamlSequenceBuilder().add("not-a-crontab-entry").build();
    }
}
