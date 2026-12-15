## MODIFIED Requirements

### Requirement: Outbound requests carry no referrer or user identifier
Every outbound request SHALL omit the `Referer` header and SHALL carry no user, device, or install
identifier added by the app. This does not hide the network address the request comes from, the
query, or its timing; user-facing text SHALL NOT describe requests as anonymous or untraceable.

#### Scenario: No referrer is sent
- **WHEN** any engine adapter makes an upstream request
- **THEN** the outbound request contains no `Referer` header

#### Scenario: No user or device identifier is sent
- **WHEN** any engine adapter makes an upstream request
- **THEN** the request includes no user id, device id, install id, or other identifier in its headers
  or query parameters

#### Scenario: Address-carrying headers are stripped
- **WHEN** a request carries `Forwarded`, `Via`, `X-Forwarded-For`, `X-Real-IP`, `True-Client-IP`,
  `Client-IP`, or `Origin`
- **THEN** none of them reaches the upstream

## ADDED Requirements

### Requirement: Searches do not share connections or TLS sessions
Each search SHALL run on its own connection pool and TLS context, discarded when the search ends, so
that no kept-alive connection or resumed TLS session links one search to another.

#### Scenario: A search gets a fresh session
- **WHEN** two searches run one after the other
- **THEN** the second opens new connections with a new TLS context rather than reusing the first's

### Requirement: Optional Tor routing fails closed
The system SHALL offer a setting, off by default, that routes every outbound request through a local
Tor SOCKS5 proxy. While it is on, the destination SHALL be sent to the proxy by hostname and SHALL NOT
be resolved by the device, and a request SHALL fail rather than connect directly when the proxy is
unavailable. Until the saved setting is loaded at startup, connections SHALL wait for it.

#### Scenario: Hostname goes to the proxy
- **WHEN** Tor routing is on and an engine request is made
- **THEN** the proxy receives a SOCKS5 CONNECT naming the hostname, and no local DNS lookup is made

#### Scenario: Proxy not running
- **WHEN** Tor routing is on and nothing listens on the proxy port
- **THEN** the request fails and the destination receives nothing

#### Scenario: Connection opened before Tor was switched on
- **WHEN** a direct connection is still in use when Tor routing is switched on
- **THEN** no further request is sent over it

### Requirement: Tor streams are isolated per search and per engine
While Tor routing is on, each search SHALL use SOCKS credentials no earlier search used, and each
destination host SHALL use different credentials from the others, so Tor puts them on separate
circuits.

#### Scenario: New search, new circuits
- **WHEN** two searches run with Tor routing on
- **THEN** their SOCKS passwords differ, and within one search each host's SOCKS username differs
