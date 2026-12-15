# Design: harden search privacy

## Tor routing without DNS leaks

OkHttp resolves the destination with its `Dns` before connecting, and Android's built-in SOCKS
support has resolved names locally on some versions. So SearchMob does SOCKS5 itself:

- `RoutingDns`: with Tor on, returns a placeholder address in `240.0.0.0/8` (reserved, never routed)
  that carries the hostname, instead of asking the system resolver. The low bytes vary by host so
  OkHttp's connection coalescing never treats two hosts as the same address.
- `RoutingSocket`: on `connect`, with Tor on (or for any placeholder address), it connects to the
  proxy and performs the RFC 1928 handshake with RFC 1929 username/password auth and a CONNECT by
  domain name (ATYP 3). A placeholder is never dialled directly, so turning Tor off mid-request
  cannot leak.
- `RoutingProxySelector`: with Tor on, ignores a system HTTP proxy so the socket sees the real
  destination.
- `RoutingGuardInterceptor`: a network interceptor that refuses any request over a connection that
  was not made through Tor while Tor is on (for example a direct connection still in use when the
  setting changed). Idle pooled connections are evicted on every routing change.

## Circuit isolation

Tor isolates streams by SOCKS credentials (`IsolateSOCKSAuth`, on by default). Username = the
destination host; password = an isolation token. A search gets a fresh token, so its streams use
circuits no earlier search used and each engine sees a different exit. Long-lived clients (update
check, suggestions, thumbnails, summary) share a token that rotates every 10 minutes, Tor's default
circuit lifetime, and on every routing change.

## Startup ordering

The saved setting lives in DataStore and is read asynchronously. `SearchMobApplication.onCreate`
calls `NetworkRouting.SHARED.holdUntilConfigured()` before anything else, so connections wait (up to
10 s, then fail) until the stored value is applied. A search during startup can never leave directly
when the user chose Tor.

## Per-search session

`PrivateSession.open(base)` derives a client with a new `ConnectionPool` and a new `SSLContext`
(platform default trust manager, loaded once). The pool is evicted when the search ends. Cost: a TCP
and TLS handshake per engine per search. With Tor on, connect/read/call timeouts and the aggregator's
per-engine deadline rise to 15/15/20/20 s.

## Limits

- Tor exits are public; several engines rate-limit or block them, so Tor searches may return fewer
  results.
- The User-Agent pool does not match the TLS fingerprint of Android's TLS stack; an engine that
  compares them can still tell these are not browsers.
- Brave/Kagi/Mojeek API keys identify the account no matter how traffic is routed.
