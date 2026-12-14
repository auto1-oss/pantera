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
package com.auto1.pantera.auth;

import org.apache.commons.codec.digest.DigestUtils;
import org.mindrot.jbcrypt.BCrypt;

/**
 * Stored form of a password that a {@code security/users} file gives as its
 * SHA-256 digest ({@code type: sha256}): {@link #MARK} followed by a bcrypt
 * hash of the digest. The database never holds the bare digest, a hash
 * weaker than bcrypt, and the password whose digest the file holds signs
 * in, not the digest itself.
 *
 * @since 2.2.21
 */
public final class Sha256Bcrypt {

    /**
     * Mark ahead of the bcrypt hash. A bcrypt hash starts with {@code $2}
     * and a bare digest is hex, so neither is ever read as this form.
     */
    public static final String MARK = "{sha256-bcrypt}";

    /**
     * Utility class.
     */
    private Sha256Bcrypt() {
    }

    /**
     * Stored form of a digest.
     * @param digest Hex SHA-256 digest of the password, as the file holds it
     * @return Stored form
     */
    public static String of(final String digest) {
        return Sha256Bcrypt.marked(BCrypt.hashpw(digest, BCrypt.gensalt()));
    }

    /**
     * Stored form of a bcrypt hash that was made of a digest.
     * @param bcrypt Bcrypt hash of the digest
     * @return Stored form
     */
    public static String marked(final String bcrypt) {
        return Sha256Bcrypt.MARK + bcrypt;
    }

    /**
     * Whether a stored password has this form.
     * @param stored Stored password
     * @return True for this form
     */
    public static boolean is(final String stored) {
        return stored.startsWith(Sha256Bcrypt.MARK);
    }

    /**
     * Whether a stored password of this form accepts a password.
     * @param stored Stored password
     * @param pass Password
     * @return True when the stored form is that of the password's digest
     */
    public static boolean accepts(final String stored, final String pass) {
        return Sha256Bcrypt.holds(stored, DigestUtils.sha256Hex(pass));
    }

    /**
     * Whether a stored password of this form was made of a digest.
     * @param stored Stored password
     * @param digest Hex SHA-256 digest, as a file holds it
     * @return True when the stored form is that of the digest
     */
    public static boolean holds(final String stored, final String digest) {
        return Sha256Bcrypt.is(stored)
            && BCrypt.checkpw(digest, stored.substring(Sha256Bcrypt.MARK.length()));
    }
}
