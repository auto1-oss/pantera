# Deployment behind an NLB

> **Guide:** Admin Guide | **Section:** Deployment behind an NLB

When Pantera sits behind a Layer-4 load balancer (AWS NLB, HAProxy in TCP mode, any other PROXY-protocol-v2 forwarder), the listener sees the LB's IP on every connection -- not the real client IP. The standard fix is PROXY protocol, which the LB prepends as a small prelude on every new connection.

---

## HTTP/1 and HTTP/2

The Vert.x-served HTTP/1 + HTTP/2 listeners already honor the `meta.http_server.use-proxy-protocol` YAML flag. See [Configuration Reference](../configuration-reference.md) for the setting.

---

## Checklist for NLB deployments

1. NLB target-group protocol is TCP (Layer 4). Pantera's repository listeners (the main port and every repository `port`) serve cleartext HTTP/1.1 and HTTP/2 and terminate no TLS: terminate it on the NLB, with a TLS listener forwarding to the TCP target group, and set `client_base_scheme` to `https` so the links Pantera writes say `https` (see [Client-facing base URL settings](../configuration-reference.md#client-facing-base-url-settings-auth_settings-table)).
2. NLB is configured to send PROXY v2 on every target connection (target-group attribute `proxy_protocol_v2.enabled=true` on AWS NLB).
3. For HTTP/1 + HTTP/2: set `meta.http_server.use-proxy-protocol: true` in `pantera.yml`.
4. Verify access logs now show real client IPs (`client.ip` in the ECS JSON line), not the LB's IP.

---

## Related Pages

- [High Availability](high-availability.md) -- Multi-node cluster layout.
