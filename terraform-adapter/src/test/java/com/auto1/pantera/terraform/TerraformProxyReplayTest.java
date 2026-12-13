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
package com.auto1.pantera.terraform;

import com.auto1.pantera.asto.Key;
import com.auto1.pantera.audit.AuditEvent;
import com.auto1.pantera.audit.AuditServiceRegistry;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.log.RequestTrace;
import com.auto1.pantera.security.pgp.ScopedKeyring;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * A Troubleshoot replay asks a terraform-proxy what a client would get. It
 * must leave the repository as it found it: the provider download answer
 * stores no SHA256SUMS or signature, pins no key, stores no pending key,
 * marks no scope and writes no audit event.
 *
 * @since 2.2.21
 */
final class TerraformProxyReplayTest {

    /**
     * Scope of the namespace.
     */
    private static final String SCOPE = "terraform:registry.example.com/example";

    /**
     * Audit events recorded.
     */
    private final List<AuditEvent> audits = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void keys() {
        ProviderDownloadSliceTest.keys();
    }

    @AfterEach
    void forgetAudit() {
        AuditServiceRegistry.instance().clear();
    }

    @Test
    void downloadAnswerReplayChangesNothing() throws Exception {
        AuditServiceRegistry.instance().setSharedService(
            event -> {
                this.audits.add(event);
                return CompletableFuture.completedFuture(null);
            }
        );
        final ProviderDownloadSliceTest.Fixture fix =
            new ProviderDownloadSliceTest.Fixture().proxied();
        final ProviderDownloadSliceTest.Answer first = fix.ask(TerraformProxyReplayTest.replay());
        MatcherAssert.assertThat(
            "a replay makes no first-use pin", first.status(), new IsEqual<>(RsStatus.FORBIDDEN)
        );
        MatcherAssert.assertThat(
            "why", first.reason(), new IsEqual<>(Optional.of("untrusted_key"))
        );
        MatcherAssert.assertThat(
            "no key stored", fix.keyring().all().isEmpty(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "no scope marked",
            fix.keyring().mark(SCOPE), new IsEqual<>(ScopedKeyring.Mark.NONE)
        );
        MatcherAssert.assertThat("no audit event", this.audits.isEmpty(), new IsEqual<>(true));
        fix.keyring().offer(SCOPE, ProviderDownloadSliceTest.first.armored(), "earlier");
        MatcherAssert.assertThat(
            "with the key pinned the replay is answered",
            fix.ask(TerraformProxyReplayTest.replay()).status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "and stores nothing",
            fix.storage().list(Key.ROOT).join().isEmpty(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "a client's request stores the sums and the signature",
            fix.ask().status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "both stored", fix.storage().list(Key.ROOT).join().size(), new IsEqual<>(2)
        );
    }

    private static Headers replay() {
        return new Headers().add(RequestTrace.HEADER, "replay");
    }
}
