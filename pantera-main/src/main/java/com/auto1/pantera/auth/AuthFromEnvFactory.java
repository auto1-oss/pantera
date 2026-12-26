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
package com.auto1.pantera.auth;

import com.amihaiemil.eoyaml.YamlMapping;
import com.amihaiemil.eoyaml.YamlNode;
import com.amihaiemil.eoyaml.YamlSequence;
import com.auto1.pantera.http.auth.PanteraAuthFactory;
import com.auto1.pantera.http.auth.AuthFactory;
import com.auto1.pantera.http.auth.Authentication;
import com.auto1.pantera.http.auth.DomainFilteredAuth;
import java.util.ArrayList;
import java.util.List;

/**
 * Factory for auth from environment.
 * @since 0.30
 */
@PanteraAuthFactory("env")
public final class AuthFromEnvFactory implements AuthFactory {

    @Override
    public Authentication getAuthentication(final YamlMapping yaml) {
        return this.getAuthentication(yaml, System.getenv());
    }

    /**
     * Construct auth instance over given environment.
     * @param yaml Yaml configuration
     * @param env Environment
     * @return Instance of {@link Authentication}
     */
    public Authentication getAuthentication(final YamlMapping yaml,
        final java.util.Map<String, String> env) {
        final Authentication auth = new AuthFromEnv(env);
        final List<String> domains = parseUserDomains(yaml, "env");
        if (domains.isEmpty()) {
            return auth;
        }
        return new DomainFilteredAuth(auth, domains, "env");
    }

    /**
     * Parse user-domains from config for the specified type.
     * @param cfg Full config YAML
     * @param type Auth type to find
     * @return List of domain patterns (empty if not configured)
     */
    private static List<String> parseUserDomains(final YamlMapping cfg, final String type) {
        final List<String> result = new ArrayList<>();
        final YamlSequence creds = cfg.yamlSequence("credentials");
        if (creds == null) {
            return result;
        }
        for (final YamlNode node : creds.values()) {
            final YamlMapping mapping = node.asMapping();
            if (type.equals(mapping.string("type"))) {
                final YamlSequence domains = mapping.yamlSequence("user-domains");
                if (domains != null) {
                    for (final YamlNode domainNode : domains.values()) {
                        final String domain = domainNode.asScalar().value();
                        if (domain != null && !domain.isEmpty()) {
                            result.add(domain);
                        }
                    }
                }
                break;
            }
        }
        return result;
    }
}
