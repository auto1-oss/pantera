-- V156__terraform_package_pins.sql
-- The SHA-256 sum of a Terraform provider package, pinned the first time a
-- terraform-proxy repository serves the package of a namespace that allows
-- unsigned providers: a later SHA256SUMS that names another sum for the same
-- package is refused. One row per scope ('terraform:<registry host>/<namespace>'),
-- provider ('<namespace>/<type>'), version and platform ('<os>_<arch>');
-- scope, provider, platform and the sum are kept in lower case. The primary
-- key serves every lookup.
CREATE TABLE IF NOT EXISTS terraform_package_pins (
    scope      VARCHAR(255) NOT NULL,
    provider   VARCHAR(255) NOT NULL,
    version    VARCHAR(128) NOT NULL,
    platform   VARCHAR(64)  NOT NULL,
    shasum     CHAR(64)     NOT NULL,
    pinned_at  TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (scope, provider, version, platform)
);
