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
package com.auto1.pantera.composer;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.misc.Jsonp;

import javax.json.JsonObject;
import javax.json.JsonObjectBuilder;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * PHP Composer packages registry built from JSON.
 *
 * @since 0.1
 */
public final class JsonPackages implements Packages {

    /**
     * Root attribute value for packages registry in JSON.
     */
    private static final String ATTRIBUTE = "packages";

    /**
     * Packages registry content.
     */
    private final Content source;

    /**
     * Ctor.
     */
    public JsonPackages() {
        this(
            toContent(
                Jsonp.PROVIDER.createObjectBuilder()
                    .add(JsonPackages.ATTRIBUTE, Jsonp.PROVIDER.createObjectBuilder())
                    .build()
            )
        );
    }

    /**
     * Ctor.
     *
     * @param source Packages registry content.
     */
    public JsonPackages(final Content source) {
        this.source = source;
    }

    @Override
    public CompletionStage<Packages> add(final Package pack, final Optional<String> vers) {
        return this.source.asJsonObjectFuture()
            .thenCompose(
                json -> {
                    if (json.isNull(JsonPackages.ATTRIBUTE)) {
                        throw new IllegalStateException("Bad content, no 'packages' object found");
                    }
                    final JsonObject pkgs = json.getJsonObject(JsonPackages.ATTRIBUTE);
                    return pack.name()
                        .thenApply(Name::string)
                        .thenCompose(
                            pname -> {
                                final JsonObjectBuilder builder;
                                if (pkgs.isEmpty() || !pkgs.containsKey(pname) || pkgs.isNull(pname)) {
                                    builder = Jsonp.PROVIDER.createObjectBuilder();
                                } else {
                                    builder = Jsonp.PROVIDER.createObjectBuilder(pkgs.getJsonObject(pname));
                                }
                                return pack.version(vers).thenCombine(
                                    pack.json(),
                                    (vrsn, pkg) -> {
                                        if (vrsn.isEmpty()) {
                                            throw new IllegalStateException(String.format("Failed to add package `%s` to packages.json because version is absent", pname));
                                        }
                                        final JsonObject foradd;
                                        if (pkg.containsKey(JsonPackage.VRSN)) {
                                            foradd = pkg;
                                        } else {
                                            foradd = Jsonp.PROVIDER.createObjectBuilder(pkg)
                                                .add(JsonPackage.VRSN, vrsn.get())
                                                .build();
                                        }
                                        return builder.add(vrsn.get(), foradd);
                                    }
                                ).thenApply(
                                    bldr -> new JsonPackages(
                                        toContent(
                                            Jsonp.PROVIDER.createObjectBuilder(json)
                                                .add(
                                                    JsonPackages.ATTRIBUTE,
                                                    Jsonp.PROVIDER.createObjectBuilder(pkgs).add(pname, bldr)
                                                ).build()
                                        )
                                    )
                                );
                            }
                        );
                }
            );
    }

    @Override
    public CompletionStage<Void> save(final Storage storage, final Key key) {
        return this.content()
            .thenCompose(content -> storage.save(key, content));
    }

    @Override
    public CompletionStage<Content> content() {
        return CompletableFuture.completedFuture(this.source);
    }

    /**
     * Serializes JSON object into content.
     *
     * @param json JSON object.
     * @return Serialized JSON object.
     */
    private static Content toContent(final JsonObject json) {
        return new Content.From(json.toString().getBytes(StandardCharsets.UTF_8));
    }
}
