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
package com.auto1.pantera.composer.http.proxy;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Meta;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.composer.AstoRepository;
import com.auto1.pantera.composer.cooldown.ComposerCooldownResponseFactory;
import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownDependency;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownReason;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.impl.NoopCooldownService;
import com.auto1.pantera.cooldown.response.CooldownResponseRegistry;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.cache.BaseCachedProxySlice;
import com.auto1.pantera.http.client.ClientSlices;
import com.auto1.pantera.http.client.auth.Authenticator;
import com.auto1.pantera.http.log.RequestTrace;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.http.slice.EcsLoggingSlice;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A dist archive asked for before the proxy stored the package's list (a
 * {@code composer install} from a lock file, a version published after the
 * stored list was fetched) is judged by the release date of the list as the
 * upstream has it: the proxy fetches the list the way a client's list
 * request does, stores it, and refuses a version inside the cooldown window
 * with the cooldown answer, never with a 404, and without asking the
 * upstream for the archive.
 *
 * @since 2.2.21
 */
final class ComposerDistBeforeListTest {

    /**
     * Cooldown window of the test service.
     */
    private static final Duration WINDOW = Duration.ofDays(7);

    /**
     * Upstream base.
     */
    private static final String UPSTREAM = "https://repo.packagist.example";

    /**
     * Stable list path at the upstream.
     */
    private static final String LIST = "/p2/acme/widget.json";

    /**
     * A client's If-Modified-Since later than every Last-Modified.
     */
    private static final String LATER = "Wed, 01 Dec 2027 10:00:00 GMT";

    /**
     * Release time as Packagist writes it.
     */
    private static final DateTimeFormatter TIME =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx").withZone(ZoneOffset.UTC);

    @BeforeEach
    void setUp() {
        CooldownResponseRegistry.instance().register(
            "php-proxy", new ComposerCooldownResponseFactory()
        );
    }

