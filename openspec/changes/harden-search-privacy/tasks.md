# Tasks: harden search privacy

## Routing

- [x] `engine/http/NetworkRouting.kt`: routing state, isolation tokens, pool registry, startup hold.
- [x] `engine/http/RoutingSockets.kt`: placeholder DNS, proxy selector, SOCKS5 socket, fail-closed guard.
- [x] `engine/http/HttpClientFactory.kt`: install routing on every client.
- [x] `engine/http/PrivateSession.kt`: per-search pool, TLS context, isolation token, Tor deadlines.
- [x] `engine/MetaSearchResultProvider.kt`: run each search in a `PrivateSession`.

## Settings

- [x] `tor_routing_enabled` preference, in-app toggle, served Settings toggle.
- [x] `SearchMobApplication`: hold connections until the setting is applied, then follow it.
- [x] Strings in all shipped locales.

## Smaller leaks

- [x] Coil disk cache disabled.
- [x] Additional tracking parameters stripped from result links.
- [x] Proxy/origin headers stripped.

## Docs

- [x] README, F-Droid metadata, SECURITY, ROADMAP, About/Settings strings reworded.

## Tests

- [x] Fake SOCKS5 proxy: hostname sent with ATYP 3, isolation credentials, fail closed, guard,
      per-session tokens, startup hold.
- [x] Tracking params, header stripping, served Settings toggle.
