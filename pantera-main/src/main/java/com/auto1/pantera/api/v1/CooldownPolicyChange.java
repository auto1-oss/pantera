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

import io.vertx.core.json.JsonObject;
import java.util.Map;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.TreeMap;

/**
 * What a save of the cooldown settings changed: every setting whose value
 * differs, named by its path in the settings document
 * ({@code repo_names.<repository>.enabled}), so the record of a save says
 * at which level, and for which repository or type, the policy changed.
 *
 * @since 2.2.18
 */
final class CooldownPolicyChange {

    /**
     * Settings before the save.
     */
    private final JsonObject before;

    /**
     * Settings after the save.
     */
    private final JsonObject after;

    /**
     * Ctor.
     *
     * @param before Settings before the save, as the config endpoint shows them
     * @param after Settings after the save
     */
    CooldownPolicyChange(final JsonObject before, final JsonObject after) {
        this.before = before;
        this.after = after;
    }

    /**
     * The settings that differ, in the order of their paths.
     *
     * @return One {@code path: before -> after} per changed setting, joined
     *  by semicolons; a fixed text when no setting changed
     */
    String summary() {
        final Map<String, String> was = new TreeMap<>();
        final Map<String, String> now = new TreeMap<>();
        CooldownPolicyChange.flatten("", this.before, was);
        CooldownPolicyChange.flatten("", this.after, now);
        final Map<String, String> paths = new TreeMap<>(was);
        paths.putAll(now);
        final StringJoiner changes = new StringJoiner("; ");
        for (final String path : paths.keySet()) {
            final String old = was.get(path);
            final String fresh = now.get(path);
            if (!Objects.equals(old, fresh)) {
                changes.add(
                    String.format(
                        "%s: %s -> %s", path,
                        CooldownPolicyChange.shown(old), CooldownPolicyChange.shown(fresh)
                    )
                );
            }
        }
        changes.setEmptyValue("no setting changed");
        return changes.toString();
    }

    /**
     * Collect the values of a settings document by their path.
     *
     * @param prefix Path of the document, with a trailing dot unless empty
     * @param doc Document
     * @param into Values by path
     */
    private static void flatten(
        final String prefix, final JsonObject doc, final Map<String, String> into
    ) {
        for (final String name : doc.fieldNames()) {
            final Object value = doc.getValue(name);
            if (value instanceof JsonObject nested) {
                CooldownPolicyChange.flatten(prefix + name + '.', nested, into);
            } else if (value != null) {
                into.put(prefix + name, String.valueOf(value));
            }
        }
    }

    /**
     * A value as the summary shows it.
     *
     * @param value Value, null when the setting is not set
     * @return Text
     */
    private static String shown(final String value) {
        return value == null ? "(unset)" : value;
    }
}
