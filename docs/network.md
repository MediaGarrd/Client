# Finding servers on the network

The client can find MediaGarrd servers in three ways.

## Scan Local Network
"Scan Local Network" on the Dashboard first sends a UDP discovery probe, then scans the addresses of the networks the client is attached to.

### UDP discovery
- The client sends a small probe (`MEDIAGARRD-DISCOVER 1 <nonce>`) to UDP port `38472` (`MEDIAGARRD_DISCOVERY_PORT`): as a broadcast on every non-virtual interface and to `255.255.255.255`, and, when `MEDIAGARRD_SCAN_SUBNETS` is set, directly to every host of those subnets.
- A server answers with its scheme and port. The client only accepts answers that echo its random nonce, takes the server's address from the answer's source address, and then checks that address with `GET /api/v1/health`. If the advertised port does not answer, it tries the usual ports on that address.
- It waits about 1.5 seconds for answers.
- Broadcasts do not leave a Docker bridge network. Run the client (and the server) with `network_mode: host`, or set `MEDIAGARRD_SCAN_SUBNETS` so the probe is sent directly to each host.

### Port scan
- It tries the port of the last server found, `MEDIAGARRD_SERVER_PORT`, any `MEDIAGARRD_SCAN_PORTS`, then `38471`, `8080`, and `80`. The last good port is remembered until the client restarts, and the port of the selected server is used right away.
- An address counts as a MediaGarrd server only if it answers `GET /api/v1/health` like one.
- Networks larger than a `/24` are scanned as the `/24` around the client's own address.
- Networks listed in `MEDIAGARRD_SCAN_SUBNETS` are scanned too (see below).
- Loopback, Docker, VPN, and other virtual interfaces are skipped.
- A scan gives up after 20 seconds.
- Every server it finds is added to Known Servers. Servers that are already known stay in the list, even when the scan does not find them again.

## Connect by IP
"Connect by IP" accepts `<ip>`, `<ip>:<port>`, or an `https://` address such as `https://garrd.example.com`. For an `https://` address the client uses the default port (443) unless you give one, checks only that address, and does not scan ports. The scan of the local network always uses plain HTTP. For a plain address it tries the given port and the common ports above first. If none of them answer, it scans every port from 1024 to 65535 on that host.

## Connecting automatically
Set `MEDIAGARRD_SERVER_IP=<server-ip>` (or `<server-ip>:<port>`, or `https://<host>`) in the client's `environment`. While no server is selected, the client tries that address every few seconds and connects as soon as it answers.

## Docker networking
The example `docker-compose.example.yml` runs the client with `network_mode: host`. The scan then covers your LAN and the UDP broadcast reaches it, and the dashboard listens directly on `CLIENT_PORT` on the host, so there is no `ports` mapping. Keep `CLIENT_PORT` at 1024 or above: the client does not run as root and cannot bind a lower port. If you also use `cap_drop: ALL`, keep `CHOWN`, `SETUID` and `SETGID`, or set `user:` instead (see [settings.md](./settings.md)).

On a bridge network the client only sees its container network, so a scan finds servers on the same host but not on other machines. The same applies to Docker Desktop on macOS and Windows, where host networking is Docker's own VM rather than your LAN. To reach other machines there:
- Set `MEDIAGARRD_SCAN_SUBNETS` to your LAN, for example `192.168.1.0/24`. The client then probes and scans those hosts through the bridge, no broadcast needed. A subnet may be at most a `/22` and at most 2048 hosts are used in total.
- Or use "Connect by IP" or `MEDIAGARRD_SERVER_IP`.

The server's example compose file keeps a bridge network and publishes `38471` (TCP) and `38472/udp`. A client on the host network finds it with the port scan, because `38471` is one of the ports it tries. Unicast probes (via `MEDIAGARRD_SCAN_SUBNETS`) reach a published UDP port, but broadcasts may not, depending on your Docker setup. A server on another port is found if the client has connected to it before, if the port is in `MEDIAGARRD_SCAN_PORTS`, or if the server runs with `network_mode: host` so it answers broadcasts.

## Pairing
Finding a server does not give access to it. Without a token the server's health check only says whether it is healthy and its backup interval; everything else needs the token you get by pairing. See [settings.md](./settings.md).

For HTTPS, see [https.md](./https.md).
