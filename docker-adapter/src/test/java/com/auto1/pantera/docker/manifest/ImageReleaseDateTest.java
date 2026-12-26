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
package com.auto1.pantera.docker.manifest;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.docker.Blob;
import com.auto1.pantera.docker.Digest;
import com.auto1.pantera.docker.Layers;
import com.auto1.pantera.docker.ManifestReference;
import com.auto1.pantera.docker.Manifests;
import com.auto1.pantera.docker.Repo;
import com.auto1.pantera.docker.Tags;
import com.auto1.pantera.docker.asto.BlobSource;
import com.auto1.pantera.docker.asto.Uploads;
import com.auto1.pantera.docker.misc.Pagination;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * The release date of an image is "no date" only when the image has none;
 * a date that cannot be read fails.
 *
 * @since 2.2.21
 */
final class ImageReleaseDateTest {

    /**
     * Media type of an image manifest.
     */
    private static final String IMAGE = "application/vnd.docker.distribution.manifest.v2+json";

    /**
     * Media type of an image index.
     */
    private static final String INDEX = "application/vnd.oci.image.index.v1+json";

    /**
     * Release date.
     */
    private static final Instant CREATED = Instant.parse("2020-02-03T04:05:06Z");

    @Test
    void readsTheCreatedTimeOfTheConfig() {
        final Upstream upstream = new Upstream();
        MatcherAssert.assertThat(
            new ImageReleaseDate(upstream).of(
                upstream.image("{\"created\":\"2020-02-03T04:05:06Z\"}")
            ).join(),
            new IsEqual<>(Optional.of(ImageReleaseDateTest.CREATED))
        );
    }

    @Test
    void configWithoutACreatedTimeHasNoDate() {
        for (final String config : new String[] {
            "{\"architecture\":\"amd64\"}", "{\"created\":null}", "{\"created\":\"\"}",
        }) {
            final Upstream upstream = new Upstream();
            MatcherAssert.assertThat(
                config,
                new ImageReleaseDate(upstream).of(upstream.image(config)).join(),
                new IsEqual<>(Optional.empty())
            );
        }
    }

    @Test
    void configThatCannotBeReadFails() {
        for (final String config : new String[] {
            "not json", "[\"created\"]", "{\"created\":\"yesterday\"}",
            "{\"created\":1580702706}",
        }) {
            final Upstream upstream = new Upstream();
            final CompletableFuture<Optional<Instant>> date =
                new ImageReleaseDate(upstream).of(upstream.image(config));
            Assertions.assertThrows(CompletionException.class, date::join, config);
        }
    }

    @Test
    void configNotHeldFails() {
        final Upstream upstream = new Upstream();
        final Manifest image = upstream.image("{\"created\":\"2020-02-03T04:05:06Z\"}");
        upstream.blobs.clear();
        Assertions.assertThrows(
            CompletionException.class, () -> new ImageReleaseDate(upstream).of(image).join()
        );
    }

    @Test
    void upstreamThatFailsFails() {
        final Upstream upstream = new Upstream();
        final Manifest image = upstream.image("{\"created\":\"2020-02-03T04:05:06Z\"}");
        upstream.failing = true;
        Assertions.assertThrows(
            CompletionException.class, () -> new ImageReleaseDate(upstream).of(image).join()
        );
    }

    @Test
    void manifestWithoutAConfigFailsWithoutThrowing() {
        final byte[] doc = "{\"schemaVersion\":1,\"name\":\"busybox\",\"fsLayers\":[]}"
            .getBytes(StandardCharsets.UTF_8);
        final CompletableFuture<Optional<Instant>> date = new ImageReleaseDate(new Upstream())
            .of(new Manifest(new Digest.Sha256(doc), doc));
        Assertions.assertThrows(CompletionException.class, date::join);
    }

    @Test
    void indexHasTheDateOfItsFirstImage() {
        final Upstream upstream = new Upstream();
        final Manifest image = upstream.image("{\"created\":\"2020-02-03T04:05:06Z\"}");
        MatcherAssert.assertThat(
            new ImageReleaseDate(upstream).of(upstream.index(image.digest())).join(),
            new IsEqual<>(Optional.of(ImageReleaseDateTest.CREATED))
        );
    }

    @Test
    void indexWhoseFirstImageIsNotHeldFails() {
        final Upstream upstream = new Upstream();
        final Manifest index = upstream.index(new Digest.Sha256("absent"));
        Assertions.assertThrows(
            CompletionException.class, () -> new ImageReleaseDate(upstream).of(index).join()
        );
    }

