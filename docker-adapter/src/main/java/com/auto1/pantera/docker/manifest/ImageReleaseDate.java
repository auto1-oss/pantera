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
import com.auto1.pantera.docker.Digest;
import com.auto1.pantera.docker.ManifestReference;
import com.auto1.pantera.docker.Repo;
import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Collection;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import javax.json.Json;
import javax.json.JsonException;
import javax.json.JsonObject;
import javax.json.JsonReader;
import javax.json.JsonString;
import javax.json.JsonValue;

/**
 * The release date of an image: the {@code created} time of its image
 * config. An image index (a multi-arch tag) has no config of its own: the
 * config of its first image is read, all images of one tag come from one
 * build.
 *
 * <p>"No date" and "cannot be read" differ. The future answers
 * {@code Optional.empty()} only when the image has no date: its config was
 * read and has no {@code created} time, or the index lists no image, or
 * lists an index in place of an image, which is not followed. It fails when
 * the date cannot be read: the manifest has no config, the upstream does not
 * hold the config or the first image of an index, the upstream fails, the
 * config is no JSON object, or its {@code created} is no time. Cooldown
 * cannot check an image whose date cannot be read; an image without a date
 * it allows.</p>
 *
 * @since 2.2.21
 */
public final class ImageReleaseDate {

    /**
     * Repository the config and the images of an index are read from.
     */
    private final Repo repo;

    /**
     * Ctor.
     *
     * @param repo Repository the config and the images of an index are read from
     */
    public ImageReleaseDate(final Repo repo) {
        this.repo = repo;
    }

    /**
     * Release date of the image of a manifest.
     *
     * @param manifest Image manifest or image index
     * @return Created time; empty when the image has no date; failed when it
     *  cannot be read
     */
    public CompletableFuture<Optional<Instant>> of(final Manifest manifest) {
        CompletableFuture<Optional<Instant>> res;
        try {
            if (manifest.isManifestList()) {
                res = this.ofIndex(manifest);
            } else {
                res = this.ofImage(manifest.config());
            }
        } catch (final RuntimeException ex) {
            res = CompletableFuture.failedFuture(
                new IllegalStateException(
                    "Release date of manifest " + manifest.digest().string()
                        + " cannot be read: " + ex.getMessage(),
                    ex
                )
            );
        }
        return res;
    }

    /**
     * Created time of an image config.
     *
     * @param config Image config bytes
     * @return Created time; empty when the config has none
     * @throws IllegalStateException When the config is no JSON object or its
     *  created time is no time
     */
    public static Optional<Instant> created(final byte[] config) {
        final JsonObject json;
        try (JsonReader reader = Json.createReader(new ByteArrayInputStream(config))) {
            json = reader.readObject();
        } catch (final JsonException | IllegalStateException ex) {
            throw new IllegalStateException("Image config is no JSON object", ex);
        }
        final JsonValue value = json.get("created");
        final Optional<Instant> res;
        if (value == null || value.getValueType() == JsonValue.ValueType.NULL) {
            res = Optional.empty();
        } else if (value instanceof JsonString text) {
            if (text.getString().isEmpty()) {
                res = Optional.empty();
            } else {
                try {
                    res = Optional.of(Instant.parse(text.getString()));
                } catch (final DateTimeParseException ex) {
                    throw new IllegalStateException(
                        "Image config created time is no time: " + text.getString(), ex
                    );
                }
            }
        } else {
            throw new IllegalStateException(
                "Image config created time is no string: " + value.getValueType()
            );
        }
        return res;
    }

    /**
     * Release date of an image index: that of its first image.
     *
     * @param index Image index
     * @return Created time
     */
    private CompletableFuture<Optional<Instant>> ofIndex(final Manifest index) {
        final Collection<Digest> children = index.manifestListChildren();
        final CompletableFuture<Optional<Instant>> res;
        if (children.isEmpty()) {
            res = CompletableFuture.completedFuture(Optional.empty());
        } else {
            final Digest first = children.iterator().next();
            res = this.repo.manifests().get(ManifestReference.from(first)).thenCompose(
                child -> {
                    final CompletableFuture<Optional<Instant>> date;
                    if (child.isEmpty()) {
                        date = CompletableFuture.failedFuture(
                            new IllegalStateException(
                                "Image " + first.string() + " of the index is not found"
                            )
                        );
                    } else if (child.get().isManifestList()) {
                        // Nested indexes are not defined by OCI; some
                        // registries emit them. Not followed.
                        date = CompletableFuture.completedFuture(Optional.empty());
                    } else {
                        date = this.of(child.get());
                    }
                    return date;
                }
            );
        }
        return res;
    }

    /**
     * Release date of an image: the created time of its config.
     *
     * @param config Digest of the image config
     * @return Created time
     */
    private CompletableFuture<Optional<Instant>> ofImage(final Digest config) {
        return this.repo.layers().get(config).thenCompose(
            blob -> {
                final CompletableFuture<Optional<Instant>> res;
                if (blob.isEmpty()) {
                    res = CompletableFuture.failedFuture(
                        new IllegalStateException(
                            "Image config " + config.string() + " is not found"
                        )
                    );
                } else {
                    res = blob.get().content()
                        .thenCompose(Content::asBytesFuture)
                        .thenApply(ImageReleaseDate::created);
                }
                return res;
            }
        );
    }
}
