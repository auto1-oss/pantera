-- V158: a file-proxy's cooldown records are named by the file.
--
-- Up to 2.2.20 a file-proxy asked cooldown about a file as its path with the
-- placeholder version 'latest', so its blocks, the admin cooldown list, the
-- refusal text and the audit record all said 'latest'. From 2.2.21 the
-- version is the file name, the last segment of the path
-- ('/tools/cli-1.0.tar.gz' -> 'cli-1.0.tar.gz').
--
-- The live rows a file-proxy left are renamed the same way, so a block still
-- blocks and a manual unblock (an INACTIVE row, V144) still holds once
-- 2.2.21 asks for the file by its name. Its history is renamed too, so the
-- admin history names each file one way. A file-proxy row never had another
-- version, so the new name cannot meet an existing row; the NOT EXISTS keeps
-- the unique key safe all the same. Rows of every other type are left alone.

UPDATE artifact_cooldowns c
   SET version = regexp_replace(c.artifact, '^.*/', '')
 WHERE c.repo_type = 'file-proxy'
   AND c.version = 'latest'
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
