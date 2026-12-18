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
package com.auto1.pantera.adapters.terraform;

import com.amihaiemil.eoyaml.Scalar;
import com.amihaiemil.eoyaml.YamlMapping;
import com.amihaiemil.eoyaml.YamlNode;
import com.amihaiemil.eoyaml.YamlSequence;
import com.auto1.pantera.adapters.ReadOnlyProxySlice;
import com.auto1.pantera.asto.Content;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.client.ClientSlices;
import com.auto1.pantera.http.client.HttpClientSettings;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.scheduling.ArtifactEvent;
import com.auto1.pantera.security.pgp.ScopedKeyrings;
import com.auto1.pantera.settings.repo.RepoConfig;
import com.auto1.pantera.terraform.InMemoryShasumPins;
import com.auto1.pantera.terraform.ShasumPins;
import com.auto1.pantera.terraform.TerraformProxySlice;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Terraform and OpenTofu proxy adapter: one remote registry per repository.
 * The repository may set {@code download_hosts}, the hosts a download may be
 * fetched from; the default list applies otherwise.
 *
 * @since 2.2.21
 */
public final class TerraformProxy implements Slice {

    /**
     * Key of the hosts a download may be fetched from.
     */
    static final String DOWNLOAD_HOSTS = "download_hosts";

    /**
     * A bare host name, lower-case.
     */
    private static final Pattern HOST =
        Pattern.compile("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*");

    /**
     * Underlying slice.
     */
    private final Slice slice;

    /**
     * Ctor.
     *
     * @param client HTTP client
     * @param cfg Repository configuration
     * @param events Artifact events queue
     * @param cooldown Cooldown service
     * @param pins Pins of the package sums
     * @param window Cooldown window in force for the repository, zero when
     *  cooldown is off
     * @param timeout Proxy timeout: how long a request waits for the head of
     *  its answer
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    public TerraformProxy(
        final ClientSlices client, final RepoConfig cfg,
        final Optional<Queue<ArtifactEvent>> events, final CooldownService cooldown,
        final ShasumPins pins, final Supplier<Duration> window, final Duration timeout
    ) {
        if (cfg.remotes().size() != 1) {
            throw new IllegalStateException(
                String.format(
                    "terraform-proxy repository '%s' requires exactly one remote, found %d",
                    cfg.name(), cfg.remotes().size()
                )
            );
        }
        this.slice = new ReadOnlyProxySlice(
            new TerraformProxySlice(
                client,
                cfg.remotes().get(0).uri(),
                cfg.storage(),
                cfg.name(),
                cooldown,
                ScopedKeyrings.active(),
                pins,
                TerraformProxy.downloadHosts(cfg.repoYaml()),
                events,
                window,
                timeout
            )
        );
    }

    /**
     * Ctor with pins held in memory.
     *
     * @param client HTTP client
     * @param cfg Repository configuration
     * @param events Artifact events queue
     * @param cooldown Cooldown service
     * @param window Cooldown window in force for the repository, zero when
     *  cooldown is off
     */
    public TerraformProxy(
        final ClientSlices client, final RepoConfig cfg,
        final Optional<Queue<ArtifactEvent>> events, final CooldownService cooldown,
        final Supplier<Duration> window
    ) {
        this(
            client, cfg, events, cooldown, new InMemoryShasumPins(), window,
            Duration.ofSeconds(HttpClientSettings.DEFAULT_PROXY_TIMEOUT)
        );
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line, final Headers headers, final Content body
    ) {
        return this.slice.response(line, headers, body);
    }

    /**
     * Whether a value is a bare host name: dot-separated labels of letters,
     * digits and hyphens, with no scheme, port, path or whitespace.
     *
     * @param value Candidate, compared lower-case
     * @return True for a bare host name
     */
    public static boolean isBareHost(final String value) {
        return value != null && HOST.matcher(value.toLowerCase(Locale.ROOT)).matches();
    }

    /**
     * Hosts a download may be fetched from. Key absent: the defaults. Key
     * present: only its valid entries, so an empty or wholly invalid list
     * allows no host; invalid entries are skipped with a WARN, never thrown.
     * The repository API refuses such a value on save; one that reaches here
     * anyway (a YAML file) is handled this way.
     *
     * @param yaml Repository YAML
     * @return The hosts, lower-case
     */
    static Set<String> downloadHosts(final YamlMapping yaml) {
        final YamlNode node = yaml == null ? null : yaml.value(TerraformProxy.DOWNLOAD_HOSTS);
        final Set<String> res;
        if (node == null) {
            res = TerraformProxySlice.DEFAULT_DOWNLOAD_HOSTS;
        } else {
            res = new LinkedHashSet<>();
            if (node instanceof YamlSequence seq) {
                for (final YamlNode item : seq.values()) {
                    final String host = item instanceof Scalar sc ? sc.value() : null;
                    if (TerraformProxy.isBareHost(host)) {
                        res.add(host.toLowerCase(Locale.ROOT));
                    } else {
                        TerraformProxy.skipped("download_hosts entry is not a bare host name");
                    }
                }
            } else {
                TerraformProxy.skipped("download_hosts is not a list");
            }
            if (res.isEmpty()) {
                TerraformProxy.skipped("download_hosts allows no host: every download is refused");
            }
        }
        return res;
    }

    private static void skipped(final String what) {
        EcsLogger.warn("com.auto1.pantera.adapters.terraform")
            .message("terraform-proxy configuration: " + what)
            .eventCategory("configuration")
            .eventAction("repository_config_invalid")
            .eventOutcome("failure")
            .field("event.reason", "download_hosts")
            .field("log.source", "application")
            .log();
    }
}
