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

/**
 * Names of Terraform artifacts, one spelling for every use: cooldown blocks
 * and unblocks, storage keys, the rows of the search index and the links of
 * the answers. Registry
 * namespaces, types, names and providers are case-insensitive, so they are
 * kept in lower case: {@code HashiCorp/AWS} and {@code hashicorp/aws} are one
 * provider, with one cooldown block.
 *
 * @since 2.2.21
 */
final class TerraformArtifact {

    /**
     * Ctor.
     */
    private TerraformArtifact() {
    }

    /**
     * Name of a provider.
     *
     * @param ns Namespace
     * @param type Type
     * @return {@code <ns>/<type>} in lower case
     */
    static String provider(final String ns, final String type) {
        return TerraformArtifact.lower(ns) + "/" + TerraformArtifact.lower(type);
    }

    /**
     * Name of a module.
     *
     * @param ns Namespace
     * @param name Name
     * @param provider Provider
     * @return {@code <ns>/<name>/<provider>} in lower case
     */
    static String module(final String ns, final String name, final String provider) {
        return TerraformArtifact.lower(ns) + "/" + TerraformArtifact.lower(name) + "/"
            + TerraformArtifact.lower(provider);
    }

    /**
     * File name of a provider package, as this repository serves it.
     *
     * @param type Type
     * @param version Version
     * @param os Operating system
     * @param arch Architecture
     * @return {@code terraform-provider-<type>_<version>_<os>_<arch>.zip}, the
     *  type in lower case
     */
    static String providerPackage(
        final String type, final String version, final String os, final String arch
    ) {
        return String.format(
            "terraform-provider-%s_%s_%s_%s.zip", TerraformArtifact.lower(type), version, os, arch
        );
    }

    /**
     * File name of the {@code SHA256SUMS} of a provider version, as this
     * repository serves it.
     *
     * @param type Type
     * @param version Version
     * @return {@code terraform-provider-<type>_<version>_SHA256SUMS}, the type
     *  in lower case
     */
    static String providerShasums(final String type, final String version) {
        return String.format(
            "terraform-provider-%s_%s_SHA256SUMS", TerraformArtifact.lower(type), version
        );
    }

    /**
     * File name of the signature of the {@code SHA256SUMS} of a provider
     * version, as this repository serves it.
     *
     * @param type Type
     * @param version Version
     * @return {@code terraform-provider-<type>_<version>_SHA256SUMS.sig}, the
     *  type in lower case
     */
    static String providerSignature(final String type, final String version) {
        return TerraformArtifact.providerShasums(type, version) + ".sig";
    }

    /**
     * Directory of a provider version under the repository: the prefix of
     * the storage keys of its files and the path prefix of its row in the
     * search index, shared by the packages of every platform.
     *
     * @param ns Namespace
     * @param type Type
     * @param version Version
     * @return {@code providers/<ns>/<type>/<version>}, namespace and type in
     *  lower case
     */
    static String providerDirectory(final String ns, final String type, final String version) {
        return String.join(
            "/", "providers", TerraformArtifact.lower(ns), TerraformArtifact.lower(type), version
        );
    }

    /**
     * Directory of a module under the repository: the prefix of the storage
     * keys of its archives and the path prefix of its rows in the search
     * index.
     *
     * @param ns Namespace
     * @param name Name
     * @param provider Provider
     * @return {@code modules/<ns>/<name>/<provider>}, in lower case
     */
    static String moduleDirectory(final String ns, final String name, final String provider) {
        return "modules/" + TerraformArtifact.module(ns, name, provider);
    }

    /**
     * Lower case.
     *
     * @param text Text
     * @return Text in lower case
     */
    private static String lower(final String text) {
        return text.toLowerCase(Locale.ROOT);
    }
}
