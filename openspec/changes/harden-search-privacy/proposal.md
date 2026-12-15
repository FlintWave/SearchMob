## Why

SearchMob strips cookies, the referrer, and identifiers from every request and rotates the
User-Agent, and the docs described this as a "privacy proxy" that leaves engines with "no
information tying [a search] to the user". That overstates it. The engine still sees the device's IP
address, the query, and the timing; it can fingerprint the TLS handshake whatever the User-Agent
says; a kept-alive connection or a resumed TLS session lets it link one search to the next even
across an IP change; and the local DNS resolver sees every engine hostname.

The only way an on-device app can hide the IP address from the engines is to send traffic through
someone else's network. Tor is the one option that needs no account and no trust in a single
operator, and on Android it is available through Orbot's local SOCKS proxy (the same approach
SearXNG documents for `using_tor_proxy`).

## What Changes

- **Optional Tor routing (off by default).** A setting, in the app and on the served Settings page,
  that sends every outbound request through a local SOCKS5 proxy (Orbot, `127.0.0.1:9050`). The
  destination is always named by hostname so Tor resolves it at the exit (no local DNS). Each search
  uses its own Tor circuits (SOCKS username/password stream isolation), and each engine host its own.
  Routing fails closed: if the proxy is not answering, requests fail rather than going direct.
- **Per-search network session.** Each search runs on a fresh connection pool and TLS context, so no
  kept-alive connection or TLS session ticket links consecutive searches.
- **Smaller leaks closed.** Coil's image disk cache is off (a cached thumbnail is a plaintext record
  of a search outside the encrypted vault); more ad-click and email-campaign tracking parameters are
  stripped from result links; proxy/origin headers that can carry an address are stripped.
- **Honest wording.** README, F-Droid description, SECURITY, ROADMAP, and the in-app About and
  Settings text stop calling SearchMob a privacy proxy or private search, and say plainly what the
  engines can still see and how Tor or a VPN changes that.

Not included: query obfuscation (decoy queries are distinguishable by classifiers and add load to
small engines), Oblivious HTTP (no engine offers a gateway), and in-app DNS-over-HTTPS (moves DNS
trust to another provider; Tor routing removes local DNS entirely).

## Capabilities

### Modified Capabilities
- `search-privacy-proxy`: the identifier requirement no longer claims requests are unlinkable to the
  user; adds per-search connection/TLS isolation and optional fail-closed Tor routing with circuit
  isolation.

## Impact

- `engine/http`: `NetworkRouting`, `RoutingSockets` (DNS, proxy selector, SOCKS5 socket, guard),
  `PrivateSession`; `HttpClientFactory` installs routing on every client.
- `engine/MetaSearchResultProvider`: each search opens a `PrivateSession`; longer deadlines with Tor.
- Preferences, in-app Settings, served Settings: a `tor_routing_enabled` toggle.
- Strings in all shipped locales.
