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
package com.auto1.pantera.jetty.http3;

import com.auto1.pantera.PanteraException;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * The HTTP/3 listener checks the QUIC library before it starts.
 *
 * <p>Jetty resolves the quiche binding when its {@code Quiche} class is initialised.
 * When the native library cannot be loaded (a musl image such as Alpine), the class
 * cannot be initialised, and a listener started anyway fails on every packet with
 * no record of why.</p>
 *
 * @since 2.2.21
 */
final class Http3QuicLibraryTest {

    @Test
    void refusesToStartWhenTheQuicLibraryCannotBeLoaded() {
        MatcherAssert.assertThat(
            Assertions.assertThrows(
                PanteraException.class,
                () -> Http3Server.requireQuic(Http3QuicLibraryTest.Unloadable.class.getName())
            ).getMessage(),
            Matchers.containsString("QUIC library (quiche) cannot be loaded")
        );
    }

    @Test
    void refusalNamesWhyTheLibraryDidNotLoad() {
        MatcherAssert.assertThat(
            Assertions.assertThrows(
                PanteraException.class,
                () -> Http3Server.requireQuic(Http3QuicLibraryTest.Unlinked.class.getName())
            ).getMessage(),
            Matchers.containsString("libstdc++.so.6: cannot open shared object file")
        );
    }

    @Test
    void refusalNamesTheClassOfTheFailure() {
        MatcherAssert.assertThat(
            Assertions.assertThrows(
                PanteraException.class,
                () -> Http3Server.requireQuic(Http3QuicLibraryTest.Unloadable.class.getName())
            ).getMessage(),
            Matchers.containsString(
                "java.lang.IllegalStateException: no quiche binding implementation found"
            )
        );
    }

    @Test
    void refusalOfAMissingClassNamesIt() {
        MatcherAssert.assertThat(
            Assertions.assertThrows(
                PanteraException.class,
                () -> Http3Server.requireQuic("org.example.NoSuchQuiche")
            ).getMessage(),
            Matchers.containsString("java.lang.ClassNotFoundException: org.example.NoSuchQuiche")
        );
    }

    @Test
    void refusalGivesTheLibrariesQuicheNeedsWithoutBlamingMusl() {
        final String msg = Assertions.assertThrows(
            PanteraException.class,
            () -> Http3Server.requireQuic(Http3QuicLibraryTest.Unloadable.class.getName())
        ).getMessage();
        MatcherAssert.assertThat(
            msg,
            Matchers.allOf(
                Matchers.containsString("glibc"),
                Matchers.containsString("libstdc++"),
                Matchers.containsString("libgcc_s"),
                Matchers.not(Matchers.containsString("musl image such as Alpine cannot load it"))
            )
        );
    }

    @Test
    void loadsTheQuicLibraryOfThisPlatform() {
        Assertions.assertDoesNotThrow(() -> Http3Server.requireQuic(Http3Server.QUICHE));
    }

    /**
     * A class whose initialisation fails as Jetty's {@code Quiche} does when the native
     * library cannot be linked: the binding's own failure is suppressed under Jetty's.
     * @since 2.2.21
     */
    static final class Unlinked {
        /**
         * Never set.
         */
        static final Object BINDING = Http3QuicLibraryTest.Unlinked.binding();

        /**
         * Ctor.
         */
        private Unlinked() {
        }

        /**
         * Fails as Jetty does.
         * @return Never
         */
        private static Object binding() {
            final IllegalStateException err =
                new IllegalStateException("no quiche binding implementation found");
            err.addSuppressed(
                new UnsatisfiedLinkError(
                    "libquiche.so: libstdc++.so.6: cannot open shared object file"
                )
            );
            throw err;
        }
    }

    /**
     * A class whose initialisation fails, as Jetty's {@code Quiche} does without a
     * binding.
     * @since 2.2.21
     */
    static final class Unloadable {
        /**
         * Never set.
         */
        static final Object BINDING = Http3QuicLibraryTest.Unloadable.binding();

        /**
         * Ctor.
         */
        private Unloadable() {
        }

        /**
         * Fails as Jetty does.
         * @return Never
         */
        private static Object binding() {
            throw new IllegalStateException("no quiche binding implementation found");
        }
    }
}
