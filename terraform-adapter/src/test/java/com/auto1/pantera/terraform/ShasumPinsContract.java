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

import java.util.Locale;
import java.util.Optional;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * What every {@link ShasumPins} does, whether it keeps the pins in memory or
 * in the database. Public, with public tests, so that the database
 * implementation in another module can run it.
 *
 * @since 2.2.21
 */
public abstract class ShasumPinsContract {

    /**
     * Scope of most tests.
     */
    protected static final String SCOPE = "terraform:registry.example.com/example";

    /**
     * Provider of most tests.
     */
    protected static final String PROVIDER = "example/demo";

    /**
     * Version of most tests.
     */
    protected static final String VERSION = "1.0.0";

    /**
     * Platform of most tests.
     */
    protected static final String PLATFORM = "linux_amd64";

    /**
     * A sum.
     */
    protected static final String FIRST = "0123456789abcdef".repeat(4);

    /**
     * Another sum.
     */
    protected static final String SECOND = "fedcba9876543210".repeat(4);

    /**
     * Pins with nothing pinned.
     *
     * @return Pins
     */
    protected abstract ShasumPins pins();

    @Test
    public void pinThenSameOk() {
        final ShasumPins pins = this.pins();
        MatcherAssert.assertThat(
            "the first sum is pinned",
            pins.pinIfAbsent(SCOPE, PROVIDER, VERSION, PLATFORM, FIRST),
            new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "the same sum again is fine",
            pins.pinIfAbsent(SCOPE, PROVIDER, VERSION, PLATFORM, FIRST),
            new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "the pin can be read",
            pins.pinned(SCOPE, PROVIDER, VERSION, PLATFORM), new IsEqual<>(Optional.of(FIRST))
        );
    }

    @Test
    public void pinThenDifferentReturnsExisting() {
        final ShasumPins pins = this.pins();
        pins.pinIfAbsent(SCOPE, PROVIDER, VERSION, PLATFORM, FIRST);
        MatcherAssert.assertThat(
            "another sum is answered with the pin",
            pins.pinIfAbsent(SCOPE, PROVIDER, VERSION, PLATFORM, SECOND),
            new IsEqual<>(Optional.of(FIRST))
        );
        MatcherAssert.assertThat(
            "and does not replace it",
            pins.pinned(SCOPE, PROVIDER, VERSION, PLATFORM), new IsEqual<>(Optional.of(FIRST))
        );
    }

    @Test
    public void sumsComparedInLowerCase() {
        final ShasumPins pins = this.pins();
        pins.pinIfAbsent(SCOPE, PROVIDER, VERSION, PLATFORM, FIRST.toUpperCase(Locale.ROOT));
        MatcherAssert.assertThat(
            "the same sum in lower case is the pin",
            pins.pinIfAbsent(SCOPE, PROVIDER, VERSION, PLATFORM, FIRST),
            new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "the pin is kept in lower case",
            pins.pinned(SCOPE, PROVIDER, VERSION, PLATFORM), new IsEqual<>(Optional.of(FIRST))
        );
    }

    @Test
    public void namesComparedInLowerCase() {
        final ShasumPins pins = this.pins();
        pins.pinIfAbsent(
            "terraform:Registry.Example.com/Example", "Example/Demo", VERSION, "Linux_AMD64", FIRST
        );
        MatcherAssert.assertThat(
            "scope, provider and platform are one pin whatever their case",
            pins.pinIfAbsent(SCOPE, PROVIDER, VERSION, PLATFORM, SECOND),
            new IsEqual<>(Optional.of(FIRST))
        );
    }

    @Test
    public void pinsKeyedByScopeProviderVersionAndPlatform() {
        final ShasumPins pins = this.pins();
        pins.pinIfAbsent(SCOPE, PROVIDER, VERSION, PLATFORM, FIRST);
        MatcherAssert.assertThat(
            "another platform is another pin",
            pins.pinIfAbsent(SCOPE, PROVIDER, VERSION, "darwin_arm64", SECOND),
            new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "another version is another pin",
            pins.pinIfAbsent(SCOPE, PROVIDER, "1.0.1", PLATFORM, SECOND),
            new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "another provider is another pin",
            pins.pinIfAbsent(SCOPE, "example/other", VERSION, PLATFORM, SECOND),
            new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "another scope is another pin",
            pins.pinIfAbsent(
                "terraform:registry.opentofu.org/example", PROVIDER, VERSION, PLATFORM, SECOND
            ),
            new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "the first pin is untouched",
            pins.pinned(SCOPE, PROVIDER, VERSION, PLATFORM), new IsEqual<>(Optional.of(FIRST))
        );
    }

    @Test
    public void pinnedReadsWithoutPinning() {
        final ShasumPins pins = this.pins();
        MatcherAssert.assertThat(
            "nothing pinned yet",
            pins.pinned(SCOPE, PROVIDER, VERSION, PLATFORM), new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "reading pinned nothing: the next sum is the first",
            pins.pinIfAbsent(SCOPE, PROVIDER, VERSION, PLATFORM, SECOND),
            new IsEqual<>(Optional.empty())
        );
    }

    @Test
    public void malformedSumRefused() {
        final ShasumPins pins = this.pins();
        Assertions.assertThrows(
            IllegalArgumentException.class,
            () -> pins.pinIfAbsent(SCOPE, PROVIDER, VERSION, PLATFORM, "abc"),
            "a sum is 64 hex digits"
        );
        MatcherAssert.assertThat(
            "nothing was pinned",
            pins.pinned(SCOPE, PROVIDER, VERSION, PLATFORM), new IsEqual<>(Optional.empty())
        );
    }
}
