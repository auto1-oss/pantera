-- V155__pgp_keyring_scope.sql
-- PGP keys are kept per scope: 'maven' is the global Maven keyring,
-- 'terraform:<registry host>/<namespace>' a Terraform registry namespace.
-- The first key seen for a scope without a trusted key is pinned as
-- 'trusted' (trust on first use); a different key seen later is stored as
-- 'pending' until an admin approves or drops it. requested_for names what
-- asked for a key on first use.
--
-- Keys stored before this migration become scope 'maven', state 'trusted':
-- the Maven keyring keeps every key it had. A key may now be stored in
-- several scopes, so the unique constraints on key_id_hex and fingerprint
-- alone (the names PostgreSQL gave the inline UNIQUEs of V131) give way to
-- one unique index on (scope, key_id_hex). It serves every query on the
-- table: the lookups of a scope, the Maven lookup and "trusted key in scope".
--
-- pgp_scope_marks says whether a scope allows packages without a
-- signature: 'unsigned_waiting' once an unsigned package was asked for,
-- 'unsigned_allowed' once an admin allows them. Its primary key serves the
-- lookup by scope.
ALTER TABLE pgp_keyring ADD COLUMN IF NOT EXISTS scope VARCHAR(255) NOT NULL DEFAULT 'maven';
ALTER TABLE pgp_keyring ADD COLUMN IF NOT EXISTS state VARCHAR(16) NOT NULL DEFAULT 'trusted';
ALTER TABLE pgp_keyring ADD COLUMN IF NOT EXISTS requested_for TEXT;
ALTER TABLE pgp_keyring DROP CONSTRAINT IF EXISTS pgp_keyring_key_id_hex_key;
ALTER TABLE pgp_keyring DROP CONSTRAINT IF EXISTS pgp_keyring_fingerprint_key;
CREATE UNIQUE INDEX IF NOT EXISTS uq_pgp_keyring_scope_key ON pgp_keyring (scope, key_id_hex);
CREATE TABLE IF NOT EXISTS pgp_scope_marks (
    scope         VARCHAR(255) PRIMARY KEY,
    mark          VARCHAR(24)  NOT NULL,          -- 'unsigned_waiting' | 'unsigned_allowed'
    requested_for TEXT,
    marked_by     VARCHAR(255),
    marked_at     TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
