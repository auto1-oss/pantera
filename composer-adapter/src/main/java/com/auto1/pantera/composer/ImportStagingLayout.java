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
package com.auto1.pantera.composer;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.misc.Jsonp;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import javax.json.JsonObject;
import javax.json.JsonObjectBuilder;

/**
 * Import staging layout for Composer packages - matches NPM pattern.
 * 
 * <p>During bulk imports, stores each version in its own file to avoid lock contention:</p>
 * <pre>
 * .versions/
 *   └── vendor-package/
 *       ├── 1.0.0.json
 *       ├── 1.0.1.json
 *       └── 2.0.0-beta.json
 * </pre>
 * 
 * <p>After import completes, use {@link ComposerImportMerge} to consolidate these into
 * the standard p2/ layout:</p>
 * <pre>
 * p2/
 *   └── vendor/
 *       └── package.json  (contains all versions)
 * </pre>
 * 
 * <p><b>IMPORTANT:</b> This is ONLY used during imports. Normal package uploads use
 * {@link SatisLayout} directly, which provides immediate availability.</p>
 * 
 * @since 1.18.14
 */
public final class ImportStagingLayout {

    /**
     * Storage.
     */
    private final Storage storage;

    /**
     * Ctor.
     *
     * @param storage Storage
     * @param baseUrl Base URL for the repository (reserved for future absolute-URL rewrites in staged metadata)
     */
    public ImportStagingLayout(final Storage storage, final Optional<String> baseUrl) { // NOPMD UnusedFormalParameter - public API; baseUrl is reserved for upcoming absolute-URL rewriting in staged dist metadata
        this.storage = storage;
    }

    /**
     * Add package version to import staging area.
     * Each version gets its own file - NO locking needed.
     * 
     * @param pack Package to add
     * @param version Version to add (required for imports)
     * @return Completion stage
     */
    public CompletionStage<Void> stagePackageVersion(
        final Package pack,
        final Optional<String> version
    ) {
        if (version.isEmpty()) {
            return CompletableFuture.failedFuture(
                new IllegalArgumentException("Version is required for import staging")
            );
        }
        
        return pack.name().thenCompose(packageName -> {
            final String versionStr = version.get();
            
            // Create per-version file: .pantera-import/composer/vendor/package/version.json
            final Key versionKey = this.versionStagingKey(packageName.string(), versionStr);
            
            return pack.json().thenCompose(packageJson -> {
                // Add UID if not present (required by Composer v2)
                final JsonObjectBuilder versionWithUid = Jsonp.PROVIDER.createObjectBuilder(packageJson);
                if (!packageJson.containsKey("uid")) {
                    versionWithUid.add("uid", java.util.UUID.randomUUID().toString());
                }
                
                // Build per-version metadata: {packages: {vendor/package: {version: {...}}}}
                final JsonObject perVersionMetadata = Jsonp.PROVIDER.createObjectBuilder()
                    .add("packages", Jsonp.PROVIDER.createObjectBuilder()
                        .add(packageName.string(), Jsonp.PROVIDER.createObjectBuilder()
                            .add(versionStr, versionWithUid.build())
                        )
                    )
                    .build();
                
                final byte[] bytes = perVersionMetadata.toString().getBytes(StandardCharsets.UTF_8);
                
                // NO locking - each version writes to its own file
                return this.storage.save(versionKey, new Content.From(bytes));
            });
        }).toCompletableFuture();
    }

    /**
     * Get key for per-version staging file.
     * 
     * <p>Matches NPM pattern: .versions/vendor-package/version.json</p>
     * 
     * @param packageName Full package name (e.g., "vendor/package")
     * @param version Version string (ALREADY sanitized by MetadataRegenerator)
     * @return Key to .versions/vendor-package/version.json
     */
    private Key versionStagingKey(final String packageName, final String version) {
        // Version is already sanitized by MetadataRegenerator.sanitizeVersion()
        // Just ensure filename safety for filesystem (no additional changes to version itself)
        final String safeFilename = version
            .replaceAll("[/\\\\:]", "-");  // Only replace path separators for filename safety
        
        // Convert vendor/package to vendor-package for directory name (like NPM)
        final String packageDir = packageName.replace("/", "-");
        
        return new Key.From(
            ".versions",
            packageDir,
            safeFilename + ".json"
        );
    }
}
