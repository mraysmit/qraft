# Qraft configuration review, 2026-12-30

Static review of production code at `dc97d8a`, the configuration reference, existing tests and Docker
examples. No test or deployment was run for this review. Java locations below are relative to
[`dev/mars/qraft`](../src/main/java/dev/mars/qraft/).

## How settings reach the process

Both modes use `common/config/ConfigFileResolver.java:42–71`. The first applicable source wins in this
order — `--config`, the JVM property `qraft.config`, `config/<mode>.json`, then `/etc/qraft/<mode>.json`.
The property locates the file. No application setting read from an environment variable was found.
Compose variables control deployment details such as published ports.

Shared parsing in `common/config/JsonSettings.java` rejects duplicate JSON keys, placeholders and
unsupported versions. The mode-specific parsers declare the allowed keys, defaults and validation.
Server mode uses `server/config/AppConfig.java` and reports settings through
`GET /v1/operator/configuration`. Client mode uses `client/config/ClientConfiguration.java` and reports
a subset through `GET /v1/client/self`. The [configuration reference](../docs/CONFIGURATION.md)
documents these differences. The [project standards](../docs/PROJECT_STANDARDS.md#5-configuration)
require invalid configuration to fail before runtime resources open.

I traced the server's HTTP bind, Raft timing, worker and queue sizes, snapshots, storage, membership,
health expiry, telemetry, TLS, audit rotation and UI settings into startup. Client listener, catalog
scope, upstream URLs, heartbeat, retry and contact-freshness settings also reach their consumers.
The findings below concern specific gaps in validation, timing and reporting.

## Fix first

### 1. Raft member names can change after validation

`server/config/AppConfig.java:816–829` trims IDs while inserting them into a map. The JSON keys
`"east"` and `" east "` are distinct to duplicate detection. The second entry overwrites the first,
and a two-entry list can become a single member before the cluster-size checks. Also, IDs containing
`=` are accepted. `raft/RaftNode.java:808–809` writes `name=address` and
`raft/ClusterBootstrap.java:95–97` reads the name up to the first equals sign.

Test that both cases are refused before opening storage. Retain the existing bootstrap format.
The reference at §2.3 also says document order determines contact order. The runtime sorts by name
(`RaftNode.java:516–517`) and starts peer descriptions concurrently (`ClusterBootstrap.java:95–109`).
Correct the description and retain deterministic ordering.

### 2. Raft addresses assume a single colon

The same parser accepts any non-blank address. `raft/GrpcRaftTransport.java:656–658` splits on
every colon and uses only the first two fields. A missing port fails late, `host:9080:extra` loses
its suffix, and `[::1]:9080` cannot be parsed. Test configuration and transport together for hostnames,
IPv4, bracketed IPv6, missing and out-of-range ports and extra fields. Preserve the documented
single-server ephemeral port case. An advertised address can differ from a local bind address.

### 3. Client HTTP and DNS can compete for one TCP socket

`client/config/ClientConfiguration.java:416–456` checks the HTTP port but has no check for the same
nonzero DNS port on the same address. DNS defaults to the client bind address. The client opens HTTP
first (`client/QraftClient.java:290–313`), then DNS binds TCP and UDP
(`common/dns/DnsServer.java:129–133`). Check known collisions before starting either listener.
Cover identical addresses, wildcard overlap, distinct addresses and independent port-zero selections.

## Resolve the timing contracts

| Setting | Behaviour and impact | Verification |
| --- | --- | --- |
| `catalog.registrationRetryMinMs` | The reference promises a minimum. Equal jitter in `client/catalog/ServerRetryPolicy.java:46–57` starts at half the initial value. With the default 250 ms the first delay is 125–250 ms. | `ServerRetryPolicyTest.java:37–46` explicitly expects 50 ms for a minimum of 100 ms. Decide whether to preserve the tested behaviour and document the starting value, or enforce the published floor. Check equal bounds as well. |
| `servers.requestTimeoutMs` and DNS | HTTP applies the configured timeout per attempt. Client DNS imposes a separate five-second total limit in `client/QraftClient.java:191–198,310–311` and `common/dns/DnsResolver.java:107–109,217–218`. A slow first server can consume the whole DNS budget before the second can answer. Server DNS has its own five-second limit. | Test a delayed first server followed by a healthy server. Specify the overall DNS budget and how it is shared across attempts. Document it even if it stays fixed. |
| `client.shutdownTimeoutMs` | Departure and subsequent termination each receive the full timeout in `client/QraftClient.java:371–379,406–407,442–443`. `client/Quiescence.java:47–51` starts a fresh deadline. Two 30-second waits are possible with the default. | Test a slow departure followed by delayed termination. Clarify the total budget and preserve directory ownership until cleanup is safe. |

## Reporting and deployment

- **Configured and bound ports.** With `client.httpPort=0`, `LocalClientRoutes.java:184` reports the
  configured zero. The actual port is available through the runtime. The reference at §3.1 says the
  client registers that port, but `client/catalog/HttpCatalogClient.java:763–775` sends the node address,
  datacenter, region and metadata without an HTTP port. Keep configured values distinct from bound
  addresses. Correct the registration claim. Also check how callers discover client DNS on port zero.
  `runtime/QraftRuntimeApplication.java:74–78` reports HTTP only for client mode.
- **Published URLs.** [Docker instructions](../docker/README.md) support `PUBLISHED_PORT=0`.
  `docker/start.ps1:11,18–20`, `docker/start.sh:13,19` and `docker/start-quick.ps1:54–60` still print
  fixed URLs. Read the published mappings after startup. A single fixed nonzero override is shared
  by multiple services in the cluster examples and can produce host-port conflicts.
- **Container defaults.** `docker/docker-entrypoint.sh:4` fixes the JVM heap at 128 MiB initial and
  512 MiB maximum. Both observability Compose examples set fixed Grafana administrator credentials
  and enable anonymous viewing. Keep these examples clearly scoped to development and supply
  deployment-specific credentials separately.

## Constants to keep visible

- The configured promotion lag and the fixed health lag have distinct documented meanings.
  `raft/RaftNode.java:1383,1436,2514` uses 250 entries for health and the configured threshold
  for promotion. A server can meet one test and fail the other. Keep both meanings explicit.
- The HTTP Raft wait is five seconds, the gRPC round trip ten seconds, and the three command-line
  request timeouts thirty seconds. These are separate from election and heartbeat settings.
  `server/QraftServerService.java:82–93` also sets fixed intervals for session and ACL expiry,
  bootstrap retries and background proposals. Document these together before adding new settings.
- `client/config/ClientConfiguration.java:151–175,361–383` repeats file defaults in the builder.
  The omitted advertised address already differs between file loading and a direct builder.
  Check both entry points before consolidating defaults. The three command-line classes also repeat
  the same loopback endpoint and timeout.
- `src/main/resources/logback.xml` fixes ordinary log levels and file retention separately from audit
  rotation. `src/main/ui/src/live.tsx:37–41` fixes polling and retry at five seconds and blocking reads
  at thirty seconds. `views/SessionChanges.tsx:32–34,85` repeats server session limits and the default
  delay. Compare these against the HTTP contract in tests.
- The localhost clusters on ports 8001–8005 in `raft/RaftClusterConfig.java:132–154` are test
  factories in the production source tree. No runtime call site was found. They do not select the
  peers for normal server startup.