    @Test
    void indexWithoutImagesOrOfAnIndexHasNoDate() {
        final Upstream upstream = new Upstream();
        final byte[] empty = String.join(
            "", "{\"schemaVersion\":2,\"mediaType\":\"", ImageReleaseDateTest.INDEX,
            "\",\"manifests\":[]}"
        ).getBytes(StandardCharsets.UTF_8);
        MatcherAssert.assertThat(
            "no image",
            new ImageReleaseDate(upstream).of(new Manifest(new Digest.Sha256(empty), empty))
                .join(),
            new IsEqual<>(Optional.empty())
        );
        final Manifest inner = upstream.index(
            upstream.image("{\"created\":\"2020-02-03T04:05:06Z\"}").digest()
        );
        MatcherAssert.assertThat(
            "an index of an index is not followed",
            new ImageReleaseDate(upstream).of(upstream.index(inner.digest())).join(),
            new IsEqual<>(Optional.empty())
        );
    }

    /**
     * Upstream holding manifests and blobs by digest.
     *
     * @since 2.2.21
     */
    private static final class Upstream implements Repo, Layers, Manifests {

        /**
         * Blobs by digest.
         */
        private final Map<String, byte[]> blobs = new ConcurrentHashMap<>();

        /**
         * Manifests by digest.
         */
        private final Map<String, Manifest> docs = new ConcurrentHashMap<>();

        /**
         * Whether every request fails.
         */
        private volatile boolean failing;

        /**
         * Hold an image of a config.
         *
         * @param config Image config
         * @return Image manifest
         */
        Manifest image(final String config) {
            final byte[] bytes = config.getBytes(StandardCharsets.UTF_8);
            final Digest digest = new Digest.Sha256(bytes);
            this.blobs.put(digest.string(), bytes);
            return this.hold(
                String.join(
                    "", "{\"schemaVersion\":2,\"mediaType\":\"", ImageReleaseDateTest.IMAGE,
                    "\",\"config\":{\"digest\":\"", digest.string(), "\"},\"layers\":[]}"
                )
            );
        }

        /**
         * Hold an index of one manifest.
         *
         * @param child Digest of the manifest
         * @return Image index
         */
        Manifest index(final Digest child) {
            return this.hold(
                String.join(
                    "", "{\"schemaVersion\":2,\"mediaType\":\"", ImageReleaseDateTest.INDEX,
                    "\",\"manifests\":[{\"digest\":\"", child.string(), "\"}]}"
                )
            );
        }

        @Override
        public Layers layers() {
            return this;
        }

        @Override
        public Manifests manifests() {
            return this;
        }

        @Override
        public Uploads uploads() {
            throw new UnsupportedOperationException();
        }

        @Override
        public CompletableFuture<Optional<Blob>> get(final Digest digest) {
            final CompletableFuture<Optional<Blob>> res;
            if (this.failing) {
                res = CompletableFuture.failedFuture(new IllegalStateException("upstream 500"));
            } else {
                res = CompletableFuture.completedFuture(
                    Optional.ofNullable(this.blobs.get(digest.string())).map(
                        bytes -> new Blob() {
                            @Override
                            public Digest digest() {
                                return digest;
                            }

                            @Override
                            public CompletableFuture<Long> size() {
                                return CompletableFuture.completedFuture((long) bytes.length);
                            }

                            @Override
                            public CompletableFuture<Content> content() {
                                return CompletableFuture.completedFuture(new Content.From(bytes));
                            }
                        }
                    )
                );
            }
            return res;
        }

        @Override
        public CompletableFuture<Optional<Manifest>> get(final ManifestReference ref) {
            return CompletableFuture.completedFuture(
                Optional.ofNullable(this.docs.get(ref.digest()))
            );
        }

        @Override
        public CompletableFuture<Digest> put(final BlobSource source) {
            throw new UnsupportedOperationException();
        }

        @Override
        public CompletableFuture<Void> mount(final Blob blob) {
            throw new UnsupportedOperationException();
        }

        @Override
        public CompletableFuture<Void> delete(final Digest digest) {
            throw new UnsupportedOperationException();
        }

        @Override
        public CompletableFuture<Manifest> put(final ManifestReference ref, final Content content) {
            throw new UnsupportedOperationException();
        }

        @Override
        public CompletableFuture<Tags> tags(final Pagination pagination) {
            throw new UnsupportedOperationException();
        }

        @Override
        public CompletableFuture<Collection<String>> delete(final ManifestReference ref) {
            throw new UnsupportedOperationException();
        }

        /**
         * Hold a manifest under its digest.
         *
         * @param json Manifest
         * @return Manifest
         */
        private Manifest hold(final String json) {
            final byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            final Manifest doc = new Manifest(new Digest.Sha256(bytes), bytes);
            this.docs.put(doc.digest().string(), doc);
            return doc;
        }
    }
}
