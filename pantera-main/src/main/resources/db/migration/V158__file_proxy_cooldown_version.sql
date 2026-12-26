-- V158: a file-proxy's cooldown records are named by the file.
--
-- Up to 2.2.20 a file-proxy asked cooldown about a file as its path with the
-- placeholder version 'latest', so its blocks, the admin cooldown list, the
-- refusal text and the audit record all said 'latest'. From 2.2.21 the
-- version is the file name, the last segment of the path
-- ('/tools/cli-1.0.tar.gz' -> 'cli-1.0.tar.gz').
--
-- A row that does not block (a manual unblock, INACTIVE since V144, or an
-- older non-ACTIVE status) is copied under the file name and kept under
-- 'latest': 2.2.21 finds the unblock under the file name, and a 2.2.20 node
-- (rolling upgrade, rollback) still finds it under 'latest'. A block (ACTIVE)
-- is renamed, so it still blocks once 2.2.21 asks for the file by its name.
-- The history is renamed, so the admin history names each file one way. A
-- file-proxy row never had another version, so the new name cannot meet an
-- existing row; the NOT EXISTS keeps the unique key safe all the same and
-- makes a second run change nothing. Rows of every other type are left
-- alone.

INSERT INTO artifact_cooldowns (
    repo_type, repo_name, artifact, version, reason, status, blocked_by,
    blocked_at, blocked_until, unblocked_at, unblocked_by, installed_by,
    release_date
)
SELECT c.repo_type, c.repo_name, c.artifact, regexp_replace(c.artifact, '^.*/', ''),
       c.reason, c.status, c.blocked_by, c.blocked_at, c.blocked_until,
       c.unblocked_at, c.unblocked_by, c.installed_by, c.release_date
  FROM artifact_cooldowns c
 WHERE c.repo_type = 'file-proxy'
   AND c.version = 'latest'
   AND c.status <> 'ACTIVE'
   AND regexp_replace(c.artifact, '^.*/', '') <> ''
   AND NOT EXISTS (
       SELECT 1 FROM artifact_cooldowns o
        WHERE o.repo_name = c.repo_name
          AND o.artifact = c.artifact
          AND o.version = regexp_replace(c.artifact, '^.*/', '')
   );

UPDATE artifact_cooldowns c
   SET version = regexp_replace(c.artifact, '^.*/', '')
 WHERE c.repo_type = 'file-proxy'
   AND c.version = 'latest'
   AND c.status = 'ACTIVE'
   AND regexp_replace(c.artifact, '^.*/', '') <> ''
   AND NOT EXISTS (
       SELECT 1 FROM artifact_cooldowns o
        WHERE o.repo_name = c.repo_name
          AND o.artifact = c.artifact
          AND o.version = regexp_replace(c.artifact, '^.*/', '')
   );

UPDATE artifact_cooldowns_history
   SET version = regexp_replace(artifact, '^.*/', '')
 WHERE repo_type = 'file-proxy'
   AND version = 'latest'
   AND regexp_replace(artifact, '^.*/', '') <> '';
