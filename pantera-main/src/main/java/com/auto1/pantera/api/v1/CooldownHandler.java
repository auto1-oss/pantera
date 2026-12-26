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

import com.auto1.pantera.api.AuthTokenRest;
import com.auto1.pantera.api.AuthzHandler;
import com.auto1.pantera.api.RepoAuthzHandler;
import com.auto1.pantera.api.RepositoryName;
import com.auto1.pantera.api.perms.ApiCooldownHistoryPermission;
import com.auto1.pantera.api.perms.ApiCooldownPermission;
import com.auto1.pantera.audit.AuditContext;
import com.auto1.pantera.cooldown.CooldownRepository;
import com.auto1.pantera.cooldown.DbBlockRecord;
import com.auto1.pantera.cooldown.DbHistoryRecord;
import com.auto1.pantera.cooldown.api.BlockAlignment;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.cache.CooldownCache;
import com.auto1.pantera.cooldown.config.CooldownSettings;
import com.auto1.pantera.cooldown.metadata.CooldownMetadataService;
import com.auto1.pantera.cooldown.metrics.CooldownMetrics;
import com.auto1.pantera.db.dao.SettingsDao;
import com.auto1.pantera.http.auth.AuthUser;
import com.auto1.pantera.http.context.HandlerExecutor;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.security.perms.Action;
import com.auto1.pantera.security.perms.AdapterBasicPermission;
import com.auto1.pantera.security.policy.Policy;
import com.auto1.pantera.settings.repo.CrudRepoSettings;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import java.io.StringReader;
import java.security.PermissionCollection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import javax.json.Json;
import javax.json.JsonStructure;
import javax.json.JsonValue;
import javax.sql.DataSource;

/**
 * Cooldown handler for /api/v1/cooldown/* endpoints.
 * @since 1.21.0
 * @checkstyle ClassDataAbstractionCouplingCheck (300 lines)
 */
public final class CooldownHandler {

    /**
     * Logger of the records of admin actions on cooldown.
     */
    private static final String LOG_COMPONENT = "com.auto1.pantera.cooldown.admin";

    /**
     * JSON key for repo section.
     */
    private static final String REPO = "repo";

    /**
     * JSON key for type field.
     */
    private static final String TYPE = "type";

    /**
     * Cooldown service.
     */
    private final CooldownService cooldown;

    /**
     * Cooldown metadata service (for filtered metadata cache invalidation on unblock).
     */
    private final CooldownMetadataService metadataService;

    /**
     * Cooldown decision cache (for L1+L2 invalidation on unblock).
     * May be null when cooldown is backed by NoopCooldownService.
     */
    private final CooldownCache cooldownCache;

    /**
     * Repository settings CRUD.
     */
    private final CrudRepoSettings crs;

    /**
     * Cooldown settings from pantera.yml.
     */
    private final CooldownSettings csettings;

    /**
     * Cooldown repository for direct DB queries (nullable).
     */
    private final CooldownRepository repository;

    /**
     * Settings DAO for persisting cooldown config (nullable).
     */
    private final SettingsDao settingsDao;

    /**
     * Pantera security policy.
     */
    private final Policy<?> policy;

    /**
     * Ctor.
     * @param cooldown Cooldown service
     * @param metadataService Cooldown metadata service for cache invalidation
     * @param cooldownCache Cooldown decision cache (nullable)
     * @param crs Repository settings CRUD
     * @param csettings Cooldown settings
     * @param dataSource Database data source (nullable)
     * @param policy Security policy
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    public CooldownHandler(final CooldownService cooldown,
        final CooldownMetadataService metadataService,
        final CooldownCache cooldownCache,
        final CrudRepoSettings crs,
        final CooldownSettings csettings, final DataSource dataSource,
        final Policy<?> policy) {
        this.cooldown = cooldown;
        this.metadataService = metadataService;
        this.cooldownCache = cooldownCache;
        this.crs = crs;
        this.csettings = csettings;
        this.repository = dataSource != null ? new CooldownRepository(dataSource) : null;
        this.settingsDao = dataSource != null ? new SettingsDao(dataSource) : null;
        this.policy = policy;
    }

    /**
     * Backward-compatible ctor (no CooldownCache).
     * @param cooldown Cooldown service
     * @param metadataService Cooldown metadata service for cache invalidation
     * @param crs Repository settings CRUD
     * @param csettings Cooldown settings
     * @param dataSource Database data source (nullable)
     * @param policy Security policy
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    public CooldownHandler(final CooldownService cooldown,
        final CooldownMetadataService metadataService, final CrudRepoSettings crs,
        final CooldownSettings csettings, final DataSource dataSource,
        final Policy<?> policy) {
        this(cooldown, metadataService, null, crs, csettings, dataSource, policy);
    }

    /**
     * Register cooldown routes on the router.
     * @param router Vert.x router
     */
    public void register(final Router router) {
        // GET /api/v1/cooldown/config — current cooldown configuration
        router.get("/api/v1/cooldown/config")
            .handler(new AuthzHandler(this.policy, ApiCooldownPermission.READ))
            .handler(this::getConfig);
        // PUT /api/v1/cooldown/config — update cooldown configuration (hot reload)
        router.put("/api/v1/cooldown/config")
            .handler(new AuthzHandler(this.policy, ApiCooldownPermission.WRITE))
            .handler(this::updateConfig);
        // GET /api/v1/cooldown/overview — cooldown-enabled repos
        router.get("/api/v1/cooldown/overview")
            .handler(new AuthzHandler(this.policy, ApiCooldownPermission.READ))
            .handler(this::overview);
        // GET /api/v1/cooldown/blocked — paginated blocked list
        router.get("/api/v1/cooldown/blocked")
            .handler(new AuthzHandler(this.policy, ApiCooldownPermission.READ))
            .handler(this::blocked);
        // GET /api/v1/cooldown/history — paginated archive/history feed.
        // Gated by ApiCooldownHistoryPermission.READ — a separate, narrower
        // permission than ApiCooldownPermission.READ so operators can expose
        // the live blocked list without exposing the long-term archive. The
        // per-request handler additionally filters rows to repos the caller
        // has AdapterBasicPermission(repo, "read") on.
        router.get("/api/v1/cooldown/history")
            .handler(new AuthzHandler(this.policy, ApiCooldownHistoryPermission.READ))
            .handler(this::history);
        // SECURITY (2.2.9, cooldown-unblock-authz): unblocking a quarantined
        // artifact is a lifecycle WRITE on the named repository. The global
        // ApiCooldownPermission.WRITE gate is repository-agnostic, so — like the
        // pypi-yank-authz / artifact-repo-authz BOLA family — it is paired with a
        // per-repository WRITE grant resolved from the {@code :name} path
        // parameter. A global cooldown-write holder must ALSO hold WRITE on THIS
        // repository; the global gate is preserved, not weakened. The READ
        // endpoints above already scope rows by AdapterBasicPermission(repo, read).
        final RepoAuthzHandler repoWrite =
            new RepoAuthzHandler(this.policy, "name", Action.Standard.WRITE);
        // POST /api/v1/repositories/:name/cooldown/unblock — unblock single artifact
        router.post("/api/v1/repositories/:name/cooldown/unblock")
            .handler(new AuthzHandler(this.policy, ApiCooldownPermission.WRITE))
            .handler(repoWrite)
            .handler(this::unblock);
        // POST /api/v1/repositories/:name/cooldown/unblock-all — unblock all
        router.post("/api/v1/repositories/:name/cooldown/unblock-all")
            .handler(new AuthzHandler(this.policy, ApiCooldownPermission.WRITE))
            .handler(repoWrite)
            .handler(this::unblockAll);
        // POST /api/v1/cooldown/unblock — bulk unblock across repositories.
        // Not repository-scoped, so the per-repository WRITE grant that
        // RepoAuthzHandler enforces on the single route is checked per item
        // inside the handler; an item the caller may not write is reported
        // as failed and never unblocked.
        router.post("/api/v1/cooldown/unblock")
            .handler(new AuthzHandler(this.policy, ApiCooldownPermission.WRITE))
            .handler(this::unblockBulk);
    }

