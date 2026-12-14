# Streaming Downloads

> **Guide:** User Guide | **Section:** Streaming Downloads

This page describes how Pantera handles mid-download client disconnects. As of v2.2.0, the behavior is transparent and requires no client-side configuration -- it is documented here for operators and advanced users who want to understand what happens.

---

## Client Disconnect Propagation

When your HTTP client closes the connection mid-response (Ctrl+C, timeout, network hiccup), Pantera propagates the cancel signal end-to-end:

1. Pantera's HTTP server observes the close on the client socket.
2. The in-flight response pipeline is cancelled.
3. If the response was being streamed from an upstream registry (Maven Central, npm registry, etc.), Pantera also cancels the upstream fetch.
4. Any temporary files or open streams created for the request are released.

**No client-side action is needed.** Standard clients (curl, Maven, npm, pip, etc.) all signal the disconnect through normal TCP close; Pantera picks it up from there.

---

## Why This Matters

Before v2.2.0, a mid-download disconnect caused Pantera to keep pulling bytes from the upstream into a dead socket until the upstream organically errored or completed. That behavior wasted upstream bandwidth, held file descriptors on the Pantera side, and -- for very large artifacts -- could hold significant RAM.

Cancelling clients used to cost Pantera real resources; now they cost nothing.

---

## Edge Cases

- **Partial-download caches.** If a cache-miss download is cancelled mid-write, the temp file is deleted and the cache slot remains empty. The next client request will trigger a fresh upstream fetch. No partial artifact is ever committed to the cache.
- **Shared in-flight fetches.** When multiple clients request the same artifact at the same time, Pantera coalesces them into a single upstream fetch (see `SingleFlight`). A single client cancelling does NOT cancel the coalesced fetch -- the remaining clients still receive the response. Only when every subscribed client cancels does the upstream fetch get cancelled.
- **HTTP/3 uploads.** An upload over HTTP/3 is handled as on HTTP/1.1 and HTTP/2: a body declared smaller than `PANTERA_BODY_BUFFER_THRESHOLD` (1 MiB by default) is read whole first, and a larger one is streamed to the repository as it arrives and is never held in memory whole. The request-size limit is the same as on HTTP/1.1 and HTTP/2; see [HTTP/3 Protocol Support](../configuration-reference.md#26-http3-protocol-support).

---

## Related Pages

- [Response Headers](response-headers.md) -- Pantera's custom response headers.
- [Error Reference](error-reference.md) -- 5xx fault tags.
- [Troubleshooting](troubleshooting.md) -- Client-side issue catalogue.
