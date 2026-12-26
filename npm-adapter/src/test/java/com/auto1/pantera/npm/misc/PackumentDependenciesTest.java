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
package com.auto1.pantera.npm.misc;

import com.auto1.pantera.asto.Content;
import io.reactivex.Flowable;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * Test for {@link PackumentDependencies}.
 *
 * @since 2.2.21
 */
final class PackumentDependenciesTest {

    @Test
    void namesWhatOneVersionDependsOn() {
        MatcherAssert.assertThat(
            PackumentDependenciesTest.names(
                "{\"name\":\"a\",\"dist-tags\":{\"latest\":\"2.0.0\"},\"versions\":{"
                    + "\"1.0.0\":{\"dependencies\":{\"old\":\"^1\"}},"
                    + "\"2.0.0\":{\"dependencies\":{\"b\":\"^1.0.0\",\"@s/c\":\"~2\"},"
                    + "\"optionalDependencies\":{\"d\":\"*\"},"
                    + "\"peerDependencies\":{\"e\":\">=1 <3\"}}}}",
                "2.0.0"
            ),
            new IsEqual<>(Set.of("b", "@s/c", "d", "e"))
        );
    }

    @Test
    void keepsTheRangeOfEachDependency() {
        MatcherAssert.assertThat(
            new PackumentDependencies(
                new Content.From(
                    (
                        "{\"versions\":{\"1.0.0\":{\"dependencies\":{\"b\":\"^1.0.0\","
                            + "\"alias\":\"npm:real@~2.1\",\"bare\":\"npm:plain\",\"any\":\"\"},"
                            + "\"peerDependencies\":{\"b\":\"^9\"}}}}"
                    ).getBytes(StandardCharsets.UTF_8)
                ),
                "1.0.0"
            ).ranges().join(),
            new IsEqual<>(Map.of("b", "^1.0.0", "real", "~2.1", "plain", "*", "any", "*"))
        );
    }

    @Test
    void followsAnAliasToThePackageItInstalls() {
        MatcherAssert.assertThat(
            PackumentDependenciesTest.names(
                "{\"versions\":{\"1.0.0\":{\"dependencies\":{"
                    + "\"string-width-cjs\":\"npm:string-width@^4.2.0\","
                    + "\"scoped\":\"npm:@s/real@1\",\"bare\":\"npm:plain\"}}}}",
                "1.0.0"
            ),
            new IsEqual<>(Set.of("string-width", "@s/real", "plain"))
        );
    }

    @Test
    void leavesOutWhatTheRegistryDoesNotServe() {
        MatcherAssert.assertThat(
            PackumentDependenciesTest.names(
                "{\"versions\":{\"1.0.0\":{\"dependencies\":{"
                    + "\"f\":\"file:../f\",\"g\":\"git+https://example.org/g.git\","
                    + "\"h\":\"github:user/h\",\"i\":\"user/i\",\"j\":\"https://example.org/j.tgz\","
                    + "\"k\":\"link:../k\",\"l\":\"workspace:*\",\"bundled\":\"^1\",\"kept\":\"^1\"},"
                    + "\"bundleDependencies\":[\"bundled\"],"
                    + "\"peerDependencies\":{\"optional-peer\":\"^1\",\"peer\":\"^1\"},"
                    + "\"peerDependenciesMeta\":{\"optional-peer\":{\"optional\":true},"
                    + "\"peer\":{\"optional\":false}}}}}",
                "1.0.0"
            ),
            new IsEqual<>(Set.of("kept", "peer"))
        );
    }

    @Test
    void leavesOutWhatIsNotAPackageName() {
        MatcherAssert.assertThat(
            PackumentDependenciesTest.names(
                "{\"versions\":{\"1.0.0\":{\"dependencies\":{"
                    + "\"../up\":\"^1\",\".hidden\":\"^1\",\"_under\":\"^1\",\"a b\":\"^1\","
                    + "\"@/empty-scope\":\"^1\",\"@s/\":\"^1\",\"a/b\":\"^1\","
                    + "\"" + "x".repeat(215) + "\":\"^1\","
                    + "\"JSONStream\":\"^1\",\"lodash.get\":\"^4\",\"@types/node\":\"*\"}}}}",
                "1.0.0"
            ),
            new IsEqual<>(Set.of("JSONStream", "lodash.get", "@types/node"))
        );
    }

    @Test
    void namesNothingForAVersionTheDocumentDoesNotList() {
        MatcherAssert.assertThat(
            PackumentDependenciesTest.names(
                "{\"versions\":{\"1.0.0\":{\"dependencies\":{\"b\":\"^1\"}}}}", "9.9.9"
            ),
            new IsEqual<>(Set.of())
        );
    }

    @Test
    void namesAtMostTheLimit() {
        final String deps = IntStream.range(0, PackumentDependencies.LIMIT + 50)
            .mapToObj(idx -> "\"dep" + idx + "\":\"^1\"")
            .collect(Collectors.joining(","));
        MatcherAssert.assertThat(
            PackumentDependenciesTest.names(
                "{\"versions\":{\"1.0.0\":{\"dependencies\":{" + deps + "}}}}", "1.0.0"
            ).size(),
            new IsEqual<>(PackumentDependencies.LIMIT)
        );
    }

    @Test
    void readsADocumentSplitAcrossChunks() {
        final byte[] doc = (
            "{\"name\":\"a\",\"readme\":\"" + "r".repeat(70_000) + "\",\"versions\":{"
                + "\"1.0.0\":{\"dependencies\":{\"b\":\"^1\"}},"
                + "\"2.0.0\":{\"dependencies\":{\"c\":\"^1\"}}}}"
        ).getBytes(StandardCharsets.UTF_8);
        final Content chunked = new Content.From(
            Flowable.range(0, doc.length / 7 + 1)
                .filter(idx -> idx * 7 < doc.length)
                .map(idx -> ByteBuffer.wrap(doc, idx * 7, Math.min(7, doc.length - idx * 7)))
        );
        MatcherAssert.assertThat(
            new PackumentDependencies(chunked, "2.0.0").ranges().join().keySet(),
            new IsEqual<>(Set.of("c"))
        );
    }

    private static Set<String> names(final String doc, final String version) {
        return new PackumentDependencies(
            new Content.From(doc.getBytes(StandardCharsets.UTF_8)), version
        ).ranges().join().keySet();
    }
}
