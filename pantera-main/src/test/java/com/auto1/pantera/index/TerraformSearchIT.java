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
package com.auto1.pantera.index;

import com.amihaiemil.eoyaml.Yaml;
import com.auto1.pantera.api.v1.ArtifactDeletion;
import com.auto1.pantera.api.v1.StorageMetaCache;
import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.cache.NegativeCacheConfig;
import com.auto1.pantera.db.ArtifactDbFactory;
import com.auto1.pantera.db.DbConsumer;
import com.auto1.pantera.db.DbManager;
import com.auto1.pantera.db.PostgreSQLTestConfig;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.auth.AuthUser;
import com.auto1.pantera.http.auth.Authentication;
import com.auto1.pantera.http.auth.CombinedAuthzSliceWrap;
import com.auto1.pantera.http.auth.OperationControl;
import com.auto1.pantera.http.cache.NegativeCache;
import com.auto1.pantera.http.cache.NegativeCacheKey;
import com.auto1.pantera.http.headers.Authorization;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.http.slice.DeleteRoutingSlice;
import com.auto1.pantera.http.slice.ProxyEvictSlice;
import com.auto1.pantera.http.slice.ProxyPathCaches;
import com.auto1.pantera.scheduling.ArtifactEvent;
import com.auto1.pantera.security.perms.Action;
import com.auto1.pantera.security.perms.AdapterBasicPermission;
import com.auto1.pantera.security.policy.PolicyByUsername;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.awaitility.Awaitility;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Search rows of a terraform-proxy repository, from the events the adapter
 * queues to the search API and to the eviction of a cached version.
 *
 * @since 2.2.21
 */
@Testcontainers
final class TerraformSearchIT {

    /**
     * Repository name.
     */
    private static final String REPO = "tf-remote";

    /**
     * Repository type.
     */
    private static final String TYPE = "terraform-proxy";

    /**
     * Provider directory.
     */
    private static final String AWS = "providers/hashicorp/aws/6.75.0";

    /**
     * Database.
     */
    @Container
    static final PostgreSQLContainer<?> POSTGRES = PostgreSQLTestConfig.createContainer();

    /**
     * Pool.
     */
    private DataSource source;

    /**
     * Index.
     */
    private DbArtifactIndex index;

    /**
     * Event consumer.
     */
    private DbConsumer consumer;

    /**
     * Cache of the proxy.
     */
    private Storage cache;

    /**
     * Negative cache.
     */
    private NegativeCache negative;

    @BeforeEach
    void setUp() throws Exception {
        this.source = new ArtifactDbFactory(
            Yaml.createYamlMappingBuilder().add(
                "artifacts_database",
                Yaml.createYamlMappingBuilder()
                    .add(ArtifactDbFactory.YAML_HOST, TerraformSearchIT.POSTGRES.getHost())
                    .add(
                        ArtifactDbFactory.YAML_PORT,
                        String.valueOf(TerraformSearchIT.POSTGRES.getFirstMappedPort())
                    )
                    .add(
                        ArtifactDbFactory.YAML_DATABASE,
                        TerraformSearchIT.POSTGRES.getDatabaseName()
                    )
                    .add(ArtifactDbFactory.YAML_USER, TerraformSearchIT.POSTGRES.getUsername())
                    .add(
                        ArtifactDbFactory.YAML_PASSWORD, TerraformSearchIT.POSTGRES.getPassword()
                    )
                    .add(ArtifactDbFactory.YAML_POOL_MAX_SIZE, "4")
                    .add(ArtifactDbFactory.YAML_POOL_MIN_IDLE, "1")
                    .build()
            ).build(),
            "artifacts"
        ).initialize();
        DbManager.migrate(this.source);
        try (Connection conn = this.source.getConnection();
            Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("DELETE FROM artifacts");
        }
        this.index = new DbArtifactIndex(this.source);
        this.consumer = new DbConsumer(this.source);
        this.cache = new InMemoryStorage();
        this.negative = new NegativeCache(new NegativeCacheConfig());
    }

    @AfterEach
    void tearDown() {
        this.index.close();
        if (this.source instanceof HikariDataSource) {
            ((HikariDataSource) this.source).close();
        }
    }

