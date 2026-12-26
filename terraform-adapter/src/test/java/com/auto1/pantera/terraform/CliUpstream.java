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

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.client.ClientSlices;
import com.auto1.pantera.http.client.PathPrefixSlice;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.security.pgp.TestPgpKeys;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.json.Json;
import javax.json.JsonArrayBuilder;
import javax.json.JsonObject;
import javax.json.JsonObjectBuilder;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.bouncycastle.openpgp.PGPUtil;

/**
 * The upstream of {@link TerraformCliIT}, one HTTP server for every host:
 * the registry under the host a CLI overrides ({@value #TERRAFORM} or
 * {@value #TOFU}, each answering in the shape the real one does), the
 * releases host of provider {@code test/dummy} {@value #VERSION}, and
 * codeload with the archive of module {@code test/net/aws} {@value #VERSION}.
 * The proxy reaches it through {@link #clients}: a client slice of any host
 * is a client of this server under {@code /<scheme>/<host>}.
 *
 * <p>Terraform's registry gives no dates in its v1 lists (they come from its
 * v2 API) and answers a module download with 204 and
 * {@code X-Terraform-Get}; OpenTofu's dates the versions of its v1 lists
 * ({@code discovered}) and answers with 200 and a JSON {@code location}.
 * The {@code SHA256SUMS} is signed, binary, with the key of
 * {@link #sign(TestPgpKeys)}, which the download answer offers in
 * {@code signing_keys}.</p>
 *
 * @since 2.2.21
 */
final class CliUpstream implements Slice {

    /**
     * Terraform's registry.
     */
    static final String TERRAFORM = "registry.terraform.io";

    /**
     * OpenTofu's registry.
     */
    static final String TOFU = "registry.opentofu.org";

    /**
     * Releases host of the provider.
     */
    static final String RELEASES = "releases.example.com";

    /**
     * Codeload.
     */
    static final String CODELOAD = "codeload.github.com";

    /**
     * The one version of the provider and of the module.
     */
    static final String VERSION = "1.0.0";

    /**
     * Platforms of the provider: linux and these architectures.
     */
    static final List<String> ARCHES = List.of("amd64", "arm64");

    /**
     * GitHub repository of the module.
     */
    static final String REPO = "terraform-aws-net";

    /**
     * Tag of the module version.
     */
    static final String TAG = "v1.0.0";

    /**
     * Where the registry says the module is.
     */
    static final String SOURCE =
        "git::https://github.com/example-org/" + CliUpstream.REPO + "?ref=" + CliUpstream.TAG;

    /**
     * Path of the module archive at codeload.
     */
    static final String ARCHIVE =
        "/example-org/" + CliUpstream.REPO + "/tar.gz/" + CliUpstream.TAG;

    /**
     * Directory of the provider version at the releases host.
     */
    private static final String DIR = "/terraform-provider-dummy/" + CliUpstream.VERSION + "/";

    /**
     * Name of the {@code SHA256SUMS}.
     */
    private static final String SUMS = "terraform-provider-dummy_" + CliUpstream.VERSION
        + "_SHA256SUMS";

    /**
     * Release date of the provider and the module versions.
     */
    private final Instant released;

    /**
     * Provider packages by architecture.
     */
    private final Map<String, byte[]> zips;

    /**
     * The {@code SHA256SUMS}.
     */
    private final byte[] sums;

    /**
     * Requests answered: {@code <scheme>://<host><path and query>}.
     */
    private final List<String> asked = new CopyOnWriteArrayList<>();

    /**
     * Key that signs the {@code SHA256SUMS}.
     */
    private volatile TestPgpKeys key;

    /**
     * Its binary detached signature.
     */
    private volatile byte[] signature;

    /**
     * The module archive codeload serves.
     */
    private volatile byte[] module;

