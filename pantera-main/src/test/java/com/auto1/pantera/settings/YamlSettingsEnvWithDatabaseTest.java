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
package com.auto1.pantera.settings;

import com.amihaiemil.eoyaml.Yaml;
import com.amihaiemil.eoyaml.YamlMapping;
import com.auto1.pantera.LogCapture;
import com.auto1.pantera.auth.failedlogins.FailedLogins;
import com.auto1.pantera.auth.failedlogins.InMemoryFailedLoginStore;
import com.auto1.pantera.http.auth.Authentication;
import com.auto1.pantera.settings.policy.FailedLoginsConfig;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.sql.DataSource;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * With a database the {@code env} credentials provider is not used, and
 * Pantera says so once at start.
 *
 * @since 2.2.21
 */
final class YamlSettingsEnvWithDatabaseTest {

    @Test
    void envIsIgnoredOnlyWithADatabase() {
        final DataSource database = (DataSource) Proxy.newProxyInstance(
            DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class},
            (proxy, method, args) -> null
        );
        MatcherAssert.assertThat(
            "ignored with a database", YamlSettings.envIgnored("env", database),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "used without one", YamlSettings.envIgnored("env", null), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "other providers are not touched", YamlSettings.envIgnored("keycloak", database),
            new IsEqual<>(false)
        );
    }

    @Test
    void warnsOnceAtStartWhenEnvIsListedWithADatabase() throws Exception {
        final DataSource database = (DataSource) Proxy.newProxyInstance(
            DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class},
            (proxy, method, args) -> null
        );
        final YamlMapping meta = Yaml.createYamlInput(
            String.join(
                "\n", "credentials:", "  - type: env", "  - type: env", "  - type: local"
            )
        ).readYamlMapping();
        try (LogCapture logs = LogCapture.of("com.auto1.pantera.settings")) {
            final Authentication chain = YamlSettings.withProviders(
                (name, pass) -> Optional.empty(), meta, database, null,
                new FailedLogins(
                    new InMemoryFailedLoginStore(),
                    () -> new FailedLoginsConfig(0, 1, 60, 3, 0, 0, false)
                )
            );
            MatcherAssert.assertThat(
                "the chain is built", chain != null, new IsEqual<>(true)
            );
            final List<Map<String, Object>> seen = logs.action("auth_init");
            MatcherAssert.assertThat("one record", seen.size(), new IsEqual<>(1));
            MatcherAssert.assertThat(
                "with its reason", seen.get(0).get("event.reason"),
                new IsEqual<>("env_ignored_with_database")
            );
        }
    }
}
