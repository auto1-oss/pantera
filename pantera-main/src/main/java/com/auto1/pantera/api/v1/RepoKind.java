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
package com.auto1.pantera.api.v1;

import javax.json.JsonObject;
import javax.json.JsonValue;

/**
 * Logical repository kind. One rule for the repository API, the bulk policy
 * and the load of a config, so they cannot disagree: a type ending in
 * {@code -group} is a group; a type ending in {@code -proxy}, or any type
 * with remotes, is a proxy; the rest is hosted.
 *
 * @since 2.2.21
 */
public enum RepoKind {
    /**
     * Neither a proxy nor a group.
     */
    HOSTED,
    /**
     * Pulls from remotes.
     */
    PROXY,
    /**
     * Reads through members.
     */
    GROUP;

    /**
     * Kind of a repository config's {@code repo} section.
     * @param repo The {@code repo} subobject
     * @return Logical kind
     */
    static RepoKind of(final JsonObject repo) {
        return RepoKind.of(
            repo.getString("type", ""),
            repo.containsKey("remotes")
                && repo.get("remotes").getValueType() == JsonValue.ValueType.ARRAY
                && !repo.getJsonArray("remotes").isEmpty()
        );
    }

    /**
     * Kind from the two facts the rule reads.
     * @param type Repository type
     * @param remotes Whether the config lists at least one remote
     * @return Logical kind
     */
    public static RepoKind of(final String type, final boolean remotes) {
        final RepoKind kind;
        if (type.endsWith("-group")) {
            kind = RepoKind.GROUP;
        } else if (type.endsWith("-proxy") || remotes) {
            kind = RepoKind.PROXY;
        } else {
            kind = RepoKind.HOSTED;
        }
        return kind;
    }
}