    /**
     * Ctor.
     *
     * @param released Release date of every version
     * @param key Key that signs the {@code SHA256SUMS}
     * @param module The module archive codeload serves
     */
    CliUpstream(final Instant released, final TestPgpKeys key, final byte[] module) {
        this.released = released;
        this.zips = new LinkedHashMap<>();
        final StringBuilder lines = new StringBuilder();
        for (final String arch : CliUpstream.ARCHES) {
            final byte[] zip = CliUpstream.zip(arch);
            this.zips.put(arch, zip);
            lines.append(CliUpstream.sha256(zip)).append("  ").append(CliUpstream.zipName(arch))
                .append('\n');
        }
        this.sums = lines.toString().getBytes(StandardCharsets.US_ASCII);
        this.module = module.clone();
        this.sign(key);
    }

    /**
     * Name of the package of a platform.
     *
     * @param arch Architecture
     * @return File name
     */
    static String zipName(final String arch) {
        return String.format("terraform-provider-dummy_%s_linux_%s.zip", CliUpstream.VERSION, arch);
    }

    /**
     * Sign the {@code SHA256SUMS} with a key from now on, and offer that key.
     *
     * @param signer Key
     */
    void sign(final TestPgpKeys signer) {
        this.signature = CliUpstream.binary(signer.sign(this.sums));
        this.key = signer;
    }

    /**
     * Serve another module archive from now on.
     *
     * @param archive The archive
     */
    void serve(final byte[] archive) {
        this.module = archive.clone();
    }

    /**
     * Requests answered so far.
     *
     * @return {@code <scheme>://<host><path and query>}, in order
     */
    List<String> asked() {
        return this.asked;
    }

    /**
     * Client slices that reach this server for every host.
     *
     * @param origin Client slices of the test
     * @param port Port of this server on the loopback interface
     * @return Client slices
     */
    static ClientSlices clients(final ClientSlices origin, final int port) {
        return new Mapped(origin, port);
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line, final Headers headers, final Content body
    ) {
        final String[] parts = line.uri().getRawPath().split("/", 4);
        final Response res;
        if (parts.length < 4) {
            res = ResponseBuilder.notFound().build();
        } else {
            final String host = parts[2];
            final String path = "/" + parts[3];
            final String query = line.uri().getRawQuery();
            this.asked.add(
                parts[1] + "://" + host + path + (query == null ? "" : "?" + query)
            );
            if (CliUpstream.TERRAFORM.equals(host) || CliUpstream.TOFU.equals(host)) {
                res = this.registry(CliUpstream.TOFU.equals(host), path);
            } else if (CliUpstream.RELEASES.equals(host)) {
                res = this.releases(path);
            } else if (CliUpstream.CODELOAD.equals(host) && CliUpstream.ARCHIVE.equals(path)) {
                res = ResponseBuilder.ok().header("Content-Type", "application/x-gzip")
                    .body(this.module).build();
            } else {
                res = ResponseBuilder.notFound().build();
            }
        }
        return body.asBytesFuture().thenApply(ignored -> res);
    }

    /**
     * The registry.
     *
     * @param tofu Whether it answers as OpenTofu's
     * @param path Path
     * @return Answer
     */
    private Response registry(final boolean tofu, final String path) {
        final String download = String.format(
            "/v1/providers/test/dummy/%s/download/linux/", CliUpstream.VERSION
        );
        final Response res;
        if ("/v1/providers/test/dummy/versions".equals(path)) {
            res = this.json(this.providerVersions(tofu));
        } else if (!tofu && "/v2/providers/test/dummy".equals(path)) {
            res = this.json(this.v2("providers", "provider-versions"));
        } else if (path.startsWith(download)
            && CliUpstream.ARCHES.contains(path.substring(download.length()))) {
            res = this.json(this.download(path.substring(download.length())));
        } else if ("/v1/modules/test/net/aws/versions".equals(path)) {
            res = this.json(this.moduleVersions(tofu));
        } else if (!tofu && "/v2/modules/test/net/aws".equals(path)) {
            res = this.json(this.v2("modules", "module-versions"));
        } else if (("/v1/modules/test/net/aws/" + CliUpstream.VERSION + "/download").equals(path)) {
            if (tofu) {
                res = this.json(
                    Json.createObjectBuilder().add("location", CliUpstream.SOURCE).build()
                );
            } else {
                res = ResponseBuilder.noContent()
                    .header("X-Terraform-Get", CliUpstream.SOURCE).build();
            }
        } else {
            res = ResponseBuilder.notFound().build();
        }
        return res;
    }

