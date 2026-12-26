# Runbook — file descriptors running out

**Severity**: warn · **Component**: process · **Alert**: `process_files_open_files / process_files_max_files > 0.8` for 5m
(see [Monitoring](../admin-guide/monitoring.md#alerting-recommendations))

## What it means

Every open file, socket and pipe of the Pantera process takes a file
descriptor, and the operating system limits them per process (`nofile`). At
the limit, opening a file or accepting a connection fails with `EMFILE`
(`Too many open files`).

## Symptoms

- A burst of 5xx answers with `event.reason: file_descriptors_exhausted` on the
  access record.
- `ERROR` records with `event.action: file_descriptors_exhausted` (for example
  "Out of file descriptors reading a cached entry; served as a miss").
- A `WARN` at start with `event.action: file_descriptor_limit_low`: the limit
  is below 65536.

## Check

- The "Open files" and "Used share" panels of the infrastructure dashboard, or:

```promql
max by (instance) (process_files_open_files / process_files_max_files)
```

- The limit the process runs with, from the container start line or a shell in
  the container:

```bash
ulimit -n
```

## Fix

Raise `nofile` in the container definition to at least 65536, then restart:

```yaml
services:
  pantera:
    ulimits:
      nofile:
        soft: 1048576
        hard: 1048576
```

If the open count keeps growing with the limit raised, look for the cause
(many concurrent clients, many open files per request) before raising it again.
