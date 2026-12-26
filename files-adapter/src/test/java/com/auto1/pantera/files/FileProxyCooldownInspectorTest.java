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
package com.auto1.pantera.files;

import com.auto1.pantera.cooldown.api.CooldownDependency;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.headers.Header;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The release date of a proxied file: a HEAD that fails, or that the
 * upstream answers with anything but a success or "not found" (404, 410),
 * is a failed lookup (cooldown cannot check the file); a HEAD answered
 * "not found" or without a date is "no date".
 *
 * @since 2.2.21
 */
final class FileProxyCooldownInspectorTest {

    @Test
    void failedHeadIsAFailedLookup() {
        Assertions.assertThrows(
            ExecutionException.class,
            () -> new FileProxyCooldownInspector(
                (line, headers, body) -> CompletableFuture.failedFuture(new IOException("reset")),
                new NoDates()
            ).releaseDate("/tools/cli.tar.gz", "latest").get()
        );
    }

    @Test
    void serverErrorIsAFailedLookup() {
        Assertions.assertThrows(
            ExecutionException.class,
            () -> FileProxyCooldownInspectorTest.inspector(
                ResponseBuilder.from(RsStatus.SERVICE_UNAVAILABLE).build().headers(),
                RsStatus.SERVICE_UNAVAILABLE
            ).releaseDate("/tools/cli.tar.gz", "latest").get()
        );
    }

    @ParameterizedTest
    @EnumSource(
        value = RsStatus.class,
        names = {
            "BAD_REQUEST", "UNAUTHORIZED", "FORBIDDEN", "METHOD_NOT_ALLOWED",
            "TOO_MANY_REQUESTS", "MOVED_PERMANENTLY", "MOVED_TEMPORARILY",
            "TEMPORARY_REDIRECT", "NOT_MODIFIED"
        }
    )
    void answerThatIsNotNotFoundIsAFailedLookup(final RsStatus status) {
        Assertions.assertThrows(
            ExecutionException.class,
            () -> FileProxyCooldownInspectorTest.inspector(Headers.EMPTY, status)
                .releaseDate("/tools/cli.tar.gz", "latest").get(),
            () -> "a " + status.code() + " is a failed lookup, not 'no date'"
        );
    }

    @ParameterizedTest
    @EnumSource(value = RsStatus.class, names = {"NOT_FOUND", "GONE"})
    void notFoundIsNoDate(final RsStatus status) throws Exception {
        MatcherAssert.assertThat(
            FileProxyCooldownInspectorTest.inspector(Headers.EMPTY, status)
                .releaseDate("/tools/cli.tar.gz", "latest").get(),
            new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void answerWithoutADateIsNoDate() throws Exception {
        MatcherAssert.assertThat(
            FileProxyCooldownInspectorTest.inspector(Headers.EMPTY, RsStatus.OK)
                .releaseDate("/tools/cli.tar.gz", "latest").get(),
            new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void lastModifiedIsTheDate() throws Exception {
        MatcherAssert.assertThat(
            FileProxyCooldownInspectorTest.inspector(
                Headers.from(new Header("Last-Modified", "Wed, 21 Oct 2015 07:28:00 GMT")),
                RsStatus.OK
            ).releaseDate("/tools/cli.tar.gz", "latest").get(),
            new IsEqual<>(Optional.of(Instant.parse("2015-10-21T07:28:00Z")))
        );
    }

    private static FileProxyCooldownInspector inspector(
        final Headers headers, final RsStatus status
    ) {
        final Slice remote = (line, rqh, body) -> CompletableFuture.completedFuture(
            ResponseBuilder.from(status).headers(headers).build()
        );
        return new FileProxyCooldownInspector(remote, new NoDates());
    }

    /**
     * Fallback without dates.
     */
    private static final class NoDates implements CooldownInspector {

        @Override
        public CompletableFuture<Optional<Instant>> releaseDate(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(Optional.empty());
        }

        @Override
        public CompletableFuture<List<CooldownDependency>> dependencies(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }
}