    /**
     * The releases host.
     *
     * @param path Path
     * @return Answer
     */
    private Response releases(final String path) {
        final String file = path.startsWith(CliUpstream.DIR)
            ? path.substring(CliUpstream.DIR.length()) : "";
        final String modified = DateTimeFormatter.RFC_1123_DATE_TIME.format(
            this.released.atZone(ZoneOffset.UTC)
        );
        Response res = ResponseBuilder.notFound().build();
        for (final String arch : CliUpstream.ARCHES) {
            if (CliUpstream.zipName(arch).equals(file)) {
                res = ResponseBuilder.ok().header("Content-Type", "application/zip")
                    .header("Last-Modified", modified).body(this.zips.get(arch)).build();
            }
        }
        if (CliUpstream.SUMS.equals(file)) {
            res = ResponseBuilder.ok().header("Content-Type", "text/plain")
                .header("Last-Modified", modified).body(this.sums).build();
        } else if (this.signatureName().equals(file)) {
            res = ResponseBuilder.ok().header("Content-Type", "application/octet-stream")
                .header("Last-Modified", modified).body(this.signature).build();
        }
        return res;
    }

    /**
     * Versions list of the provider.
     *
     * @param tofu Whether it is OpenTofu's, dated
     * @return JSON
     */
    private JsonObject providerVersions(final boolean tofu) {
        final JsonArrayBuilder platforms = Json.createArrayBuilder();
        for (final String arch : CliUpstream.ARCHES) {
            platforms.add(Json.createObjectBuilder().add("os", "linux").add("arch", arch));
        }
        final JsonObjectBuilder version = Json.createObjectBuilder()
            .add("version", CliUpstream.VERSION)
            .add("protocols", Json.createArrayBuilder().add("5.0"))
            .add("platforms", platforms);
        if (tofu) {
            version.add("discovered", this.released.toString());
        }
        return Json.createObjectBuilder()
            .add("id", "test/dummy")
            .add("versions", Json.createArrayBuilder().add(version))
            .addNull("warnings")
            .build();
    }

    /**
     * Versions list of the module.
     *
     * @param tofu Whether it is OpenTofu's, dated
     * @return JSON
     */
    private JsonObject moduleVersions(final boolean tofu) {
        final JsonObjectBuilder version = Json.createObjectBuilder()
            .add("version", CliUpstream.VERSION);
        if (tofu) {
            version.add("discovered", this.released.toString());
        }
        return Json.createObjectBuilder().add(
            "modules",
            Json.createArrayBuilder().add(
                Json.createObjectBuilder()
                    .add("source", "test/net/aws")
                    .add("versions", Json.createArrayBuilder().add(version))
            )
        ).build();
    }

    /**
     * Release dates of Terraform's v2 API.
     *
     * @param type Type of the package
     * @param kind Type of the included versions
     * @return JSON
     */
    private JsonObject v2(final String type, final String kind) {
        return Json.createObjectBuilder()
            .add("data", Json.createObjectBuilder().add("type", type))
            .add(
                "included",
                Json.createArrayBuilder().add(
                    Json.createObjectBuilder().add("type", kind).add(
                        "attributes",
                        Json.createObjectBuilder()
                            .add("version", CliUpstream.VERSION)
                            .add("published-at", this.released.toString())
                    )
                )
            ).build();
    }