    @Test
    void refusesAFreshVersionAskedForBeforeTheListWasStored() {
        final Storage storage = new InMemoryStorage();
        final Upstream upstream = new Upstream().list(
            ComposerDistBeforeListTest.LIST,
            ComposerDistBeforeListTest.packages(
                ComposerDistBeforeListTest.entry("v1.0.0", Optional.of(Duration.ofDays(30))),
                ComposerDistBeforeListTest.entry("v1.1.0", Optional.of(Duration.ofDays(1)))
            )
        );
        final Response rsp = ComposerDistBeforeListTest.get(
            ComposerDistBeforeListTest.proxy(upstream, storage, new Dated()),
            "/dist/acme/widget/v1.1.0.zip"
        );
        MatcherAssert.assertThat("403", rsp.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "the cooldown answer",
            rsp.headers().values("X-Pantera-Cooldown"), new IsEqual<>(List.of("blocked"))
        );
        MatcherAssert.assertThat(
            "only the list is asked for, never the archive",
            upstream.asked(), new IsEqual<>(List.of(ComposerDistBeforeListTest.LIST))
        );
        MatcherAssert.assertThat(
            "the archive is not stored",
            storage.exists(new Key.From("dist/acme/widget/v1.1.0.zip")).join(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the list is stored as a client's list request stores it",
            ComposerDistBeforeListTest.stored(storage, "acme/widget.json").contains("v1.1.0"),
            new IsEqual<>(true)
        );
    }

    @Test
    void servesAnOldVersionAskedForBeforeTheListWasStored() {
        final Storage storage = new InMemoryStorage();
        final Upstream upstream = new Upstream().list(
            ComposerDistBeforeListTest.LIST,
            ComposerDistBeforeListTest.packages(
                ComposerDistBeforeListTest.entry("v1.0.0", Optional.of(Duration.ofDays(30)))
            )
        );
        final Response rsp = ComposerDistBeforeListTest.get(
            ComposerDistBeforeListTest.proxy(upstream, storage, new Dated()),
            "/dist/acme/widget/v1.0.0.zip"
        );
        MatcherAssert.assertThat("200", rsp.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "the archive of the upstream is served",
            new String(rsp.body().asBytes(), StandardCharsets.UTF_8),
            new IsEqual<>("zip:/dists/acme/widget/v1.0.0.zip")
        );
        MatcherAssert.assertThat(
            "the list, then the archive",
            upstream.asked(),
            new IsEqual<>(List.of(ComposerDistBeforeListTest.LIST, "/dists/acme/widget/v1.0.0.zip"))
        );
        ComposerDistBeforeListTest.await(storage, new Key.From("dist/acme/widget/v1.0.0.zip"));
    }

    @Test
    void servesAVersionTheListGivesNoDate() {
        final Storage storage = new InMemoryStorage();
        final Upstream upstream = new Upstream().list(
            ComposerDistBeforeListTest.LIST,
            ComposerDistBeforeListTest.packages(
                ComposerDistBeforeListTest.entry("v1.1.0", Optional.empty())
            )
        );
        final Response rsp = ComposerDistBeforeListTest.get(
            ComposerDistBeforeListTest.proxy(upstream, storage, new Dated()),
            "/dist/acme/widget/v1.1.0.zip"
        );
        MatcherAssert.assertThat("200", rsp.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "the archive is fetched",
            upstream.asked(),
            new IsEqual<>(List.of(ComposerDistBeforeListTest.LIST, "/dists/acme/widget/v1.1.0.zip"))
        );
    }

    @Test
    void refusesAVersionWhenTheListCannotBeFetched() {
        final Storage storage = new InMemoryStorage();
        final Upstream upstream = new Upstream().failing(RsStatus.SERVICE_UNAVAILABLE);
        final Response rsp = ComposerDistBeforeListTest.get(
            ComposerDistBeforeListTest.proxy(upstream, storage, new Dated()),
            "/dist/acme/widget/v1.1.0.zip"
        );
        MatcherAssert.assertThat("403", rsp.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "cooldown cannot check",
            rsp.headers().values("X-Pantera-Cooldown"), new IsEqual<>(List.of("unavailable"))
        );
        MatcherAssert.assertThat(
            "retry later",
            rsp.headers().values("Retry-After").isEmpty(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "no archive request",
            upstream.asked(), new IsEqual<>(List.of(ComposerDistBeforeListTest.LIST))
        );
    }

    @Test
    void relaysTheUpstreamFailureWhenCooldownIsOff() {
        final Upstream upstream = new Upstream().failing(RsStatus.SERVICE_UNAVAILABLE);
        final Response rsp = ComposerDistBeforeListTest.get(
            ComposerDistBeforeListTest.proxy(
                upstream, new InMemoryStorage(), NoopCooldownService.INSTANCE
            ),
            "/dist/acme/widget/v1.1.0.zip"
        );
        MatcherAssert.assertThat(
            "the list request's answer", rsp.status(), new IsEqual<>(RsStatus.BAD_GATEWAY)
        );
        MatcherAssert.assertThat(
            "no archive request",
            upstream.asked(), new IsEqual<>(List.of(ComposerDistBeforeListTest.LIST))
        );
    }

    @Test
    void answersNotFoundForAVersionTheUpstreamDoesNotList() {
        final Upstream upstream = new Upstream().list(
            ComposerDistBeforeListTest.LIST,
            ComposerDistBeforeListTest.packages(
                ComposerDistBeforeListTest.entry("v1.0.0", Optional.of(Duration.ofDays(30)))
            )
        );
        final Response rsp = ComposerDistBeforeListTest.get(
            ComposerDistBeforeListTest.proxy(upstream, new InMemoryStorage(), new Dated()),
            "/dist/acme/widget/v9.9.9.zip"
        );
        MatcherAssert.assertThat("404", rsp.status(), new IsEqual<>(RsStatus.NOT_FOUND));
        MatcherAssert.assertThat(
            "no archive request",
            upstream.asked(), new IsEqual<>(List.of(ComposerDistBeforeListTest.LIST))
        );
    }

    @Test
    void answersNotFoundForAPackageTheUpstreamDoesNotHave() {
        final Upstream upstream = new Upstream();
        final Response rsp = ComposerDistBeforeListTest.get(
            ComposerDistBeforeListTest.proxy(upstream, new InMemoryStorage(), new Dated()),
            "/dist/acme/widget/v1.0.0.zip"
        );
        MatcherAssert.assertThat("404", rsp.status(), new IsEqual<>(RsStatus.NOT_FOUND));
        MatcherAssert.assertThat(
            "no archive request",
            upstream.asked(), new IsEqual<>(List.of(ComposerDistBeforeListTest.LIST))
        );
    }

    @Test
    void refreshesAStoredListThatLacksTheVersion() {
        final Storage storage = new InMemoryStorage();
        storage.save(
            new Key.From("acme/widget.json"),
            new Content.From(
                ComposerDistBeforeListTest.packages(
                    ComposerDistBeforeListTest.entry("v1.0.0", Optional.of(Duration.ofDays(30)))
                ).getBytes(StandardCharsets.UTF_8)
            )
        ).join();
        final Upstream upstream = new Upstream().list(
            ComposerDistBeforeListTest.LIST,
            ComposerDistBeforeListTest.packages(
                ComposerDistBeforeListTest.entry("v1.0.0", Optional.of(Duration.ofDays(30))),
                ComposerDistBeforeListTest.entry("v1.1.0", Optional.of(Duration.ofHours(2)))
            )
        );
        final Response rsp = ComposerDistBeforeListTest.get(
            ComposerDistBeforeListTest.proxy(upstream, storage, new Dated()),
            "/dist/acme/widget/v1.1.0.zip"
        );
        MatcherAssert.assertThat("403", rsp.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "the cooldown answer",
            rsp.headers().values("X-Pantera-Cooldown"), new IsEqual<>(List.of("blocked"))
        );
        MatcherAssert.assertThat(
            "the list is refreshed, the archive not asked for",
            upstream.asked(), new IsEqual<>(List.of(ComposerDistBeforeListTest.LIST))
        );
        MatcherAssert.assertThat(
            "the refreshed list is stored",
            ComposerDistBeforeListTest.stored(storage, "acme/widget.json").contains("v1.1.0"),
            new IsEqual<>(true)
        );
    }

    @Test
    void doesNotAskAgainForAListStoredMomentsAgo() {
        final Clocked storage = new Clocked(new InMemoryStorage());
        storage.save(
            new Key.From("acme/widget.json"),
            new Content.From(
                ComposerDistBeforeListTest.packages(
                    ComposerDistBeforeListTest.entry("v1.0.0", Optional.of(Duration.ofDays(30)))
                ).getBytes(StandardCharsets.UTF_8)
            )
        ).join();
        final Upstream upstream = new Upstream();
        final Response rsp = ComposerDistBeforeListTest.get(
            ComposerDistBeforeListTest.proxy(upstream, storage, new Dated()),
            "/dist/acme/widget/v9.9.9.zip"
        );
        MatcherAssert.assertThat("404", rsp.status(), new IsEqual<>(RsStatus.NOT_FOUND));
        MatcherAssert.assertThat("upstream not asked", upstream.asked(), new IsEqual<>(List.of()));
    }

    @Test
    void asksWhetherAStoredListChangedWithItsValidators() {
        final Storage storage = new InMemoryStorage();
        final Upstream upstream = new Upstream().list(
            ComposerDistBeforeListTest.LIST,
            ComposerDistBeforeListTest.packages(
                ComposerDistBeforeListTest.entry("v1.0.0", Optional.of(Duration.ofDays(30)))
            )
        );
        final Slice proxy = ComposerDistBeforeListTest.proxy(upstream, storage, new Dated());
        final Response list = ComposerDistBeforeListTest.get(proxy, ComposerDistBeforeListTest.LIST);
        list.body().asBytes();
        MatcherAssert.assertThat("list served", list.status(), new IsEqual<>(RsStatus.OK));
        final Response rsp = ComposerDistBeforeListTest.get(proxy, "/dist/acme/widget/v9.9.9.zip");
        MatcherAssert.assertThat("404", rsp.status(), new IsEqual<>(RsStatus.NOT_FOUND));
        MatcherAssert.assertThat(
            "the list request, then the conditional one of the download",
            upstream.conditions(), new IsEqual<>(List.of("", Upstream.LAST_MODIFIED))
        );
    }

    @Test
    void aListTheUpstreamConfirmsIsTakenAsCurrentAgain() {
        final Clocked storage = new Clocked(new InMemoryStorage());
        final Upstream upstream = new Upstream().list(
            ComposerDistBeforeListTest.LIST,
            ComposerDistBeforeListTest.packages(
                ComposerDistBeforeListTest.entry("v1.0.0", Optional.of(Duration.ofDays(30)))
            )
        );
        final Slice proxy = ComposerDistBeforeListTest.proxy(upstream, storage, new Dated());
        ComposerDistBeforeListTest.listed(proxy);
        storage.age(new Key.From("acme/widget.json"), Duration.ofMinutes(5));
        MatcherAssert.assertThat(
            "the first download asks whether the list changed",
            ComposerDistBeforeListTest.get(proxy, "/dist/acme/widget/v9.9.9.zip").status(),
            new IsEqual<>(RsStatus.NOT_FOUND)
        );
        MatcherAssert.assertThat(
            "the second one takes the list the upstream confirmed",
            ComposerDistBeforeListTest.get(proxy, "/dist/acme/widget/v9.9.9.zip").status(),
            new IsEqual<>(RsStatus.NOT_FOUND)
        );
        MatcherAssert.assertThat(
            "the list request, then one conditional request",
            upstream.conditions(), new IsEqual<>(List.of("", Upstream.LAST_MODIFIED))
        );
    }

    @Test
    void aReplayTheUpstreamAnswersNotModifiedLeavesTheStoredList() throws Exception {
        final Clocked storage = new Clocked(new InMemoryStorage());
        final Upstream upstream = new Upstream().list(
            ComposerDistBeforeListTest.LIST,
            ComposerDistBeforeListTest.packages(
                ComposerDistBeforeListTest.entry("v1.0.0", Optional.of(Duration.ofDays(30)))
            )
        );
        final Slice proxy = ComposerDistBeforeListTest.proxy(upstream, storage, new Dated());
        ComposerDistBeforeListTest.listed(proxy);
        final Key list = new Key.From("acme/widget.json");
        final Instant aged = storage.age(list, Duration.ofMinutes(5));
        final String trace = RequestTrace.instance().open();
        final Response rsp;
        try {
            rsp = proxy.response(
                new RequestLine(RqMethod.GET, "/dist/acme/widget/v9.9.9.zip"),
                Headers.from(RequestTrace.HEADER, trace),
                Content.EMPTY
            ).get(30, TimeUnit.SECONDS);
        } finally {
            RequestTrace.instance().close(trace);
        }
        MatcherAssert.assertThat("404", rsp.status(), new IsEqual<>(RsStatus.NOT_FOUND));
        MatcherAssert.assertThat(
            "the replay asked whether the list changed",
            upstream.conditions(), new IsEqual<>(List.of("", Upstream.LAST_MODIFIED))
        );
        MatcherAssert.assertThat(
            "the replay did not save the stored list again",
            storage.savedAt(list), new IsEqual<>(aged)
        );
    }

    @Test
    void aChangedListIsFetchedWholeAndJudgesTheDownload() {
        final Clocked storage = new Clocked(new InMemoryStorage());
        final Upstream upstream = new Upstream().list(
            ComposerDistBeforeListTest.LIST,
            ComposerDistBeforeListTest.packages(
                ComposerDistBeforeListTest.entry("v1.0.0", Optional.of(Duration.ofDays(30)))
            )
        );
        final Slice proxy = ComposerDistBeforeListTest.proxy(upstream, storage, new Dated());
        ComposerDistBeforeListTest.listed(proxy);
        final Key list = new Key.From("acme/widget.json");
        storage.age(list, Duration.ofMinutes(5));
        upstream.changed(ComposerDistBeforeListTest.LIST, ComposerDistBeforeListTest.changed());
        final Response rsp = ComposerDistBeforeListTest.get(proxy, "/dist/acme/widget/v1.1.0.zip");
        MatcherAssert.assertThat("403", rsp.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "refused by the release date of the changed list",
            rsp.headers().values("X-Pantera-Cooldown"), new IsEqual<>(List.of("blocked"))
        );
        MatcherAssert.assertThat(
            "the list request, the probe the changed list answers, then the list fetched whole",
            upstream.conditions(), new IsEqual<>(List.of("", Upstream.LAST_MODIFIED, ""))
        );
        MatcherAssert.assertThat(
            "the changed list is stored",
            ComposerDistBeforeListTest.stored(storage, "acme/widget.json").contains("v1.1.0"),
            new IsEqual<>(true)
        );
        storage.age(list, Duration.ofMinutes(5));
        MatcherAssert.assertThat(
            "a version neither list has",
            ComposerDistBeforeListTest.get(proxy, "/dist/acme/widget/v9.9.9.zip").status(),
            new IsEqual<>(RsStatus.NOT_FOUND)
        );
        MatcherAssert.assertThat(
            "the next probe asks with the Last-Modified of the changed list",
            upstream.conditions(),
            new IsEqual<>(List.of("", Upstream.LAST_MODIFIED, "", Upstream.CHANGED))
        );
    }

    @Test
    void aReplayOfAChangedListLeavesTheStoredListAndItsValidator() throws Exception {
        final Clocked storage = new Clocked(new InMemoryStorage());
        final Upstream upstream = new Upstream().list(
            ComposerDistBeforeListTest.LIST,
            ComposerDistBeforeListTest.packages(
                ComposerDistBeforeListTest.entry("v1.0.0", Optional.of(Duration.ofDays(30)))
            )
        );
        final Slice proxy = ComposerDistBeforeListTest.proxy(upstream, storage, new Dated());
        ComposerDistBeforeListTest.listed(proxy);
        final Key list = new Key.From("acme/widget.json");
        final Instant aged = storage.age(list, Duration.ofMinutes(5));
        upstream.changed(ComposerDistBeforeListTest.LIST, ComposerDistBeforeListTest.changed());
        final Response replay = ComposerDistBeforeListTest.replay(
            proxy, "/dist/acme/widget/v1.1.0.zip", Headers.EMPTY
        );
        MatcherAssert.assertThat(
            "the replay is judged by the changed list",
            replay.status(), new IsEqual<>(RsStatus.FORBIDDEN)
        );
        MatcherAssert.assertThat(
            "the replay stores no list", storage.savedAt(list), new IsEqual<>(aged)
        );
        final Response rsp = ComposerDistBeforeListTest.get(proxy, "/dist/acme/widget/v1.1.0.zip");
        MatcherAssert.assertThat(
            "a download after the replay is judged by the changed list, not answered 404",
            rsp.status(), new IsEqual<>(RsStatus.FORBIDDEN)
        );
        MatcherAssert.assertThat(
            "the cooldown answer",
            rsp.headers().values("X-Pantera-Cooldown"), new IsEqual<>(List.of("blocked"))
        );
        MatcherAssert.assertThat(
            "the download asks with the Last-Modified of the stored list, which the replay left",
            upstream.conditions(),
            new IsEqual<>(
                List.of("", Upstream.LAST_MODIFIED, "", Upstream.LAST_MODIFIED, "")
            )
        );
        MatcherAssert.assertThat(
            "the download stores the changed list",
            ComposerDistBeforeListTest.stored(storage, "acme/widget.json").contains("v1.1.0"),
            new IsEqual<>(true)
        );
    }

    @Test
    void refusesADownloadWhenTheUpstreamCannotConfirmTheStoredList() {
        final Clocked storage = new Clocked(new InMemoryStorage());
        final Upstream upstream = new Upstream().list(
            ComposerDistBeforeListTest.LIST,
            ComposerDistBeforeListTest.packages(
                ComposerDistBeforeListTest.entry("v1.0.0", Optional.of(Duration.ofDays(30)))
            )
        );
        final Slice proxy = ComposerDistBeforeListTest.proxy(upstream, storage, new Dated());
        ComposerDistBeforeListTest.listed(proxy);
        final Key list = new Key.From("acme/widget.json");
        final Instant aged = storage.age(list, Duration.ofMinutes(5));
        upstream.failing(RsStatus.SERVICE_UNAVAILABLE);
        final Response rsp = ComposerDistBeforeListTest.get(proxy, "/dist/acme/widget/v1.1.0.zip");
        MatcherAssert.assertThat("403", rsp.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "cooldown cannot check",
            rsp.headers().values("X-Pantera-Cooldown"), new IsEqual<>(List.of("unavailable"))
        );
        MatcherAssert.assertThat(
            "the list request and the probe, no archive request",
            upstream.asked(),
            new IsEqual<>(List.of(ComposerDistBeforeListTest.LIST, ComposerDistBeforeListTest.LIST))
        );
        MatcherAssert.assertThat(
            "the stored list is left as it is", storage.savedAt(list), new IsEqual<>(aged)
        );
    }

    @Test
    void relaysAProbeTheUpstreamDoesNotAnswerWhenCooldownIsOff() {
        final Clocked storage = new Clocked(new InMemoryStorage());
        final Upstream upstream = new Upstream().list(
            ComposerDistBeforeListTest.LIST,
            ComposerDistBeforeListTest.packages(
                ComposerDistBeforeListTest.entry("v1.0.0", Optional.of(Duration.ofDays(30)))
            )
        );
        final Slice proxy = ComposerDistBeforeListTest.proxy(
            upstream, storage, NoopCooldownService.INSTANCE
        );
        ComposerDistBeforeListTest.listed(proxy);
        storage.age(new Key.From("acme/widget.json"), Duration.ofMinutes(5));
        upstream.broken();
        final Response rsp = ComposerDistBeforeListTest.get(proxy, "/dist/acme/widget/v1.1.0.zip");
        MatcherAssert.assertThat("502", rsp.status(), new IsEqual<>(RsStatus.BAD_GATEWAY));
        MatcherAssert.assertThat(
            "the list request and the probe, no archive request",
            upstream.asked(),
            new IsEqual<>(List.of(ComposerDistBeforeListTest.LIST, ComposerDistBeforeListTest.LIST))
        );
    }

    @Test
    void aClientConditionOnADownloadIsNotSentForTheList() {
        final Clocked storage = new Clocked(new InMemoryStorage());
        final Upstream upstream = new Upstream().list(
            ComposerDistBeforeListTest.LIST,
            ComposerDistBeforeListTest.packages(
                ComposerDistBeforeListTest.entry("v1.0.0", Optional.of(Duration.ofDays(30)))
            )
        );
        final Slice proxy = ComposerDistBeforeListTest.proxy(upstream, storage, new Dated());
        ComposerDistBeforeListTest.listed(proxy);
        storage.age(new Key.From("acme/widget.json"), Duration.ofMinutes(5));
        upstream.changed(ComposerDistBeforeListTest.LIST, ComposerDistBeforeListTest.changed());
        final Response rsp = proxy.response(
            new RequestLine(RqMethod.GET, "/dist/acme/widget/v1.1.0.zip"),
            Headers.from("If-Modified-Since", ComposerDistBeforeListTest.LATER),
            Content.EMPTY
        ).join();
        MatcherAssert.assertThat("403", rsp.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "refused by the release date of the changed list",
            rsp.headers().values("X-Pantera-Cooldown"), new IsEqual<>(List.of("blocked"))
        );
        MatcherAssert.assertThat(
            "the upstream gets the proxy's own validator, never the client's",
            upstream.conditions(), new IsEqual<>(List.of("", Upstream.LAST_MODIFIED, ""))
        );
    }

    @Test
    void aReplayWithAClientConditionIsJudgedByTheChangedList() throws Exception {
        final Clocked storage = new Clocked(new InMemoryStorage());
        final Upstream upstream = new Upstream().list(
            ComposerDistBeforeListTest.LIST,
            ComposerDistBeforeListTest.packages(
                ComposerDistBeforeListTest.entry("v1.0.0", Optional.of(Duration.ofDays(30)))
            )
        );
        final Slice proxy = ComposerDistBeforeListTest.proxy(upstream, storage, new Dated());
        ComposerDistBeforeListTest.listed(proxy);
        final Key list = new Key.From("acme/widget.json");
        final Instant aged = storage.age(list, Duration.ofMinutes(5));
        upstream.changed(ComposerDistBeforeListTest.LIST, ComposerDistBeforeListTest.changed());
        final Response rsp = ComposerDistBeforeListTest.replay(
            proxy, "/dist/acme/widget/v1.1.0.zip",
            Headers.from("If-Modified-Since", ComposerDistBeforeListTest.LATER)
        );
        MatcherAssert.assertThat(
            "judged by the list the replay fetched, not answered 404 from the stored one",
            rsp.status(), new IsEqual<>(RsStatus.FORBIDDEN)
        );
        MatcherAssert.assertThat(
            "the replay stores no list", storage.savedAt(list), new IsEqual<>(aged)
        );
    }

    @Test
    @Timeout(30)
    void aDownloadDuringABackgroundRefreshTakesTheListItStores() throws Exception {
        final Clocked storage = new Clocked(new InMemoryStorage());
        final Upstream upstream = new Upstream().list(
            ComposerDistBeforeListTest.LIST,
            ComposerDistBeforeListTest.packages(
                ComposerDistBeforeListTest.entry("v1.0.0", Optional.of(Duration.ofDays(30)))
            )
        );
        final Slice proxy = ComposerDistBeforeListTest.proxy(upstream, storage, new Dated());
        ComposerDistBeforeListTest.listed(proxy);
        storage.age(new Key.From("acme/widget.json"), Duration.ofMinutes(20));
        upstream.changed(ComposerDistBeforeListTest.LIST, ComposerDistBeforeListTest.changed())
            .held();
        // The list request is served the stale list; its refresh asks the
        // upstream, which holds the changed list.
        ComposerDistBeforeListTest.listed(proxy);
        upstream.awaitAsked(2);
        final CompletableFuture<Response> download = proxy.response(
            new RequestLine(RqMethod.GET, "/dist/acme/widget/v1.1.0.zip"),
            Headers.EMPTY, Content.EMPTY
        );
        upstream.awaitMore(2);
        upstream.release();
        final Response rsp = download.get(20, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            "judged by the list the refresh stored",
            rsp.status(), new IsEqual<>(RsStatus.FORBIDDEN)
        );
        MatcherAssert.assertThat(
            "one probe and one fetch: the download does not write the list beside the refresh",
            upstream.conditions(), new IsEqual<>(List.of("", Upstream.LAST_MODIFIED, ""))
        );
    }

    @Test
    void servesACachedArchiveWhileTheUpstreamIsDown() {
        final Storage storage = new InMemoryStorage();
        storage.save(
            new Key.From("dist/acme/widget/v1.1.0.zip"),
            new Content.From("cached".getBytes(StandardCharsets.UTF_8))
        ).join();
        final Upstream upstream = new Upstream().failing(RsStatus.SERVICE_UNAVAILABLE);
        final Response rsp = ComposerDistBeforeListTest.get(
            ComposerDistBeforeListTest.proxy(upstream, storage, new Dated()),
            "/dist/acme/widget/v1.1.0.zip"
        );
        MatcherAssert.assertThat("200", rsp.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "the cached archive",
            new String(rsp.body().asBytes(), StandardCharsets.UTF_8), new IsEqual<>("cached")
        );
        MatcherAssert.assertThat("upstream not asked", upstream.asked(), new IsEqual<>(List.of()));
    }

    @Test
    void judgesADevVersionByTheDevList() {
        final Upstream upstream = new Upstream().list(
            "/p2/acme/widget~dev.json",
            ComposerDistBeforeListTest.packages(
                "{\"name\":\"acme/widget\",\"version\":\"dev-main\",\"time\":\""
                    + ComposerDistBeforeListTest.TIME.format(Instant.now().minus(Duration.ofDays(1)))
                    + "\",\"dist\":{\"type\":\"zip\",\"url\":\""
                    + ComposerDistBeforeListTest.UPSTREAM
                    + "/dists/acme/widget/dev-main.zip\",\"reference\":\"abc123\"}}"
            )
        );
        final Response rsp = ComposerDistBeforeListTest.get(
            ComposerDistBeforeListTest.proxy(upstream, new InMemoryStorage(), new Dated()),
            "/dist/acme/widget/dev-main.zip?ref=abc123"
        );
        MatcherAssert.assertThat("403", rsp.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "the dev list is asked for, not the archive",
            upstream.asked(), new IsEqual<>(List.of("/p2/acme/widget~dev.json"))
        );
    }

    @Test
    void matchesAVersionWithoutItsPrefix() {
        final Upstream upstream = new Upstream().list(
            ComposerDistBeforeListTest.LIST,
            ComposerDistBeforeListTest.packages(
                ComposerDistBeforeListTest.entry("v1.1.0", Optional.of(Duration.ofDays(1)))
            )
        );
        final Response rsp = ComposerDistBeforeListTest.get(
            ComposerDistBeforeListTest.proxy(upstream, new InMemoryStorage(), new Dated()),
            "/dist/acme/widget/1.1.0.zip"
        );
        MatcherAssert.assertThat("403", rsp.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "no archive request",
            upstream.asked(), new IsEqual<>(List.of(ComposerDistBeforeListTest.LIST))
        );
    }

    @Test
    void aCacheOnlyReadDoesNotAskTheUpstream() {
        final Upstream upstream = new Upstream().list(
            ComposerDistBeforeListTest.LIST,
            ComposerDistBeforeListTest.packages(
                ComposerDistBeforeListTest.entry("v1.0.0", Optional.of(Duration.ofDays(30)))
            )
        );
        final Response rsp = ComposerDistBeforeListTest.proxy(
            upstream, new InMemoryStorage(), new Dated()
        ).response(
            new RequestLine(RqMethod.GET, "/dist/acme/widget/v1.0.0.zip"),
            Headers.from(BaseCachedProxySlice.CACHE_ONLY_HEADER, "true")
                .add(EcsLoggingSlice.INTERNAL_ROUTING_HEADER, "true"),
            Content.EMPTY
        ).join();
        MatcherAssert.assertThat("404", rsp.status(), new IsEqual<>(RsStatus.NOT_FOUND));
        MatcherAssert.assertThat("upstream not asked", upstream.asked(), new IsEqual<>(List.of()));
    }

    @Test
    void aReplayIsJudgedAndLeavesNoList() throws Exception {
        final Storage storage = new InMemoryStorage();
        final Upstream upstream = new Upstream().list(
            ComposerDistBeforeListTest.LIST,
            ComposerDistBeforeListTest.packages(
                ComposerDistBeforeListTest.entry("v1.1.0", Optional.of(Duration.ofDays(1)))
            )
        );
        final String trace = RequestTrace.instance().open();
        final Response rsp;
        try {
            rsp = ComposerDistBeforeListTest.proxy(upstream, storage, new Dated()).response(
                new RequestLine(RqMethod.GET, "/dist/acme/widget/v1.1.0.zip"),
                Headers.from(RequestTrace.HEADER, trace),
                Content.EMPTY
            ).get(30, TimeUnit.SECONDS);
        } finally {
            RequestTrace.instance().close(trace);
        }
        MatcherAssert.assertThat("403", rsp.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "the replay stores no list",
            storage.exists(new Key.From("acme/widget.json")).join(), new IsEqual<>(false)
        );
    }

    @Test
    @Timeout(30)
    void concurrentDownloadsFetchTheListOnce() throws Exception {
        final Upstream upstream = new Upstream().list(
            ComposerDistBeforeListTest.LIST,
            ComposerDistBeforeListTest.packages(
                ComposerDistBeforeListTest.entry("v1.1.0", Optional.of(Duration.ofDays(1)))
            )
        ).held();
        // A storage that tells when a list was stored: a download that comes
        // after the fetch takes the list just stored as current, whether it
        // joined the fetch or not (the sharing itself is proven by
        // concurrentLookupsOfOneListShareOneFetch).
        final Slice proxy = ComposerDistBeforeListTest.proxy(
            upstream, new Clocked(new InMemoryStorage()), new Dated()
        );
        final List<CompletableFuture<Response>> answers = new ArrayList<>(8);
        for (int idx = 0; idx < 8; idx += 1) {
            answers.add(
                proxy.response(
                    new RequestLine(RqMethod.GET, "/dist/acme/widget/v1.1.0.zip"),
                    Headers.EMPTY, Content.EMPTY
                )
            );
        }
        upstream.awaitAsked(1);
        upstream.release();
        for (final CompletableFuture<Response> answer : answers) {
            MatcherAssert.assertThat(
                "every download is refused",
                answer.get(20, TimeUnit.SECONDS).status(), new IsEqual<>(RsStatus.FORBIDDEN)
            );
        }
        MatcherAssert.assertThat(
            "the list is fetched once",
            upstream.asked(), new IsEqual<>(List.of(ComposerDistBeforeListTest.LIST))
        );
    }

    @Test
    @Timeout(30)
    void concurrentLookupsOfOneListShareOneFetch() throws Exception {
        final Upstream upstream = new Upstream().list(
            ComposerDistBeforeListTest.LIST,
            ComposerDistBeforeListTest.packages(
                ComposerDistBeforeListTest.entry("v1.1.0", Optional.of(Duration.ofDays(1)))
            )
        ).held();
        final Storage storage = new InMemoryStorage();
        final CachedProxySlice lists = new CachedProxySlice(
            upstream,
            new AstoRepository(storage),
            new ComposerStorageCache(new AstoRepository(storage)),
            Optional.empty(),
            "php_proxy",
            "http://pantera.example/php_proxy",
            ComposerDistBeforeListTest.UPSTREAM
        );
        // Each call joins the fetch before it returns, and the upstream holds
        // the list until all of them did.
        final List<CompletableFuture<Response>> answers = new ArrayList<>(8);
        for (int idx = 0; idx < 8; idx += 1) {
            answers.add(lists.current("acme/widget", Headers.EMPTY));
        }
        upstream.release();
        for (final CompletableFuture<Response> answer : answers) {
            final Response rsp = answer.get(20, TimeUnit.SECONDS);
            MatcherAssert.assertThat("every caller gets the list", rsp.status(), new IsEqual<>(RsStatus.OK));
            MatcherAssert.assertThat(
                "with its body",
                new String(rsp.body().asBytes(), StandardCharsets.UTF_8).contains("v1.1.0"),
                new IsEqual<>(true)
            );
        }
        MatcherAssert.assertThat(
            "the list is fetched once",
            upstream.asked(), new IsEqual<>(List.of(ComposerDistBeforeListTest.LIST))
        );
    }

    @Test
    void aDownloadIsJudgedUnderTheVersionTheListNames() {
        final Upstream upstream = new Upstream().list(
            ComposerDistBeforeListTest.LIST,
            ComposerDistBeforeListTest.packages(
                ComposerDistBeforeListTest.entry("v1.0.0", Optional.of(Duration.ofDays(30))),
                ComposerDistBeforeListTest.entry("v1.1.0", Optional.of(Duration.ofDays(1)))
            )
        );
        final Rows rows = new Rows();
        final Slice proxy = ComposerDistBeforeListTest.proxy(upstream, new InMemoryStorage(), rows);
        MatcherAssert.assertThat(
            "the list hides the fresh version",
            ComposerDistBeforeListTest.listed(proxy).contains("\"v1.1.0\""), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the download without the prefix is refused",
            ComposerDistBeforeListTest.get(proxy, "/dist/acme/widget/1.1.0.zip").status(),
            new IsEqual<>(RsStatus.FORBIDDEN)
        );
        MatcherAssert.assertThat(
            "one block row, under the version the list names",
            rows.blocked(), new IsEqual<>(List.of("acme/widget@v1.1.0"))
        );
        rows.unblock("php-proxy", "php_proxy", "acme/widget", "v1.1.0", "admin").join();
        MatcherAssert.assertThat(
            "the unblock lets the download through",
            ComposerDistBeforeListTest.get(proxy, "/dist/acme/widget/1.1.0.zip").status(),
            new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "and the list shows the version",
            ComposerDistBeforeListTest.listed(proxy).contains("\"v1.1.0\""), new IsEqual<>(true)
        );
    }

    private static Slice proxy(
        final Upstream upstream, final Storage storage, final CooldownService cooldown
    ) {
        return new ComposerProxySlice(
            new StaticClients(upstream),
            URI.create(ComposerDistBeforeListTest.UPSTREAM),
            new AstoRepository(storage),
            Authenticator.ANONYMOUS,
            new ComposerStorageCache(new AstoRepository(storage)),
            Optional.empty(),
            "php_proxy",
            "php-proxy",
            cooldown,
            new NoDates(),
            "http://pantera.example/php_proxy"
        );
    }

    private static Response get(final Slice proxy, final String path) {
        return proxy.response(
            new RequestLine(RqMethod.GET, path), Headers.EMPTY, Content.EMPTY
        ).join();
    }

    private static Response replay(
        final Slice proxy, final String path, final Headers headers
    ) throws Exception {
        final String trace = RequestTrace.instance().open();
        try {
            return proxy.response(
                new RequestLine(RqMethod.GET, path),
                headers.copy().add(RequestTrace.HEADER, trace),
                Content.EMPTY
            ).get(30, TimeUnit.SECONDS);
        } finally {
            RequestTrace.instance().close(trace);
        }
    }

    /**
     * The list after a fresh version was published.
     *
     * @return List JSON
     */
    private static String changed() {
        return ComposerDistBeforeListTest.packages(
            ComposerDistBeforeListTest.entry("v1.0.0", Optional.of(Duration.ofDays(30))),
            ComposerDistBeforeListTest.entry("v1.1.0", Optional.of(Duration.ofDays(1)))
        );
    }

    private static String listed(final Slice proxy) {
        final Response rsp = ComposerDistBeforeListTest.get(proxy, ComposerDistBeforeListTest.LIST);
        return new String(rsp.body().asBytes(), StandardCharsets.UTF_8);
    }

    private static String packages(final String... entries) {
        return "{\"packages\":{\"acme/widget\":[" + String.join(",", entries) + "]}}";
    }

    private static String entry(final String version, final Optional<Duration> age) {
        return "{\"name\":\"acme/widget\",\"version\":\"" + version + "\""
            + age.map(
                ago -> ",\"time\":\""
                    + ComposerDistBeforeListTest.TIME.format(Instant.now().minus(ago)) + "\""
            ).orElse("")
            + ",\"dist\":{\"type\":\"zip\",\"url\":\"" + ComposerDistBeforeListTest.UPSTREAM
            + "/dists/acme/widget/" + version + ".zip\",\"reference\":\"r" + version + "\"}}";
    }

    private static String stored(final Storage storage, final String key) {
        return new String(
            storage.value(new Key.From(key)).join().asBytes(), StandardCharsets.UTF_8
        );
    }

    /**
     * Wait for an entry the archive's cache write commits after the answer.
     *
     * @param storage Storage
     * @param key Key
     */
    private static void await(final Storage storage, final Key key) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!storage.exists(key).join()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("not stored: " + key.string());
            }
            try {
                TimeUnit.MILLISECONDS.sleep(5L);
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted", ex);
            }
        }
    }

    /**
     * Upstream with package lists and archives; every request is recorded.
     */
    private static final class Upstream implements Slice {

        /**
         * Lists by path.
         */
        private final Map<String, String> lists = new ConcurrentHashMap<>();

        /**
         * Last-Modified of a list until it changes.
         */
        static final String LAST_MODIFIED = "Mon, 01 Dec 2025 10:00:00 GMT";

        /**
         * Last-Modified of a changed list.
         */
        static final String CHANGED = "Tue, 02 Dec 2025 10:00:00 GMT";

        /**
         * Last-Modified of each changed list by path.
         */
        private final Map<String, String> modified = new ConcurrentHashMap<>();

        /**
         * Paths asked for, in order.
         */
        private final List<String> paths = new CopyOnWriteArrayList<>();

        /**
         * If-Modified-Since of each list request, empty when unconditional.
         */
        private final List<String> conditional = new CopyOnWriteArrayList<>();

        /**
         * Answer to every request when the upstream fails, else null.
         */
        private volatile RsStatus failure;

        /**
         * Whether every request fails without an answer.
         */
        private volatile boolean broken;

        /**
         * Lists are answered once this completes.
         */
        private volatile CompletableFuture<Void> gate =
            CompletableFuture.completedFuture(null);

        Upstream list(final String path, final String json) {
            this.lists.put(path, json);
            return this;
        }

        Upstream changed(final String path, final String json) {
            this.modified.put(path, Upstream.CHANGED);
            this.lists.put(path, json);
            return this;
        }

        Upstream failing(final RsStatus status) {
            this.failure = status;
            return this;
        }

        Upstream broken() {
            this.broken = true;
            return this;
        }

        Upstream held() {
            this.gate = new CompletableFuture<>();
            return this;
        }

        void release() {
            this.gate.complete(null);
        }

        List<String> asked() {
            return List.copyOf(this.paths);
        }

        List<String> conditions() {
            return List.copyOf(this.conditional);
        }

        /**
         * Wait a while for a request after the first {@code count}.
         *
         * @param count Requests seen so far
         * @throws InterruptedException When interrupted
         */
        void awaitMore(final int count) throws InterruptedException {
            final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500L);
            while (this.paths.size() <= count && System.nanoTime() < deadline) {
                TimeUnit.MILLISECONDS.sleep(5L);
            }
        }

        void awaitAsked(final int count) throws InterruptedException {
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (this.paths.size() < count) {
                if (System.nanoTime() > deadline) {
                    throw new AssertionError("upstream not asked");
                }
                TimeUnit.MILLISECONDS.sleep(5L);
            }
        }

        @Override
        public CompletableFuture<Response> response(
            final RequestLine line, final Headers headers, final Content body
        ) {
            final String path = line.uri().getPath();
            this.paths.add(path);
            final CompletableFuture<Response> res;
            if (this.broken) {
                res = CompletableFuture.failedFuture(new IllegalStateException("connection reset"));
            } else if (this.failure != null) {
                res = CompletableFuture.completedFuture(ResponseBuilder.from(this.failure).build());
            } else if (path.startsWith("/p2/")) {
                final String json = this.lists.get(path);
                final String stamp = this.modified.getOrDefault(path, Upstream.LAST_MODIFIED);
                final String match = headers.values("If-Modified-Since").stream()
                    .findFirst().orElse("");
                this.conditional.add(match);
                if (json == null) {
                    res = CompletableFuture.completedFuture(ResponseBuilder.notFound().build());
                } else if (stamp.equals(match)) {
                    res = CompletableFuture.completedFuture(
                        ResponseBuilder.from(RsStatus.NOT_MODIFIED).build()
                    );
                } else {
                    res = this.gate.thenApply(
                        ignored -> ResponseBuilder.ok()
                            .header("Content-Type", "application/json")
                            .header("Last-Modified", stamp)
                            .body(json.getBytes(StandardCharsets.UTF_8))
                            .build()
                    );
                }
            } else if (path.startsWith("/dists/")) {
                res = CompletableFuture.completedFuture(
                    ResponseBuilder.ok()
                        .header("Content-Type", "application/zip")
                        .body(("zip:" + path).getBytes(StandardCharsets.UTF_8))
                        .build()
                );
            } else {
                res = CompletableFuture.completedFuture(ResponseBuilder.notFound().build());
            }
            return res;
        }
    }

    /**
     * Cooldown that blocks a version released inside the window, and knows
     * a release date only from the caller or the inspector.
     */
    private static final class Dated implements CooldownService {

        @Override
        public CompletableFuture<CooldownResult> evaluate(
            final CooldownRequest request, final CooldownInspector inspector
        ) {
            return inspector.releaseDate(request.artifact(), request.version())
                .thenApply(date -> Dated.decide(request, date));
        }

        @Override
        public CompletableFuture<CooldownResult> evaluateWithKnownDate(
            final CooldownRequest request, final Optional<Instant> date
        ) {
            return CompletableFuture.completedFuture(Dated.decide(request, date));
        }

        @Override
        public Duration window(final CooldownRequest request) {
            return ComposerDistBeforeListTest.WINDOW;
        }

        @Override
        public CompletableFuture<Void> unblock(
            final String repoType, final String repoName,
            final String artifact, final String version, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> unblockAll(
            final String repoType, final String repoName, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<List<CooldownBlock>> activeBlocks(
            final String repoType, final String repoName
        ) {
            return CompletableFuture.completedFuture(List.of());
        }

        private static CooldownResult decide(
            final CooldownRequest request, final Optional<Instant> date
        ) {
            final CooldownResult res;
            if (date.isPresent()
                && date.get().plus(ComposerDistBeforeListTest.WINDOW)
                    .isAfter(request.requestedAt())) {
                res = CooldownResult.blocked(
                    new CooldownBlock(
                        request.repoType(), request.repoName(), request.artifact(),
                        request.version(), CooldownReason.FRESH_RELEASE,
                        request.requestedAt(),
                        date.get().plus(ComposerDistBeforeListTest.WINDOW),
                        List.of()
                    )
                );
            } else {
                res = CooldownResult.allowed();
            }
            return res;
        }
    }

    /**
     * Cooldown that keeps a block row per artifact and version, as the
     * service does: a version dated inside the window gets an active row, a
     * row decides the version from then on, and an unblock releases it.
     */
    private static final class Rows implements CooldownService {

        /**
         * Rows by {@code artifact@version}: true while the block is active.
         */
        private final Map<String, Boolean> rows = new ConcurrentHashMap<>();

        List<String> blocked() {
            return this.rows.entrySet().stream()
                .filter(Map.Entry::getValue)
                .map(Map.Entry::getKey)
                .sorted()
                .toList();
        }

        @Override
        public CompletableFuture<CooldownResult> evaluate(
            final CooldownRequest request, final CooldownInspector inspector
        ) {
            return this.evaluateWithKnownDate(request, Optional.empty());
        }

        @Override
        public CompletableFuture<CooldownResult> evaluateWithKnownDate(
            final CooldownRequest request, final Optional<Instant> date
        ) {
            final String key = request.artifact() + "@" + request.version();
            final Boolean row = this.rows.get(key);
            final boolean blocked;
            if (row == null) {
                blocked = date.isPresent()
                    && date.get().plus(ComposerDistBeforeListTest.WINDOW)
                        .isAfter(request.requestedAt());
                if (blocked) {
                    this.rows.put(key, true);
                }
            } else {
                blocked = row;
            }
            final CooldownResult res;
            if (blocked) {
                res = CooldownResult.blocked(
                    new CooldownBlock(
                        request.repoType(), request.repoName(), request.artifact(),
                        request.version(), CooldownReason.FRESH_RELEASE,
                        request.requestedAt(),
                        request.requestedAt().plus(ComposerDistBeforeListTest.WINDOW),
                        List.of()
                    )
                );
            } else {
                res = CooldownResult.allowed();
            }
            return CompletableFuture.completedFuture(res);
        }

        @Override
        public Duration window(final CooldownRequest request) {
            return ComposerDistBeforeListTest.WINDOW;
        }

        @Override
        public CompletableFuture<Void> unblock(
            final String repoType, final String repoName,
            final String artifact, final String version, final String actor
        ) {
            this.rows.computeIfPresent(artifact + "@" + version, (key, active) -> false);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> unblockAll(
            final String repoType, final String repoName, final String actor
        ) {
            this.rows.replaceAll((key, active) -> false);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<List<CooldownBlock>> activeBlocks(
            final String repoType, final String repoName
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }

    /**
     * Inspector with no release dates, as for Composer.
     */
    private static final class NoDates implements CooldownInspector {

        @Override
        public CompletableFuture<Optional<Instant>> releaseDate(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(Optional.empty());
        }

        @Override
        public CompletableFuture<List<CooldownDependency>> dependencies(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }

    /**
     * Client slices that always return the same slice.
     */
    private static final class StaticClients implements ClientSlices {

        /**
         * The slice.
         */
        private final Slice slice;

        StaticClients(final Slice slice) {
            this.slice = slice;
        }

        @Override
        public Slice http(final String host) {
            return this.slice;
        }

        @Override
        public Slice http(final String host, final int port) {
            return this.slice;
        }

        @Override
        public Slice https(final String host) {
            return this.slice;
        }

        @Override
        public Slice https(final String host, final int port) {
            return this.slice;
        }
    }

    /**
     * Storage that reports the time each entry was saved.
     */
    private static final class Clocked extends Storage.Wrap {

        /**
         * Save time by key.
         */
        private final Map<String, Instant> saved = new ConcurrentHashMap<>();

        Clocked(final Storage delegate) {
            super(delegate);
        }

        /**
         * Make an entry look saved {@code ago} before now.
         *
         * @param key Key
         * @param ago Age
         * @return The save time it now has
         */
        Instant age(final Key key, final Duration ago) {
            final Instant at = Instant.now().minus(ago);
            this.saved.put(key.string(), at);
            return at;
        }

        /**
         * Save time of an entry.
         *
         * @param key Key
         * @return Save time, null when never saved
         */
        Instant savedAt(final Key key) {
            return this.saved.get(key.string());
        }

        @Override
        public CompletableFuture<Void> save(final Key key, final Content content) {
            return super.save(key, content).thenRun(
                () -> this.saved.put(key.string(), Instant.now())
            );
        }

        @Override
        public CompletableFuture<? extends Meta> metadata(final Key key) {
            return super.metadata(key).thenApply(meta -> new Meta() {
                @Override
                public <T> T read(final ReadOperator<T> opr) {
                    final Map<String, String> raw = new HashMap<>(meta.read(Map::copyOf));
                    final Instant at = Clocked.this.saved.get(key.string());
                    if (at != null) {
                        raw.put("updated-at", at.toString());
                    }
                    return opr.take(raw);
                }
            });
        }
    }
}
