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
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * Test for {@link CooldownPolicyChange}.
 * @since 2.2.18
 */
final class CooldownPolicyChangeTest {

    @Test
    void namesAGlobalWindowChange() {
        MatcherAssert.assertThat(
            new CooldownPolicyChange(
                CooldownPolicyChangeTest.global("7d"), CooldownPolicyChangeTest.global("14d")
            ).summary(),
            new IsEqual<>("minimum_allowed_age: 7d -> 14d")
        );
    }

    @Test
    void namesARepositoryOverrideThatWasAdded() {
        MatcherAssert.assertThat(
            new CooldownPolicyChange(
                CooldownPolicyChangeTest.global("7d"),
                CooldownPolicyChangeTest.global("7d").put(
                    "repo_names",
                    new JsonObject().put(
                        "docker_mirror",
                        new JsonObject().put("enabled", false).put("minimum_allowed_age", "7d")
                    )
                )
            ).summary(),
            new IsEqual<>(
                "repo_names.docker_mirror.enabled: (unset) -> false;"
                    + " repo_names.docker_mirror.minimum_allowed_age: (unset) -> 7d"
            )
        );
    }

    @Test
    void namesARepositoryOverrideThatWasRemoved() {
        MatcherAssert.assertThat(
            new CooldownPolicyChange(
                CooldownPolicyChangeTest.global("7d").put(
                    "repo_names",
                    new JsonObject().put("docker_mirror", new JsonObject().put("enabled", false))
                ),
                CooldownPolicyChangeTest.global("7d")
            ).summary(),
            new IsEqual<>("repo_names.docker_mirror.enabled: false -> (unset)")
        );
    }

    @Test
    void namesEveryLevelThatChangedInAStableOrder() {
        MatcherAssert.assertThat(
            new CooldownPolicyChange(
                CooldownPolicyChangeTest.global("7d").put(
                    "repo_types",
                    new JsonObject().put(
                        "npm-proxy",
                        new JsonObject().put("enabled", true).put("minimum_allowed_age", "7d")
                    )
                ),
                CooldownPolicyChangeTest.global("7d").put("enabled", false).put(
                    "repo_types",
                    new JsonObject().put(
                        "npm-proxy",
                        new JsonObject().put("enabled", true).put("minimum_allowed_age", "30d")
                    )
                )
            ).summary(),
            new IsEqual<>(
                "enabled: true -> false;"
                    + " repo_types.npm-proxy.minimum_allowed_age: 7d -> 30d"
            )
        );
    }

    @Test
    void saysSoWhenNothingChanged() {
        MatcherAssert.assertThat(
            new CooldownPolicyChange(
                CooldownPolicyChangeTest.global("7d"), CooldownPolicyChangeTest.global("7d")
            ).summary(),
            new IsEqual<>("no setting changed")
        );
    }

    /**
     * Settings with cooldown on and a global window.
     *
     * @param age Global minimum allowed age
     * @return Settings as the config endpoint shows them
     */
    private static JsonObject global(final String age) {
        return new JsonObject()
            .put("enabled", true)
            .put("minimum_allowed_age", age)
            .put("repo_types", new JsonObject());
    }
}