    /**
     * GET /api/v1/cooldown/config — return current cooldown configuration.
     * @param ctx Routing context
     */
    private void getConfig(final RoutingContext ctx) {
        final JsonObject response = new JsonObject()
            .put("enabled", this.csettings.enabled())
            .put("minimum_allowed_age",
                CooldownHandler.formatDuration(this.csettings.minimumAllowedAge()))
            .put("history_retention_days", this.csettings.historyRetentionDays())
            .put("cleanup_batch_limit", this.csettings.cleanupBatchLimit());
        final JsonObject overrides = new JsonObject();
        for (final Map.Entry<String, CooldownSettings.RepoTypeConfig> entry
            : this.csettings.repoTypeOverrides().entrySet()) {
            overrides.put(entry.getKey(), new JsonObject()
                .put("enabled", entry.getValue().enabled())
                .put("minimum_allowed_age",
                    CooldownHandler.formatDuration(entry.getValue().minimumAllowedAge())));
        }
        response.put("repo_types", overrides);
        encodeSnapshotPolicy(this.csettings.snapshotPolicy())
            .ifPresent(json -> response.put("snapshots", json));
        final JsonObject repoNameSnap = new JsonObject();
        for (final Map.Entry<String, CooldownSettings.SnapshotPolicy> entry
            : this.csettings.repoNameSnapshotOverrides().entrySet()) {
            encodeSnapshotPolicy(entry.getValue())
                .ifPresent(json -> repoNameSnap.put(entry.getKey(), json));
        }
        if (!repoNameSnap.isEmpty()) {
            response.put("repo_name_snapshots", repoNameSnap);
        }
        // Unified per-repo-name block: each entry carries the optional
        // cooldown enabled/age fields plus an optional snapshots policy.
        // The UI consumes this single block; the legacy
        // {@code repo_name_snapshots} key above is kept for back-compat.
        final JsonObject repoNames = new JsonObject();
        for (final Map.Entry<String, CooldownSettings.RepoTypeConfig> entry
            : this.csettings.repoNameOverrides().entrySet()) {
            final JsonObject body = new JsonObject()
                .put("enabled", entry.getValue().enabled())
                .put("minimum_allowed_age",
                    CooldownHandler.formatDuration(entry.getValue().minimumAllowedAge()));
            final CooldownSettings.SnapshotPolicy snap =
                this.csettings.repoNameSnapshotOverrides().get(entry.getKey());
            encodeSnapshotPolicy(snap).ifPresent(json -> body.put("snapshots", json));
            repoNames.put(entry.getKey(), body);
        }
        // Also surface repos that only have a SNAPSHOT override (no
        // cooldown enable/age override) so the UI sees a single source of
        // truth in {@code repo_names}.
        for (final Map.Entry<String, CooldownSettings.SnapshotPolicy> entry
            : this.csettings.repoNameSnapshotOverrides().entrySet()) {
            if (repoNames.containsKey(entry.getKey())) {
                continue;
            }
            encodeSnapshotPolicy(entry.getValue()).ifPresent(snapJson ->
                repoNames.put(entry.getKey(), new JsonObject().put("snapshots", snapJson))
            );
        }
        if (!repoNames.isEmpty()) {
            response.put("repo_names", repoNames);
        }
        ctx.response()
            .setStatusCode(200)
            .putHeader("Content-Type", "application/json")
            .end(response.encode());
    }

    /**
     * Encode a SNAPSHOT policy as a JSON sub-document. Returns empty when the
     * policy inherits everything so the response stays terse.
     */
    private static java.util.Optional<JsonObject> encodeSnapshotPolicy(
        final CooldownSettings.SnapshotPolicy policy
    ) {
        if (policy == null || policy.isInherit()) {
            return java.util.Optional.empty();
        }
        final JsonObject json = new JsonObject();
        policy.enabled().ifPresent(v -> json.put("enabled", v));
        policy.minimumAllowedAge().ifPresent(
            v -> json.put("minimum_allowed_age", CooldownHandler.formatDuration(v))
        );
        return java.util.Optional.of(json);
    }

    /**
     * Decode a SNAPSHOT policy JSON sub-document. Missing fields propagate as
     * "inherit" so per-tier defaults apply.
     */
    private static CooldownSettings.SnapshotPolicy decodeSnapshotPolicy(final JsonObject json) {
        if (json == null) {
            return CooldownSettings.SnapshotPolicy.inherit();
        }
        final Boolean enabled = json.containsKey("enabled")
            ? json.getBoolean("enabled") : null;
        final Duration age = json.containsKey("minimum_allowed_age")
            ? CooldownHandler.parseDuration(json.getString("minimum_allowed_age"))
            : null;
        return CooldownSettings.SnapshotPolicy.of(enabled, age);
    }