    @Test
    void twoPlatformZipsOneRow() throws Exception {
        this.provider("hashicorp/aws", "6.75.0", TerraformSearchIT.AWS);
        this.provider("hashicorp/aws", "6.75.0", TerraformSearchIT.AWS);
        this.awaitRows(1);
        try (Connection conn = this.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "SELECT repo_type, name, version, path_prefix FROM artifacts"
            );
            ResultSet rs = stmt.executeQuery()) {
            MatcherAssert.assertThat("a row", rs.next(), new IsEqual<>(true));
            MatcherAssert.assertThat(rs.getString("repo_type"), new IsEqual<>("terraform-proxy"));
            MatcherAssert.assertThat(rs.getString("name"), new IsEqual<>("hashicorp/aws"));
            MatcherAssert.assertThat(rs.getString("version"), new IsEqual<>("6.75.0"));
            MatcherAssert.assertThat(
                rs.getString("path_prefix"), new IsEqual<>("providers/hashicorp/aws/6.75.0")
            );
            MatcherAssert.assertThat("exactly one row", rs.next(), new IsEqual<>(false));
        }
    }

    @Test
    void searchAwsFindsProvider() {
        this.provider("hashicorp/aws", "6.75.0", TerraformSearchIT.AWS);
        this.awaitRows(1);
        for (final String query : new String[] {"aws", "AWS", "hashicorp/aws"}) {
            final List<ArtifactDocument> found = this.search(query);
            MatcherAssert.assertThat(query, found, Matchers.hasSize(1));
            MatcherAssert.assertThat(found.get(0).artifactName(), new IsEqual<>("hashicorp/aws"));
            MatcherAssert.assertThat(found.get(0).version(), new IsEqual<>("6.75.0"));
            MatcherAssert.assertThat(found.get(0).repoType(), new IsEqual<>("terraform-proxy"));
        }
    }

    @Test
    void searchVpcFindsModule() {
        this.module("terraform-aws-modules/vpc/aws", "5.1.0");
        this.awaitRows(1);
        final List<ArtifactDocument> found = this.search("vpc");
        MatcherAssert.assertThat(found, Matchers.hasSize(1));
        MatcherAssert.assertThat(found.get(0).artifactName(), new IsEqual<>("terraform-aws-modules/vpc/aws"));
        MatcherAssert.assertThat(found.get(0).version(), new IsEqual<>("5.1.0"));
    }

    @Test
    void searchTerraformFindsRelease() {
        this.release("terraform", "1.6.6");
        this.awaitRows(1);
        final List<ArtifactDocument> found = this.search("terraform");
        MatcherAssert.assertThat(found, Matchers.hasSize(1));
        MatcherAssert.assertThat(found.get(0).artifactName(), new IsEqual<>("terraform"));
        MatcherAssert.assertThat(found.get(0).version(), new IsEqual<>("1.6.6"));
    }

    @Test
    void evictVersionDropsRow() {
        this.provider("hashicorp/aws", "6.75.0", TerraformSearchIT.AWS);
        this.provider("hashicorp/aws", "6.74.0", "providers/hashicorp/aws/6.74.0");
        this.awaitRows(2);
        this.store(
            "providers/hashicorp/aws/6.75.0/terraform-provider-aws_6.75.0_linux_amd64.zip",
            "providers/hashicorp/aws/6.75.0/terraform-provider-aws_6.75.0_linux_amd64.zip.sha256",
            "providers/hashicorp/aws/6.75.0/terraform-provider-aws_6.75.0_darwin_arm64.zip",
            "providers/hashicorp/aws/6.75.0/terraform-provider-aws_6.75.0_darwin_arm64.zip.sha256",
            "providers/hashicorp/aws/6.75.0/terraform-provider-aws_6.75.0_SHA256SUMS",
            "providers/hashicorp/aws/6.75.0/terraform-provider-aws_6.75.0_SHA256SUMS.sig",
            "providers/hashicorp/aws/6.74.0/terraform-provider-aws_6.74.0_linux_amd64.zip"
        );
        MatcherAssert.assertThat(
            this.delete("/providers/hashicorp/aws/6.75.0/"), new IsEqual<>(204)
        );
        MatcherAssert.assertThat(
            "the other version is the only file left",
            this.keys(),
            new IsEqual<>(
                List.of(
                    "providers/hashicorp/aws/6.74.0/terraform-provider-aws_6.74.0_linux_amd64.zip"
                )
            )
        );
        MatcherAssert.assertThat(
            "no sidecar remains", this.keys().stream().anyMatch(k -> k.endsWith(".sha256")),
            new IsEqual<>(false)
        );
        final List<ArtifactDocument> found = this.search("aws");
        MatcherAssert.assertThat("the other version stays", found, Matchers.hasSize(1));
        MatcherAssert.assertThat(found.get(0).version(), new IsEqual<>("6.74.0"));
    }

    @Test
    void evictModuleVersionDropsRow() {
        this.module("terraform-aws-modules/vpc/aws", "5.1.0");
        this.module("terraform-aws-modules/vpc/aws", "5.0.0");
        this.awaitRows(2);
        final String dir = "modules/terraform-aws-modules/vpc/aws/";
        this.store(
            dir + "5.1.0.tar.gz", dir + "5.1.0.tar.gz.sha256", dir + "5.0.0.tar.gz"
        );
        MatcherAssert.assertThat(
            this.delete("/" + dir + "5.1.0.tar.gz"), new IsEqual<>(204)
        );
        MatcherAssert.assertThat(
            this.keys(), new IsEqual<>(List.of(dir + "5.0.0.tar.gz"))
        );
        final List<ArtifactDocument> found = this.search("vpc");
        MatcherAssert.assertThat("the other version stays", found, Matchers.hasSize(1));
        MatcherAssert.assertThat(found.get(0).version(), new IsEqual<>("5.0.0"));
    }

    @Test
    void evictReleaseVersionDropsRow() {
        this.release("terraform", "1.6.6");
        this.release("terraform", "1.6.5");
        this.awaitRows(2);
        this.store(
            "releases/terraform/1.6.6/terraform_1.6.6_linux_amd64.zip",
            "releases/terraform/1.6.6/terraform_1.6.6_SHA256SUMS",
            "releases/terraform/1.6.6/terraform_1.6.6_SHA256SUMS.sig",
            "releases/terraform/1.6.6/index.json",
            "releases/terraform/1.6.5/terraform_1.6.5_linux_amd64.zip"
        );
        MatcherAssert.assertThat(
            this.delete("/releases/terraform/1.6.6/"), new IsEqual<>(204)
        );
        MatcherAssert.assertThat(
            this.keys(),
            new IsEqual<>(List.of("releases/terraform/1.6.5/terraform_1.6.5_linux_amd64.zip"))
        );
        final List<ArtifactDocument> found = this.search("terraform");
        MatcherAssert.assertThat(found, Matchers.hasSize(1));
        MatcherAssert.assertThat(found.get(0).version(), new IsEqual<>("1.6.5"));
    }

    @Test
    void evictingTheLastFileOfAProviderVersionDropsRow() {
        this.provider("hashicorp/aws", "6.75.0", TerraformSearchIT.AWS);
        this.awaitRows(1);
        final String zip =
            "providers/hashicorp/aws/6.75.0/terraform-provider-aws_6.75.0_linux_amd64.zip";
        this.store(zip, zip + ".sha256");
        MatcherAssert.assertThat(this.delete("/" + zip), new IsEqual<>(204));
        MatcherAssert.assertThat(this.keys(), Matchers.empty());
        MatcherAssert.assertThat(this.search("aws"), Matchers.empty());
    }

    @Test
    void evictingEveryZipLeavingOnlySumsDropsRow() {
        this.provider("hashicorp/aws", "6.75.0", TerraformSearchIT.AWS);
        this.awaitRows(1);
        final String dir = TerraformSearchIT.AWS + "/";
        final String zip = dir + "terraform-provider-aws_6.75.0_linux_amd64.zip";
        final String other = dir + "terraform-provider-aws_6.75.0_darwin_arm64.zip";
        this.store(
            zip, zip + ".sha256", other, other + ".sha256",
            dir + "terraform-provider-aws_6.75.0_SHA256SUMS",
            dir + "terraform-provider-aws_6.75.0_SHA256SUMS.sig"
        );
        MatcherAssert.assertThat(this.delete("/" + zip), new IsEqual<>(204));
        MatcherAssert.assertThat(
            "another package keeps the version listed", this.search("aws"), Matchers.hasSize(1)
        );
        MatcherAssert.assertThat(this.delete("/" + other), new IsEqual<>(204));
        MatcherAssert.assertThat(
            "only sums and signature are left", this.keys(), Matchers.hasSize(2)
        );
        MatcherAssert.assertThat(this.search("aws"), Matchers.empty());
    }

    @Test
    void evictingEveryReleaseFileLeavingOnlySumsDropsRow() {
        this.release("terraform", "1.6.6");
        this.awaitRows(1);
        final String dir = "releases/terraform/1.6.6/";
        this.store(
            dir + "terraform_1.6.6_linux_amd64.zip", dir + "terraform_1.6.6_SHA256SUMS",
            dir + "terraform_1.6.6_SHA256SUMS.sig", dir + "index.json"
        );
        MatcherAssert.assertThat(
            this.delete("/" + dir + "terraform_1.6.6_linux_amd64.zip"), new IsEqual<>(204)
        );
        MatcherAssert.assertThat(this.search("terraform"), Matchers.empty());
    }

    @Test
    void moduleEvictionFencesInsertsStillQueued() throws Exception {
        final String dir = "modules/terraform-aws-modules/vpc/aws/";
        this.store(dir + "5.1.0.tar.gz");
        // Queued before the eviction, written after it.
        final ArtifactEvent late = new ArtifactEvent(
            TerraformSearchIT.TYPE, TerraformSearchIT.REPO, "anonymous",
            "terraform-aws-modules/vpc/aws", "5.1.0", 1024L, System.currentTimeMillis(), null,
            "modules/terraform-aws-modules/vpc/aws"
        );
        MatcherAssert.assertThat(this.delete("/" + dir + "5.1.0.tar.gz"), new IsEqual<>(204));
        this.consumer.accept(late);
        this.module("terraform-aws-modules/vpc/aws", "5.2.0");
        this.awaitRows(1);
        final List<ArtifactDocument> found = this.search("vpc");
        MatcherAssert.assertThat("only the later version", found, Matchers.hasSize(1));
        MatcherAssert.assertThat(found.get(0).version(), new IsEqual<>("5.2.0"));
    }

    @Test
    void evictedFileIsNotServedFromTheNegativeCacheTier() {
        final String zip =
            "providers/hashicorp/aws/6.75.0/terraform-provider-aws_6.75.0_linux_amd64.zip";
        this.store(zip);
        final NegativeCacheKey key = NegativeCacheKey.forFile(
            TerraformSearchIT.REPO, TerraformSearchIT.TYPE, zip
        );
        this.negative.cacheNotFound(key);
        this.delete("/" + zip);
        MatcherAssert.assertThat(this.negative.isKnown404(key), new IsEqual<>(false));
    }

    @Test
    void anonymousDeleteIsRefused() {
        final String zip =
            "providers/hashicorp/aws/6.75.0/terraform-provider-aws_6.75.0_linux_amd64.zip";
        this.store(zip);
        final Authentication basic = (user, pwd) -> "secret".equals(pwd)
            ? Optional.of(new AuthUser(user, "test")) : Optional.empty();
        final Slice gated = new DeleteRoutingSlice(
            (line, headers, body) -> ResponseBuilder.ok().completedFuture(),
            new CombinedAuthzSliceWrap(
                this.evict(), basic,
                token -> CompletableFuture.completedFuture(Optional.<AuthUser>empty()),
                new OperationControl(
                    new PolicyByUsername("alice"),
                    new AdapterBasicPermission(TerraformSearchIT.REPO, Action.Standard.DELETE)
                )
            )
        );
        MatcherAssert.assertThat(
            gated.response(
                new RequestLine(RqMethod.DELETE, "/" + zip), Headers.EMPTY, Content.EMPTY
            ).join().status().code(),
            new IsEqual<>(401)
        );
        MatcherAssert.assertThat("the file stays", this.keys(), new IsEqual<>(List.of(zip)));
        MatcherAssert.assertThat(
            "alice may evict",
            gated.response(
                new RequestLine(RqMethod.DELETE, "/" + zip),
                Headers.from(new Authorization.Basic("alice", "secret")), Content.EMPTY
            ).join().status().code(),
            new IsEqual<>(204)
        );
    }

    private void provider(final String name, final String version, final String prefix) {
        this.event(name, version, prefix);
    }

    private void module(final String name, final String version) {
        this.event(name, version, "modules/" + name);
    }

    private void release(final String product, final String version) {
        this.event(product, version, "releases/" + product + "/" + version);
    }

    private void event(final String name, final String version, final String prefix) {
        this.consumer.accept(
            new ArtifactEvent(
                TerraformSearchIT.TYPE, TerraformSearchIT.REPO, "anonymous", name, version,
                1024L, System.currentTimeMillis(), null, prefix
            )
        );
    }

    private void awaitRows(final int count) {
        Awaitility.await().atMost(20, TimeUnit.SECONDS).until(() -> this.rows() == count);
    }

    private int rows() throws SQLException {
        try (Connection conn = this.source.getConnection();
            Statement stmt = conn.createStatement();
            ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM artifacts")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private List<ArtifactDocument> search(final String query) {
        return this.index.search(query, 20, 0).join().documents();
    }

    private void store(final String... keys) {
        for (final String key : keys) {
            this.cache.save(new Key.From(key), new Content.From(new byte[] {1})).join();
        }
    }

    private List<String> keys() {
        return new ArrayList<>(
            this.cache.list(Key.ROOT).join().stream().map(Key::string).sorted().toList()
        );
    }

    private Slice evict() {
        return new ProxyEvictSlice(
            TerraformSearchIT.REPO, TerraformSearchIT.TYPE, Optional.of(this.cache),
            new ArtifactDeletion(new ArtifactIndexCache(this.index), new StorageMetaCache()),
            new ProxyPathCaches(
                TerraformSearchIT.REPO, TerraformSearchIT.TYPE, Optional.of(this.negative),
                (type, pkg) -> { },
                repo -> Optional.empty()
            )
        );
    }

    private int delete(final String path) {
        return this.evict().response(
            new RequestLine(RqMethod.DELETE, path), Headers.EMPTY, Content.EMPTY
        ).join().status().code();
    }
}
