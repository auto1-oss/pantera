# Deployment behind an NLB

> **Guide:** Admin Guide | **Section:** Deployment behind an NLB

When Pantera sits behind a Layer-4 load balancer (AWS NLB, HAProxy in TCP mode, any other PROXY-protocol-v2 forwarder), the listener sees the LB's IP on every connection -- not the real client IP. The standard fix is PROXY protocol, which the LB prepends as a small prelude on every new connection.

---

## HTTP/1 and HTTP/2

The Vert.x-served HTTP/1 + HTTP/2 listeners already honor the `meta.http_server.use-proxy-protocol` YAML flag. See [Configuration Reference](../configuration-reference.md) for the setting.

---

## HTTP/3

HTTP/3 runs over QUIC (UDP). PROXY protocol is TCP-only: a UDP load balancer, including an AWS NLB, passes datagrams untouched and sends no PROXY prelude. To see real client addresses on HTTP/3, enable **client IP preservation** on the NLB's UDP target group, so the QUIC peer Pantera sees is the client.

HTTP/3 always records the QUIC connection's address. `X-Forwarded-For` and `X-Real-IP` are never read on HTTP/3, even with `trust_forwarded_headers` on. Without client IP preservation every HTTP/3 request shows the load balancer's address.

The NLB listener for HTTP/3 is a **UDP** listener on the repository's `port`, forwarding to the same UDP port on the targets; QUIC carries its own TLS, so the NLB does not terminate it. An NLB keeps all datagrams of one flow on one target, which a QUIC connection needs. Allow UDP on that port in the targets' security group. See [HTTP/3 Protocol Support](../configuration-reference.md#26-http3-protocol-support).

Leave `PANTERA_HTTP3_PROXY_PROTOCOL` unset (default `false`) unless something in front of the listener actually sends a PROXY prelude. When `true`, Pantera prepends Jetty's `ProxyConnectionFactory` and logs `event.action=http3_proxy_protocol_enabled`; behind a UDP load balancer that sends no prelude, every HTTP/3 connection then fails at the prelude parse. There is no YAML equivalent.

---

## Checklist for NLB deployments

1. NLB target-group protocol is TCP (Layer 4). Termination of TLS happens inside Pantera, not the LB.
2. NLB is configured to send PROXY v2 on every target connection (target-group attribute `proxy_protocol_v2.enabled=true` on AWS NLB).
3. For HTTP/1 + HTTP/2: set `meta.http_server.use-proxy-protocol: true` in `pantera.yml`.
4. For HTTP/3: a UDP listener and UDP target group on the repository's `port`, with client IP preservation on; PROXY protocol is TCP-only, so leave `PANTERA_HTTP3_PROXY_PROTOCOL` off. Raise `net.core.rmem_max` to at least `7340032` on the targets (the hosts or nodes, not the container), or some clients now and then leave a request unfinished when many connections transfer at once (70 at once in our tests: curl with OpenSSL's QUIC a download that stalls or a connection it breaks off, Jetty's HTTP/3 client an upload that does not finish in time; see [UDP receive buffer](../configuration-reference.md#26-http3-protocol-support)).
5. Verify access logs now show real client IPs (`client.ip` in the ECS JSON line), not the LB's IP.

---

## Related Pages

- [High Availability](high-availability.md) -- Multi-node cluster layout.
- [Environment Variables](environment-variables.md#http-3) -- `PANTERA_HTTP3_*` reference.