    /**
     * PUT /api/v1/cooldown/config — update cooldown configuration with hot reload.
     * @param ctx Routing context
     * @checkstyle ExecutableStatementCountCheck (60 lines)
     */
    private void updateConfig(final RoutingContext ctx) {
        final JsonObject body = ctx.body().asJsonObject();
        if (body == null) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST", "JSON body is required");
            return;
        }
        // Capture the pre-mutation state for the audit_log.old_value column.
        // Must happen before any csettings.update() call so the snapshot
        // reflects what the operator is replacing.
        final String oldValueJson = this.snapshotConfig().encode();
        final boolean newEnabled = body.getBoolean("enabled", this.csettings.enabled());
        final Duration newAge = body.containsKey("minimum_allowed_age")
            ? CooldownHandler.parseDuration(body.getString("minimum_allowed_age"))
            : this.csettings.minimumAllowedAge();
        final Integer historyRetentionDays = body.getInteger("history_retention_days");
        final Integer cleanupBatchLimit = body.getInteger("cleanup_batch_limit");
        if (historyRetentionDays != null
            && (historyRetentionDays <= 0 || historyRetentionDays > 3650)) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST",
                "history_retention_days must be in (0, 3650]");
            return;
        }
        if (cleanupBatchLimit != null
            && (cleanupBatchLimit <= 0 || cleanupBatchLimit > 100_000)) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST",
                "cleanup_batch_limit must be in (0, 100000]");
            return;
        }
        final Map<String, CooldownSettings.RepoTypeConfig> overrides = new HashMap<>();
        final JsonObject repoTypes = body.getJsonObject("repo_types");
        if (repoTypes != null) {
            for (final String key : repoTypes.fieldNames()) {
                final JsonObject rt = repoTypes.getJsonObject(key);
                overrides.put(key.toLowerCase(Locale.ROOT),
                    new CooldownSettings.RepoTypeConfig(
                        rt.getBoolean("enabled", true),
                        rt.containsKey("minimum_allowed_age")
                            ? CooldownHandler.parseDuration(
                                rt.getString("minimum_allowed_age"))
                            : newAge
                    ));
            }
        }
        final int effectiveRetentionDays = historyRetentionDays != null
            ? historyRetentionDays : this.csettings.historyRetentionDays();
        final int effectiveBatchLimit = cleanupBatchLimit != null
            ? cleanupBatchLimit : this.csettings.cleanupBatchLimit();
        // Persist to DB FIRST — if the DB write fails, the exception propagates
        // and we do NOT mutate in-memory state. This prevents drift where
        // in-memory is ahead of DB and a restart reverts to the stale blob.
        if (this.settingsDao != null) {
            final String actor2 = ctx.user() != null
                ? ctx.user().principal().getString(AuthTokenRest.SUB, "system")
                : "system";
            final javax.json.JsonObjectBuilder jb = Json.createObjectBuilder()
                .add("enabled", newEnabled)
                .add("minimum_allowed_age",
                    CooldownHandler.formatDuration(newAge));
            if (!overrides.isEmpty()) {
                final javax.json.JsonObjectBuilder rtb = Json.createObjectBuilder();
                for (final Map.Entry<String, CooldownSettings.RepoTypeConfig> entry
                    : overrides.entrySet()) {
                    rtb.add(entry.getKey(), Json.createObjectBuilder()
                        .add("enabled", entry.getValue().enabled())
                        .add("minimum_allowed_age",
                            CooldownHandler.formatDuration(
                                entry.getValue().minimumAllowedAge())));
                }
                jb.add("repo_types", rtb);
            }
            // Persist the two new tunables only when the caller set them —
            // absence preserves "use code default" semantics at next reload.
            if (historyRetentionDays != null) {
                jb.add("history_retention_days", (int) historyRetentionDays);
            }
            if (cleanupBatchLimit != null) {
                jb.add("cleanup_batch_limit", (int) cleanupBatchLimit);
            }
            // Mirror the top-level SNAPSHOT policy into the persisted blob.
            // Without this branch the in-memory setSnapshotPolicy(...) call
            // below would be lost on restart — loadDbCooldownSettings has
            // nothing to rehydrate from.
            if (body.containsKey("snapshots")) {
                final JsonObject snap = body.getJsonObject("snapshots");
                if (snap != null) {
                    final javax.json.JsonObjectBuilder sb = Json.createObjectBuilder();
                    if (snap.containsKey("enabled")) {
                        sb.add("enabled", snap.getBoolean("enabled"));
                    }
                    if (snap.containsKey("minimum_allowed_age")) {
                        sb.add("minimum_allowed_age",
                            snap.getString("minimum_allowed_age"));
                    }
                    jb.add("snapshots", sb);
                }
            }
            // Mirror the legacy top-level repo_name_snapshots map (kept for
            // back-compat with older API consumers) so rehydration of
            // SNAPSHOT-only overrides survives a restart even when the
            // caller uses the legacy shape rather than the unified repo_names.
            if (body.containsKey("repo_name_snapshots")) {
                final JsonObject legacy = body.getJsonObject("repo_name_snapshots");
                if (legacy != null && !legacy.isEmpty()) {
                    final javax.json.JsonObjectBuilder lb = Json.createObjectBuilder();
                    for (final String rn : legacy.fieldNames()) {
                        final JsonObject snapJson = legacy.getJsonObject(rn);
                        final javax.json.JsonObjectBuilder sb =
                            Json.createObjectBuilder();
                        if (snapJson != null) {
                            if (snapJson.containsKey("enabled")) {
                                sb.add("enabled", snapJson.getBoolean("enabled"));
                            }
                            if (snapJson.containsKey("minimum_allowed_age")) {
                                sb.add("minimum_allowed_age",
                                    snapJson.getString("minimum_allowed_age"));
                            }
                        }
                        lb.add(rn, sb);
                    }
                    jb.add("repo_name_snapshots", lb);
                }
            }
            // Mirror the per-repo block into the persisted blob so it
            // survives a restart. Same shape as the wire (enabled,
            // minimum_allowed_age, optional snapshots sub-object).
            if (body.containsKey("repo_names")) {
                final JsonObject reqRepoNames = body.getJsonObject("repo_names");
                if (reqRepoNames != null && !reqRepoNames.isEmpty()) {
                    final javax.json.JsonObjectBuilder rnb = Json.createObjectBuilder();
                    for (final String rn : reqRepoNames.fieldNames()) {
                        final JsonObject entry = reqRepoNames.getJsonObject(rn);
                        if (entry == null) {
                            continue;
                        }
                        final javax.json.JsonObjectBuilder eb = Json.createObjectBuilder();
                        if (entry.containsKey("enabled")) {
                            eb.add("enabled", entry.getBoolean("enabled"));
                        }
                        if (entry.containsKey("minimum_allowed_age")) {
                            eb.add("minimum_allowed_age",
                                entry.getString("minimum_allowed_age"));
                        }
                        if (entry.containsKey("snapshots")) {
                            final JsonObject snapJson = entry.getJsonObject("snapshots");
                            final javax.json.JsonObjectBuilder sb =
                                Json.createObjectBuilder();
                            if (snapJson != null) {
                                if (snapJson.containsKey("enabled")) {
                                    sb.add("enabled", snapJson.getBoolean("enabled"));
                                }
                                if (snapJson.containsKey("minimum_allowed_age")) {
                                    sb.add("minimum_allowed_age",
                                        snapJson.getString("minimum_allowed_age"));
                                }
                            }
                            eb.add("snapshots", sb);
                        }
                        rnb.add(rn, eb);
                    }
                    jb.add("repo_names", rnb);
                }
            }
            this.settingsDao.put("cooldown", jb.build(), actor2);
        }
        // DB write succeeded (or no DAO) — now apply in-memory.
        this.csettings.update(
            newEnabled, newAge, overrides,
            effectiveRetentionDays, effectiveBatchLimit
        );
        // Apply SNAPSHOT-policy mutations after the base update so the new
        // policy survives the in-memory map rebuild inside update(). When the
        // caller omits the snapshots block we leave the existing policy
        // untouched — explicit "{}" or null is treated as "inherit
        // everything". Same convention for repo_name_snapshots.
        if (body.containsKey("snapshots")) {
            this.csettings.setSnapshotPolicy(
                decodeSnapshotPolicy(body.getJsonObject("snapshots"))
            );
        }
        final JsonObject snapNames = body.getJsonObject("repo_name_snapshots");
        if (snapNames != null) {
            for (final String repoName : snapNames.fieldNames()) {
                this.csettings.setRepoNameSnapshotOverride(
                    repoName, decodeSnapshotPolicy(snapNames.getJsonObject(repoName))
                );
            }
        }
        // Unified per-repo-name block: when the caller PUTs a {@code repo_names}
        // object, each entry replaces both the cooldown-enable/age override and
        // (optionally) the SNAPSHOT policy for that repo. Repos that were
        // previously overridden but are absent from the new block fall back to
        // their type-level / global tier (the UI saves the WHOLE config, so
        // omission == remove). Same convention as {@code repo_types}.
        if (body.containsKey("repo_names")) {
            final JsonObject repoNamesBlock = body.getJsonObject("repo_names");
            final java.util.Set<String> seen = new java.util.HashSet<>();
            if (repoNamesBlock != null) {
                for (final String repoName : repoNamesBlock.fieldNames()) {
                    final JsonObject entry = repoNamesBlock.getJsonObject(repoName);
                    if (entry == null) {
                        continue;
                    }
                    seen.add(repoName);
                    if (entry.containsKey("enabled")
                        || entry.containsKey("minimum_allowed_age")) {
                        final boolean repoEnabled = entry.getBoolean("enabled", newEnabled);
                        final Duration repoAge = entry.containsKey("minimum_allowed_age")
                            ? CooldownHandler.parseDuration(entry.getString("minimum_allowed_age"))
                            : newAge;
                        this.csettings.setRepoNameOverride(repoName, repoEnabled, repoAge);
                    } else {
                        // Entry only carries a SNAPSHOT policy — drop any prior
                        // cooldown override so the repo falls back to type/global.
                        this.csettings.removeRepoNameOverride(repoName);
                    }
                    if (entry.containsKey("snapshots")) {
                        this.csettings.setRepoNameSnapshotOverride(repoName,
                            decodeSnapshotPolicy(entry.getJsonObject("snapshots")));
                    } else {
                        this.csettings.setRepoNameSnapshotOverride(repoName, null);
                    }
                }
            }
            // Anything previously overridden but omitted from this PUT must
            // revert — UI ships the full block, omission is removal. Union
            // the prior cooldown-override and snapshot-override key sets so
            // a SNAPSHOT-only override is also dropped on omission.
            final java.util.Set<String> priorKeys = new java.util.HashSet<>(
                this.csettings.repoNameOverrides().keySet()
            );
            priorKeys.addAll(this.csettings.repoNameSnapshotOverrides().keySet());
            for (final String prior : priorKeys) {
                if (!seen.contains(prior)) {
                    this.csettings.removeRepoNameOverride(prior);
                    this.csettings.setRepoNameSnapshotOverride(prior, null);
                }
            }
        }
        final String actor = ctx.user() != null
            ? ctx.user().principal().getString(AuthTokenRest.SUB, "system")
            : "system";
        // Build the post-mutation snapshot AFTER csettings.update so the
        // "new_value" reflects what readers will see going forward.
        final JsonObject newValue = this.snapshotConfig();
        // The stored blocks were made under the earlier settings. Bring
        // them in line with the settings now in force before answering, so
        // the Blocked list a client loads next shows the new policy: blocks
        // of a repository or type cooldown is now off for are released, and
        // every block whose release date is known ends that date plus the
        // window in force. The settings are saved either way: a block that
        // could not be changed here follows on the next request for its
        // version.
        this.aligned(actor).whenComplete(
            (blocks, failure) -> {
                try {
                    this.saved(
                        ctx, actor, new JsonObject(oldValueJson), newValue,
                        blocks == null ? BlockAlignment.NONE : blocks, failure
                    );
                } catch (final RuntimeException ex) {
                    // Runs on the thread that aligned the blocks: an
                    // exception nobody answers would leave the request open.
                    ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", ex);
                }
            }
        );
    }

    /**
     * Finish a save of the settings once the stored blocks are in line:
     * drop the caches, write the record and the audit event, answer.
     *
     * @param ctx Routing context
     * @param actor Admin who saved
     * @param before Settings before the save
     * @param after Settings after the save
     * @param done What became of the stored blocks
     * @param failure Why the blocks could not be brought in line, or null
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    private void saved(
        final RoutingContext ctx, final String actor, final JsonObject before,
        final JsonObject after, final BlockAlignment done, final Throwable failure
    ) {
        final AuditContext correlation = new ApiAuditContext(ctx).value();
        // Invalidate ALL caches: a policy change (e.g. 30d→7d) can shift
        // which versions are in/out of the cooldown window, so every cached
        // decision and every cached filtered-metadata response may be stale.
        this.metadataService.clearAll();
        if (this.cooldownCache != null) {
            this.cooldownCache.clear();
        }
        CooldownHandler.recordAdminMetric("policy_change");
        final EcsLogger record = failure == null
            ? EcsLogger.info(LOG_COMPONENT) : EcsLogger.warn(LOG_COMPONENT);
        record.message(
            String.format(
                "Cooldown policy updated (enabled=%s, minimum_allowed_age=%s): %s."
                    + " Blocks: %s. All caches invalidated",
                after.getValue("enabled"), after.getValue("minimum_allowed_age"),
                new CooldownPolicyChange(before, after).summary(),
                failure == null
                    ? String.format(
                        "%d released, %d expired, %d recalculated",
                        done.released(), done.expired(), done.moved()
                    )
                    : "not brought in line, each follows on the next request for its version"
            )
        )
            .eventCategory("configuration")
            .eventAction("cooldown_policy_update")
            .eventOutcome("success")
            .userContext(actor)
            .traceContext(correlation.traceId(), correlation.clientIp())
            .field("log.source", "application");
        if (failure != null) {
            record.error(failure);
        }
        record.log();
        // "details" is intentionally empty: every field of the policy is
        // captured in old_value / new_value, so duplicating it here would
        // just bloat the row and create a second source of truth.
        CooldownHandler.audit(actor, "COOLDOWN_POLICY_UPDATE",
            "cooldown", Map.of(), true, CooldownHandler.clientIp(ctx),
            before.encode(), after.encode());
        ctx.response()
            .setStatusCode(200)
            .putHeader("Content-Type", "application/json")
            .end(new JsonObject().put("status", "saved").encode());
    }

    /**
     * Bring the stored blocks in line with the settings in force.
     *
     * @param actor Admin who saved the settings
     * @return What changed; a failure when the blocks could not be changed
     */
    private CompletableFuture<BlockAlignment> aligned(final String actor) {
        CompletableFuture<BlockAlignment> res;
        try {
            res = this.cooldown.alignBlocks(actor);
        } catch (final RuntimeException ex) {
            res = CompletableFuture.failedFuture(ex);
        }
        return res;
    }

    /**
     * GET /api/v1/cooldown/overview — list repositories that have cooldown enabled,
     * by the settings in force for each repository (its own cooldown override,
     * else its type's, else the global one), not by repo type alone.
     * @param ctx Routing context
     */
    private void overview(final RoutingContext ctx) {
        final PermissionCollection perms = this.policy.getPermissions(
            new AuthUser(
                ctx.user().principal().getString(AuthTokenRest.SUB),
                ctx.user().principal().getString(AuthTokenRest.CONTEXT)
            )
        );
        CompletableFuture.supplyAsync((java.util.function.Supplier<List<JsonObject>>) () -> {
            final Collection<String> all = this.crs.listAll();
            final List<JsonObject> result = new ArrayList<>(all.size());
            for (final String name : all) {
                if (!perms.implies(new AdapterBasicPermission(name, "read"))) {
                    continue;
                }
                final RepositoryName rname = new RepositoryName.Simple(name);
                try {
                    final JsonStructure config = this.crs.value(rname);
                    if (!(config instanceof javax.json.JsonObject)) {
                        continue;
                    }
                    final javax.json.JsonObject jobj =
                        (javax.json.JsonObject) config;
                    final javax.json.JsonObject repoSection;
                    if (jobj.containsKey(CooldownHandler.REPO)) {
                        final javax.json.JsonValue rv =
                            jobj.get(CooldownHandler.REPO);
                        if (rv.getValueType() != JsonValue.ValueType.OBJECT) {
                            continue;
                        }
                        repoSection = (javax.json.JsonObject) rv;
                    } else {
                        repoSection = jobj;
                    }
                    final String repoType = repoSection.getString(
                        CooldownHandler.TYPE, ""
                    );
                    // The cooldown in force for this repository: its own override
                    // (a cooldown block of its config, or the settings API) first,
                    // then its type's setting, then the global one.
                    if (!this.csettings.effectiveEnabled(repoType, name)) {
                        continue;
                    }
                    // Only proxy repos can have cooldown
                    if (!repoType.endsWith("-proxy")) {
                        continue;
                    }
                    final Duration minAge =
                        this.csettings.effectiveMinimumAllowedAge(repoType, name);
                    final JsonObject entry = new JsonObject()
                        .put("name", name)
                        .put(CooldownHandler.TYPE, repoType)
                        .put("cooldown", formatDuration(minAge));
                    // Add active block count if DB is available
                    if (this.repository != null) {
                        final long count =
                            this.repository.countActiveBlocks(repoType, name);
                        entry.put("active_blocks", count);
                    }
                    result.add(entry);
                } catch (final Exception ex) { // NOPMD EmptyCatchBlock - intentional: any per-repo read error skips the repo from the overview
                    // skip repos that cannot be read
                }
            }
            return result;
        }, HandlerExecutor.get()).whenComplete((repos, err) -> {
            if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
            } else {
                final JsonArray arr = new JsonArray();
                for (final JsonObject repo : repos) {
                    arr.add(repo);
                }
                ctx.response()
                    .setStatusCode(200)
                    .putHeader("Content-Type", "application/json")
                    .end(new JsonObject().put("repos", arr).encode());
            }
        });
    }

    /**
     * Frontend sort field → DB column mapping.
     * Prevents SQL injection by explicitly mapping known UI fields to DB columns.
     */
    private static final Map<String, String> SORT_COL_MAP = Map.of(
        "package_name", "artifact",
        "version", "version",
        "repo", "repo_name",
        "repo_type", "repo_type",
        "reason", "reason",
        "remaining_hours", "blocked_until",
        "release_date", "release_date"
    );

    /**
     * Frontend sort field → DB column mapping for the history endpoint.
     * Shape mirrors {@link #SORT_COL_MAP} so the UI can use the same field
     * names — {@code remaining_hours} is replaced by archive-specific
     * columns ({@code archived_at}, {@code archive_reason}).
     */
    private static final Map<String, String> HISTORY_SORT_COL_MAP = Map.of(
        "package_name", "artifact",
        "version", "version",
        "repo", "repo_name",
        "repo_type", "repo_type",
        "reason", "reason",
        "archived_at", "archived_at",
        "archive_reason", "archive_reason",
        "release_date", "release_date"
    );

    /**
     * GET /api/v1/cooldown/blocked — paginated list of actively blocked artifacts.
     * Supports server-side search via ?search= and sort via ?sort_by= / ?sort_dir=.
     * @param ctx Routing context
     */
    private void blocked(final RoutingContext ctx) {
        if (this.repository == null) {
            ctx.response()
                .setStatusCode(200)
                .putHeader("Content-Type", "application/json")
                .end(ApiResponse.paginated(new JsonArray(), 0, 20, 0).encode());
            return;
        }
        final int page = ApiResponse.intParam(
            ctx.queryParam("page").stream().findFirst().orElse(null), 0
        );
        final int size = ApiResponse.clampSize(
            ApiResponse.intParam(
                ctx.queryParam("size").stream().findFirst().orElse(null), 50
            )
        );
        final String searchQuery = ctx.queryParam("search").stream()
            .findFirst().orElse(null);
        final String repoFilter = ctx.queryParam("repo").stream()
            .findFirst().orElse(null);
        final String repoTypeFilter = ctx.queryParam("repo_type").stream()
            .findFirst().orElse(null);
        final String sortByParam = ctx.queryParam("sort_by").stream()
            .findFirst().orElse(null);
        // SORT_COL_MAP is an immutable Map.of() which throws NPE on null key — guard explicitly
        final String sortDbCol = sortByParam != null
            ? SORT_COL_MAP.getOrDefault(sortByParam, "blocked_at")
            : "blocked_at";
        final boolean sortAsc = "asc".equalsIgnoreCase(
            ctx.queryParam("sort_dir").stream().findFirst().orElse("desc")
        );
        // Build AuthUser on the event loop (cheap — just reads ctx principal).
        // Defer policy.getPermissions(...) and crs.listAll() into the async closure:
        // CachedYamlPolicy falls back to storage (blocking) on cache miss, and
        // CrudRepoSettings (RepositoryDao) runs JDBC — neither belongs on the
        // Vert.x event loop.
        final AuthUser authUser = new AuthUser(
            ctx.user().principal().getString(AuthTokenRest.SUB),
            ctx.user().principal().getString(AuthTokenRest.CONTEXT)
        );
        CompletableFuture.supplyAsync((java.util.function.Supplier<JsonObject>) () -> {
            final PermissionCollection perms = this.policy.getPermissions(authUser);
            // Compute accessible repo set once per request — O(repos), not O(blocks).
            // Scoping is pushed into SQL via ANY(?), so the DB returns only rows
            // the caller may see — the former Java-side skip/filter pagination
            // (and its off-by-N filteredTotal bug) is gone.
            final Set<String> accessibleRepos = this.crs.listAll().stream()
                .filter(n -> perms.implies(new AdapterBasicPermission(n, "read")))
                .collect(java.util.stream.Collectors.toSet());
            final List<DbBlockRecord> rows = this.repository.findActivePaginated(
                accessibleRepos, repoFilter, repoTypeFilter, searchQuery,
                sortDbCol, sortAsc, page * size, size
            );
            final long total = this.repository.countActiveBlocks(
                accessibleRepos, repoFilter, repoTypeFilter, searchQuery
            );
            final Instant now = Instant.now();
            final JsonArray items = new JsonArray();
            for (final DbBlockRecord rec : rows) {
                final long remainingSecs =
                    Duration.between(now, rec.blockedUntil()).getSeconds();
                final JsonObject item = new JsonObject()
                    .put("package_name", rec.artifact())
                    .put("version", rec.version())
                    .put("repo", rec.repoName())
                    .put("repo_type", rec.repoType())
                    .put("reason", rec.reason().name())
                    .put("blocked_date", rec.blockedAt().toString())
                    .put("blocked_until", rec.blockedUntil().toString())
                    .put("remaining_hours",
                        Math.max(0, remainingSecs / 3600));
                rec.releaseDate().ifPresent(rd ->
                    item.put("release_date", rd.toString()));
                items.add(item);
            }
            return ApiResponse.paginated(items, page, size, (int) total);
        }, HandlerExecutor.get()).whenComplete((result, err) -> {
            if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
            } else {
                ctx.response()
                    .setStatusCode(200)
                    .putHeader("Content-Type", "application/json")
                    .end(result.encode());
            }
        });
    }

    /**
     * GET /api/v1/cooldown/history — paginated list of archived blocks
     * ({@code artifact_cooldowns_history}). Mirrors {@link #blocked} exactly
     * except the SQL targets the history table and the serialised rows add
     * the archive fields ({@code archived_at}, {@code archive_reason},
     * {@code archived_by}). Authorisation: the route-level
     * {@link ApiCooldownPermission#READ} gates the API surface, and the
     * handler additionally restricts rows to repositories the caller has
     * {@code AdapterBasicPermission(repo, "read")} on.
     * @param ctx Routing context
     * @checkstyle ExecutableStatementCountCheck (60 lines)
     */
    private void history(final RoutingContext ctx) {
        if (this.repository == null) {
            ctx.response()
                .setStatusCode(200)
                .putHeader("Content-Type", "application/json")
                .end(ApiResponse.paginated(new JsonArray(), 0, 20, 0).encode());
            return;
        }
        final int page = ApiResponse.intParam(
            ctx.queryParam("page").stream().findFirst().orElse(null), 0
        );
        final int size = ApiResponse.clampSize(
            ApiResponse.intParam(
                ctx.queryParam("size").stream().findFirst().orElse(null), 50
            )
        );
        final String searchQuery = ctx.queryParam("search").stream()
            .findFirst().orElse(null);
        final String repoFilter = ctx.queryParam("repo").stream()
            .findFirst().orElse(null);
        final String repoTypeFilter = ctx.queryParam("repo_type").stream()
            .findFirst().orElse(null);
        final String sortByParam = ctx.queryParam("sort_by").stream()
            .findFirst().orElse(null);
        // HISTORY_SORT_COL_MAP is an immutable Map.of() — guard null explicitly.
        final String sortDbCol = sortByParam != null
            ? HISTORY_SORT_COL_MAP.getOrDefault(sortByParam, "archived_at")
            : "archived_at";
        final boolean sortAsc = "asc".equalsIgnoreCase(
            ctx.queryParam("sort_dir").stream().findFirst().orElse("desc")
        );
        // AuthUser built on the event loop; perms + listAll are deferred
        // because they may hit storage / JDBC.
        final AuthUser authUser = new AuthUser(
            ctx.user().principal().getString(AuthTokenRest.SUB),
            ctx.user().principal().getString(AuthTokenRest.CONTEXT)
        );
        CompletableFuture.supplyAsync((java.util.function.Supplier<JsonObject>) () -> {
            final PermissionCollection perms = this.policy.getPermissions(authUser);
            final Set<String> accessibleRepos = this.crs.listAll().stream()
                .filter(n -> perms.implies(new AdapterBasicPermission(n, "read")))
                .collect(java.util.stream.Collectors.toSet());
            final List<DbHistoryRecord> rows = this.repository.findHistoryPaginated(
                accessibleRepos, repoFilter, repoTypeFilter, searchQuery,
                sortDbCol, sortAsc, page * size, size
            );
            final long total = this.repository.countHistory(
                accessibleRepos, repoFilter, repoTypeFilter, searchQuery
            );
            final JsonArray items = new JsonArray();
            for (final DbHistoryRecord rec : rows) {
                final JsonObject item = new JsonObject()
                    .put("package_name", rec.artifact())
                    .put("version", rec.version())
                    .put("repo", rec.repoName())
                    .put("repo_type", rec.repoType())
                    .put("reason", rec.reason().name())
                    .put("blocked_date", rec.blockedAt().toString())
                    .put("blocked_until", rec.blockedUntil().toString())
                    .put("archived_at", rec.archivedAt().toString())
                    .put("archive_reason", rec.archiveReason().name())
                    .put("archived_by", rec.archivedBy());
                rec.releaseDate().ifPresent(rd ->
                    item.put("release_date", rd.toString()));
                items.add(item);
            }
            return ApiResponse.paginated(items, page, size, (int) total);
        }, HandlerExecutor.get()).whenComplete((result, err) -> {
            if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
            } else {
                ctx.response()
                    .setStatusCode(200)
                    .putHeader("Content-Type", "application/json")
                    .end(result.encode());
            }
        });
    }

    /**
     * POST /api/v1/repositories/:name/cooldown/unblock — unblock a single artifact version.
     * Flow: DB write → CooldownCache invalidation → FilteredMetadataCache invalidation → 204.
     * All invalidations complete synchronously before the response is sent.
     * @param ctx Routing context
     * @checkstyle ExecutableStatementCountCheck (60 lines)
     */
    private void unblock(final RoutingContext ctx) {
        final String name = ctx.pathParam("name");
        final RepositoryName rname = new RepositoryName.Simple(name);
        final String bodyStr = ctx.body().asString();
        if (bodyStr == null || bodyStr.isBlank()) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST", "JSON body is required");
            return;
        }
        final javax.json.JsonObject body;
        try {
            body = Json.createReader(new StringReader(bodyStr)).readObject();
        } catch (final Exception ex) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST", "Invalid JSON body");
            return;
        }
        final String requested = body.getString("artifact", "").trim();
        final String asked = body.getString("version", "").trim();
        if (requested.isEmpty() || asked.isEmpty()) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST", "artifact and version are required");
            return;
        }
        final String repoType;
        try {
            repoType = this.repoType(rname);
        } catch (final IllegalArgumentException ex) {
            ApiResponse.sendError(ctx, 404, "NOT_FOUND", ex.getMessage());
            return;
        }
        if (repoType.isEmpty()) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST", "Repository type is required");
            return;
        }
        // The documented maven/gradle "groupId:artifactId" form must reach
        // the dotted key the block is stored under.
        final String artifact = new UnblockArtifactName(repoType, requested).value();
        // A file-proxy block named "latest" before 2.2.21 is named by its file;
        // a 2.2.20 node still running may write "latest", which is released too.
        final java.util.List<String> versions =
            new UnblockVersion(repoType, artifact, asked).values();
        final String version = versions.get(0);
        final String actor = ctx.user().principal().getString(AuthTokenRest.SUB);
        final String unblockIp = CooldownHandler.clientIp(ctx);
        // DB write completes first, then synchronous cache invalidation, then response
        final AuditContext correlation = new ApiAuditContext(ctx).value();
        CompletableFuture<Void> released = CompletableFuture.completedFuture(null);
        for (final String each : versions) {
            released = released.thenCompose(
                ignored -> this.unblockOne(name, repoType, artifact, each, actor, correlation)
            );
        }
        released
            .thenRun(() -> CooldownHandler.recordAdminMetric("unblock"))
            .whenComplete((ignored, error) -> {
                if (error == null) {
                    CooldownHandler.audit(actor, "COOLDOWN_UNBLOCK", name,
                        java.util.Map.of(
                            "repository.type", repoType,
                            "package.name", artifact,
                            "package.version", version
                        ), true, unblockIp);
                    ctx.response().setStatusCode(204).end();
                } else {
                    CooldownHandler.audit(actor, "COOLDOWN_UNBLOCK", name,
                        java.util.Map.of(
                            "repository.type", repoType,
                            "package.name", artifact,
                            "package.version", version,
                            "error", String.valueOf(error.getMessage())
                        ), false, unblockIp);
                    ApiResponse.sendError(
                        ctx, 500, "INTERNAL_ERROR", error
                    );
                }
            });
    }

    /**
     * The single-unblock path shared by the per-repository route and the bulk
     * route: DB write, then CooldownCache L1+L2 and FilteredMetadataCache
     * invalidation, all complete before the returned future resolves.
     * @param name Repository name
     * @param repoType Repository type
     * @param artifact Normalised artifact name
     * @param version Version
     * @param actor Authenticated principal
     * @param correlation Trace id and client IP of the request, for the record
     * @return Completes when the version is released and caches are invalidated
     * @checkstyle ParameterNumberCheck (4 lines)
     */
    private CompletableFuture<Void> unblockOne(final String name, final String repoType,
        final String artifact, final String version, final String actor,
        final AuditContext correlation) {
        return this.cooldown.unblock(repoType, name, artifact, version, actor)
            .thenRun(() -> {
                if (this.cooldownCache != null) {
                    this.cooldownCache.unblock(name, artifact, version);
                }
                this.metadataService.invalidate(repoType, name, artifact);
                EcsLogger.info(LOG_COMPONENT)
                    .message("Admin unblock: version unblocked")
                    .eventCategory("configuration")
                    .eventAction("cooldown_unblock")
                    .eventOutcome("success")
                    .userContext(actor)
                    .traceContext(correlation.traceId(), correlation.clientIp())
                    .field("repository.name", name)
                    .field("repository.type", repoType)
                    .field("package.name", artifact)
                    .field("package.version", version)
                    .field("log.source", "application")
                    .log();
            });
    }

    /**
     * POST /api/v1/cooldown/unblock — unblock up to
     * {@link BulkUnblockRequest#MAX_ITEMS} artifact versions across
     * repositories in one request. Items run sequentially through the
     * single-unblock path (see {@link BulkUnblocker}); a per-item failure
     * (unknown repository, missing per-repository write grant, service or
     * lookup error, refused executor slot) is reported in {@code failed} and
     * never fails the request.
     * @param ctx Routing context
     */
    private void unblockBulk(final RoutingContext ctx) {
        final List<BulkUnblockRequest.Item> items;
        try {
            items = new BulkUnblockRequest(ctx.body().asString()).items();
        } catch (final IllegalArgumentException ex) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST", ex.getMessage());
            return;
        }
        final String actor = ctx.user().principal().getString(AuthTokenRest.SUB);
        final String context = ctx.user().principal().getString(AuthTokenRest.CONTEXT);
        final String ip = CooldownHandler.clientIp(ctx);
        final AuditContext correlation = new ApiAuditContext(ctx).value();
        final PermissionCollection perms =
            this.policy.getPermissions(new AuthUser(actor, context));
        new BulkUnblocker(
            name -> this.repoType(new RepositoryName.Simple(name)),
            name -> perms.implies(new AdapterBasicPermission(name, Action.Standard.WRITE)),
            (repo, type, artifact, version) ->
                this.unblockOne(repo, type, artifact, version, actor, correlation),
            (repo, details, ok) -> CooldownHandler.audit(
                actor, "COOLDOWN_UNBLOCK", repo, details, ok, ip
            ),
            HandlerExecutor.get()
        ).run(items).whenComplete((out, err) -> {
            if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
                return;
            }
            CooldownHandler.recordAdminMetric("unblock_bulk");
            EcsLogger.info(LOG_COMPONENT)
                .message(
                    String.format(
                        "Admin bulk unblock finished: %d unblocked, %d failed",
                        out.unblocked().size(), out.failed().size()
                    )
                )
                .eventCategory("configuration")
                .eventAction("cooldown_unblock_bulk")
                .eventOutcome(out.failed().isEmpty() ? "success" : "failure")
                .userContext(actor)
                .traceContext(correlation.traceId(), correlation.clientIp())
                .field("log.source", "application")
                .log();
            ctx.response().setStatusCode(200)
                .putHeader("Content-Type", "application/json")
                .end(
                    new JsonObject()
                        .put("unblocked", out.unblocked())
                        .put("failed", out.failed())
                        .encode()
                );
        });
    }

    /**
     * POST /api/v1/repositories/:name/cooldown/unblock-all — unblock all artifacts in repo.
     * Flow: DB write → CooldownCache invalidation → FilteredMetadataCache invalidation → 204.
     * All invalidations complete synchronously before the response is sent.
     * @param ctx Routing context
     */
    private void unblockAll(final RoutingContext ctx) {
        final String name = ctx.pathParam("name");
        final RepositoryName rname = new RepositoryName.Simple(name);
        final String repoType;
        try {
            repoType = this.repoType(rname);
        } catch (final IllegalArgumentException ex) {
            ApiResponse.sendError(ctx, 404, "NOT_FOUND", ex.getMessage());
            return;
        }
        if (repoType.isEmpty()) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST", "Repository type is required");
            return;
        }
        final String actor = ctx.user().principal().getString(AuthTokenRest.SUB);
        final String unblockAllIp = CooldownHandler.clientIp(ctx);
        final AuditContext correlation = new ApiAuditContext(ctx).value();
        // DB write completes first, then synchronous cache invalidation, then response
        this.cooldown.unblockAll(repoType, name, actor)
            .thenRun(() -> {
                // CooldownCache L1+L2 invalidation (handler-level guarantee)
                if (this.cooldownCache != null) {
                    this.cooldownCache.unblockAll(name);
                }
                // FilteredMetadataCache invalidation
                this.metadataService.invalidateAll(repoType, name);
                CooldownHandler.recordAdminMetric("unblock_all");
                EcsLogger.info(LOG_COMPONENT)
                    .message("Admin unblock-all: all versions unblocked for repo")
                    .eventCategory("configuration")
                    .eventAction("cooldown_unblock_all")
                    .eventOutcome("success")
                    .userContext(actor)
                    .traceContext(correlation.traceId(), correlation.clientIp())
                    .field("repository.name", name)
                    .field("repository.type", repoType)
                    .field("log.source", "application")
                    .log();
            })
            .whenComplete((ignored, error) -> {
                if (error == null) {
                    CooldownHandler.audit(actor, "COOLDOWN_UNBLOCK_ALL", name,
                        java.util.Map.of("repository.type", repoType), true, unblockAllIp);
                    ctx.response().setStatusCode(204).end();
                } else {
                    CooldownHandler.audit(actor, "COOLDOWN_UNBLOCK_ALL", name,
                        java.util.Map.of(
                            "repository.type", repoType,
                            "error", String.valueOf(error.getMessage())
                        ), false, unblockAllIp);
                    ApiResponse.sendError(
                        ctx, 500, "INTERNAL_ERROR", error
                    );
                }
            });
    }

    /**
     * Extract repository type from config, throwing if repo not found.
     * @param rname Repository name
     * @return Repository type string (may be empty if not set)
     * @throws IllegalArgumentException if repo does not exist or config is unreadable
     */
    private String repoType(final RepositoryName rname) {
        if (!this.crs.exists(rname)) {
            throw new IllegalArgumentException(
                String.format("Repository '%s' not found", rname)
            );
        }
        final JsonStructure config = this.crs.value(rname);
        if (config == null) {
            throw new IllegalArgumentException(
                String.format("Repository '%s' not found", rname)
            );
        }
        if (!(config instanceof javax.json.JsonObject)) {
            return "";
        }
        final javax.json.JsonObject jobj = (javax.json.JsonObject) config;
        if (!jobj.containsKey(CooldownHandler.REPO)) {
            return "";
        }
        final javax.json.JsonValue repoVal = jobj.get(CooldownHandler.REPO);
        if (repoVal.getValueType() != JsonValue.ValueType.OBJECT) {
            return "";
        }
        return ((javax.json.JsonObject) repoVal).getString(CooldownHandler.TYPE, "");
    }

    /**
     * Format duration as human-readable string (e.g. "7d", "24h", "30m").
     * @param duration Duration to format
     * @return Formatted string
     */
    private static String formatDuration(final Duration duration) {
        final long days = duration.toDays();
        if (days > 0 && duration.equals(Duration.ofDays(days))) {
            return days + "d";
        }
        final long hours = duration.toHours();
        if (hours > 0 && duration.equals(Duration.ofHours(hours))) {
            return hours + "h";
        }
        return duration.toMinutes() + "m";
    }

    /**
     * Parse duration string (e.g. "7d", "24h", "30m") to Duration.
     * @param value Duration string
     * @return Duration
     */
    private static Duration parseDuration(final String value) {
        if (value == null || value.isEmpty()) {
            return Duration.ofHours(CooldownSettings.DEFAULT_HOURS);
        }
        final String trimmed = value.trim().toLowerCase(Locale.ROOT);
        final String num = trimmed.replaceAll("[^0-9]", "");
        if (num.isEmpty()) {
            return Duration.ofHours(CooldownSettings.DEFAULT_HOURS);
        }
        final long amount = Long.parseLong(num);
        if (trimmed.endsWith("d")) {
            return Duration.ofDays(amount);
        } else if (trimmed.endsWith("h")) {
            return Duration.ofHours(amount);
        } else if (trimmed.endsWith("m")) {
            return Duration.ofMinutes(amount);
        }
        return Duration.ofHours(amount);
    }

    /**
     * Record admin action counter: {@code pantera.cooldown.admin{action=...}}.
     * Safe to call even when Micrometer is not initialised (guard-checked).
     * @param action Action tag value (unblock, unblock_all, policy_change)
     */
    private static void recordAdminMetric(final String action) {
        if (CooldownMetrics.isAvailable()) {
            CooldownMetrics.getInstance().recordAdminAction(action);
        }
    }

    /**
     * T-S04: emit an audit event for an admin mutation. Looks up the shared
     * {@link com.auto1.pantera.audit.AuditService} via the registry — when no
     * service is installed (tests / DB-less boot) this is a no-op.
     *
     * <p>The {@code clientIp} parameter is the per-request client address
     * extracted with {@link #clientIp(RoutingContext)} on the routing
     * thread. We do NOT read it from MDC inside this method because
     * handlers dispatched via {@code HandlerExecutor} can run on a worker
     * thread whose MDC was not yet inherited at audit time; passing the
     * IP explicitly guarantees {@code ip_address} is always populated.
     * A null/blank value falls through to MDC as a defensive fallback for
     * call paths that still depend on MDC propagation.
     *
     * @param actor Authenticated principal
     * @param action Action verb (SCREAMING_SNAKE_CASE)
     * @param target Target identifier (repo name)
     * @param details Structured payload for the {@code details} JSON column
     * @param success {@code true} on completed mutation
     * @param clientIp Client IP extracted from the request (may be null)
     */
    private static void audit(final String actor,
        final String action, final String target,
        final Map<String, Object> details, final boolean success,
        final String clientIp) {
        CooldownHandler.audit(actor, action, target, details, success,
            clientIp, null, null);
    }

    /**
     * Same as {@link #audit(String, String, String, Map, boolean, String)}
     * with explicit pre / post snapshots written to the V100
     * {@code old_value} / {@code new_value} JSONB columns. Used by the
     * cooldown policy PUT so reviewers can answer "what changed".
     *
     * @param actor Authenticated principal
     * @param action Action verb
     * @param target Target identifier
     * @param details Free-form structured payload
     * @param success {@code true} on completed mutation
     * @param clientIp Client IP extracted from the request (may be null)
     * @param oldValueJson JSON literal of the prior state (may be null)
     * @param newValueJson JSON literal of the new state (may be null)
     */
    private static void audit(final String actor,
        final String action, final String target,
        final Map<String, Object> details, final boolean success,
        final String clientIp,
        final String oldValueJson, final String newValueJson) {
        final String effectiveIp;
        if (clientIp != null && !clientIp.isBlank()) {
            effectiveIp = clientIp;
        } else {
            effectiveIp = org.slf4j.MDC.get(
                com.auto1.pantera.http.log.EcsMdc.CLIENT_IP
            );
        }
        final com.auto1.pantera.audit.AuditEvent event =
            new com.auto1.pantera.audit.AuditEvent(
                java.time.Instant.now(), actor, action, target,
                details, success, effectiveIp, oldValueJson, newValueJson
            );
        com.auto1.pantera.audit.AuditServiceRegistry.instance()
            .sharedService().record(event);
    }

    /**
     * Snapshot of the live cooldown configuration as a JSON object — the
     * same shape returned by {@code GET /api/v1/cooldown/config}. Captured
     * before and after {@code updateConfig} mutations so the {@code old_value}
     * and {@code new_value} audit columns can diff what changed.
     *
     * @return JSON snapshot of {@code this.csettings}.
     */
    private JsonObject snapshotConfig() {
        final JsonObject snap = new JsonObject()
            .put("enabled", this.csettings.enabled())
            .put("minimum_allowed_age",
                CooldownHandler.formatDuration(this.csettings.minimumAllowedAge()))
            .put("history_retention_days", this.csettings.historyRetentionDays())
            .put("cleanup_batch_limit", this.csettings.cleanupBatchLimit());
        final JsonObject overrides = new JsonObject();
        for (final Map.Entry<String, CooldownSettings.RepoTypeConfig> entry
            : this.csettings.repoTypeOverrides().entrySet()) {
            overrides.put(entry.getKey(), new JsonObject()
                .put("enabled", entry.getValue().enabled())
                .put("minimum_allowed_age",
                    CooldownHandler.formatDuration(entry.getValue().minimumAllowedAge())));
        }
        snap.put("repo_types", overrides);
        encodeSnapshotPolicy(this.csettings.snapshotPolicy())
            .ifPresent(j -> snap.put("snapshots", j));
        final JsonObject repoNameSnap = new JsonObject();
        for (final Map.Entry<String, CooldownSettings.SnapshotPolicy> entry
            : this.csettings.repoNameSnapshotOverrides().entrySet()) {
            encodeSnapshotPolicy(entry.getValue())
                .ifPresent(j -> repoNameSnap.put(entry.getKey(), j));
        }
        if (!repoNameSnap.isEmpty()) {
            snap.put("repo_name_snapshots", repoNameSnap);
        }
        final JsonObject repoNames = new JsonObject();
        for (final Map.Entry<String, CooldownSettings.RepoTypeConfig> entry
            : this.csettings.repoNameOverrides().entrySet()) {
            final JsonObject body = new JsonObject()
                .put("enabled", entry.getValue().enabled())
                .put("minimum_allowed_age",
                    CooldownHandler.formatDuration(entry.getValue().minimumAllowedAge()));
            final CooldownSettings.SnapshotPolicy snapPol =
                this.csettings.repoNameSnapshotOverrides().get(entry.getKey());
            encodeSnapshotPolicy(snapPol).ifPresent(j -> body.put("snapshots", j));
            repoNames.put(entry.getKey(), body);
        }
        for (final Map.Entry<String, CooldownSettings.SnapshotPolicy> entry
            : this.csettings.repoNameSnapshotOverrides().entrySet()) {
            if (repoNames.containsKey(entry.getKey())) {
                continue;
            }
            encodeSnapshotPolicy(entry.getValue()).ifPresent(j ->
                repoNames.put(entry.getKey(), new JsonObject().put("snapshots", j))
            );
        }
        if (!repoNames.isEmpty()) {
            snap.put("repo_names", repoNames);
        }
        return snap;
    }

    /**
     * Extract the per-request client IP from the routing context, in the
     * same order the early {@code /api/v1/*} trace handler uses:
     * {@code X-Forwarded-For} (first entry) → {@code X-Real-IP} → the
     * TCP remote address.
     *
     * @param ctx Vert.x routing context (never null)
     * @return Client IP, or {@code null} when no address can be determined
     */
    private static String clientIp(final RoutingContext ctx) {
        final io.vertx.core.http.HttpServerRequest req = ctx.request();
        String hint = req.getHeader("X-Forwarded-For");
        if (hint != null && hint.contains(",")) {
            hint = hint.substring(0, hint.indexOf(',')).trim();
        }
        if (hint == null || hint.isBlank()) {
            hint = req.getHeader("X-Real-IP");
        }
        if (hint == null || hint.isBlank()) {
            final io.vertx.core.net.SocketAddress remote = req.remoteAddress();
            if (remote != null) {
                hint = remote.host();
            }
        }
        return hint != null && !hint.isBlank() ? hint : null;
    }
}
