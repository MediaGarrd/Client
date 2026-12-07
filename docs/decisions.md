# Decision Log

Decisions made by the project owner. Entries are never silently changed. A replaced decision is marked superseded and points to its replacement.

## 1. Brace expansion for service paths is owned by the Server

- **Date:** 2026-12-06
- **Decision:** Brace expansion for service volume paths (issue #18, for example `/path/to/service/{config,data}`) is implemented in the Server. The Client is updated as if the Server already supports it: UI hints and docs only, with no expansion logic in the Client.
- **Reason:** The Server stores, validates and mounts service paths. Separate work is already adding expansion there.
- **Status:** Decided

## 2. Multi-server support is deferred

- **Date:** 2026-12-06
- **Decision:** Issue #19 (connect the Client to multiple servers) is not part of the v0.1.0rc-patching work. It will be designed as its own task after triage.
- **Reason:** It is a large restructuring of the Client's single-active-server model, and its archive model is undecided. Keeping it out keeps the patch branch small and reviewable before dev and main.
- **Status:** Decided

## 3. Server discovery uses a UDP probe plus an improved port scan

- **Date:** 2026-12-06
- **Decision:** For Server issue #44, "Scan Local Network" first sends a UDP discovery probe that the Server answers, then falls back to the port scan. The scan remembers the last good port and accepts `MEDIAGARRD_SCAN_PORTS` and `MEDIAGARRD_SCAN_SUBNETS`.
- **Reason:** The scan alone only tried three fixed ports on the client's own networks, so it missed servers on other ports and, from a Docker bridge, the whole LAN.
- **Status:** Decided

## 4. The example compose file runs the Client with host networking

- **Date:** 2026-12-06
- **Decision:** `docker-compose.example.yml` runs the Client with `network_mode: host` and no `ports` mapping. A bridge network (or Docker Desktop) is documented as the alternative, with `MEDIAGARRD_SCAN_SUBNETS`.
- **Reason:** On a bridge network the Client only sees Docker's internal network, so "Scan Local Network" cannot find servers on other machines without extra settings.
- **Status:** Decided
