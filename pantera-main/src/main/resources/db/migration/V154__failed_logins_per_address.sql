-- V154__failed_logins_per_address.sql
-- Failed password logins are counted per user name and client address, so
-- that one client guessing a user's password no longer locks the user out
-- for everybody. A row of address '*' is the user-wide row: the second-factor
-- count of the user, and the lock that holds for every address once failures
-- came from several addresses (settings failed_logins_full_lock_enabled and
-- failed_logins_full_lock_addresses, card "Failed logins" in System Settings).
--
-- Rows that exist before the upgrade get address '*': a lock recorded
-- before keeps blocking the user everywhere. The empty address '' is a
-- bucket of its own for a request whose client address is not known.
--
-- The primary key (username, address) serves every query on this table:
-- reads, writes and "distinct addresses of a name" all start with username.
-- The existing idx_login_failures_locked serves the list of locks.
ALTER TABLE login_failures ADD COLUMN IF NOT EXISTS address VARCHAR(64) NOT NULL DEFAULT '*';
ALTER TABLE login_failures DROP CONSTRAINT IF EXISTS login_failures_pkey;
ALTER TABLE login_failures ADD PRIMARY KEY (username, address);
INSERT INTO auth_settings (key, value) VALUES
    ('failed_logins_full_lock_enabled', 'true'),
    ('failed_logins_full_lock_addresses', '3')
ON CONFLICT (key) DO NOTHING;