    /**
     * Download answer of a platform.
     *
     * @param arch Architecture
     * @return JSON
     */
    private JsonObject download(final String arch) {
        final String base = "https://" + CliUpstream.RELEASES + CliUpstream.DIR;
        final TestPgpKeys signer = this.key;
        return Json.createObjectBuilder()
            .add("protocols", Json.createArrayBuilder().add("5.0"))
            .add("os", "linux")
            .add("arch", arch)
            .add("filename", CliUpstream.zipName(arch))
            .add("download_url", base + CliUpstream.zipName(arch))
            .add("shasums_url", base + CliUpstream.SUMS)
            .add("shasums_signature_url", base + this.signatureName())
            .add("shasum", CliUpstream.sha256(this.zips.get(arch)))
            .add(
                "signing_keys",
                Json.createObjectBuilder().add(
                    "gpg_public_keys",
                    Json.createArrayBuilder().add(
                        Json.createObjectBuilder()
                            .add("key_id", signer.keyIdHex())
                            .add(
                                "ascii_armor",
                                new String(signer.armored(), StandardCharsets.US_ASCII)
                            )
                            .add("trust_signature", "")
                            .add("source", "Example")
                            .addNull("source_url")
                    )
                )
            ).build();
    }

    /**
     * Name of the signature: it carries the short id of the key, as
     * HashiCorp names them.
     *
     * @return File name
     */
    private String signatureName() {
        final String hex = this.key.keyIdHex();
        return CliUpstream.SUMS + "." + hex.substring(hex.length() - 8) + ".sig";
    }

    /**
     * A JSON answer.
     *
     * @param json Body
     * @return Answer
     */
    private Response json(final JsonObject json) {
        return ResponseBuilder.ok().jsonBody(json).build();
    }

    /**
     * Package of a platform: the provider's executable, which init never
     * runs.
     *
     * @param arch Architecture
     * @return Zip
     */
    private static byte[] zip(final String arch) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipArchiveOutputStream zip = new ZipArchiveOutputStream(out)) {
            final ZipArchiveEntry entry = new ZipArchiveEntry(
                "terraform-provider-dummy_v" + CliUpstream.VERSION
            );
            entry.setUnixMode(0100755);
            zip.putArchiveEntry(entry);
            zip.write(
                String.format("#!/bin/sh\necho dummy provider linux_%s\n", arch)
                    .getBytes(StandardCharsets.UTF_8)
            );
            zip.closeArchiveEntry();
        } catch (final IOException err) {
            throw new UncheckedIOException(err);
        }
        return out.toByteArray();
    }

    /**
     * A detached signature, binary as HashiCorp publishes them.
     *
     * @param armored ASCII-armored signature
     * @return Binary signature
     */
    private static byte[] binary(final byte[] armored) {
        try (InputStream in = PGPUtil.getDecoderStream(new ByteArrayInputStream(armored))) {
            return in.readAllBytes();
        } catch (final IOException err) {
            throw new UncheckedIOException(err);
        }
    }

    /**
     * Hex SHA-256.
     *
     * @param bytes Bytes
     * @return Lower-case hex
     */
    private static String sha256(final byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
                .toLowerCase(Locale.ROOT);
        } catch (final NoSuchAlgorithmException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * Client slices of every host onto the upstream server: the scheme and
     * the host become the first two segments of the path, the port is
     * dropped.
     *
     * @since 2.2.21
     */
    private static final class Mapped implements ClientSlices {

        /**
         * Client slices of the test.
         */
        private final ClientSlices origin;

        /**
         * Port of the upstream server.
         */
        private final int port;

        /**
         * Ctor.
         *
         * @param origin Client slices of the test
         * @param port Port of the upstream server
         */
        Mapped(final ClientSlices origin, final int port) {
            this.origin = origin;
            this.port = port;
        }

        @Override
        public Slice http(final String host) {
            return this.at("http", host);
        }

        @Override
        public Slice http(final String host, final int any) {
            return this.at("http", host);
        }

        @Override
        public Slice https(final String host) {
            return this.at("https", host);
        }

        @Override
        public Slice https(final String host, final int any) {
            return this.at("https", host);
        }

        /**
         * The server under a scheme and host.
         *
         * @param scheme Scheme
         * @param host Host
         * @return Client slice
         */
        private Slice at(final String scheme, final String host) {
            return new PathPrefixSlice(
                this.origin.http("127.0.0.1", this.port), "/" + scheme + "/" + host
            );
        }
    }
}
