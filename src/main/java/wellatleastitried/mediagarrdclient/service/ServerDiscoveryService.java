package wellatleastitried.mediagarrdclient.service;

import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import jakarta.annotation.PreDestroy;
import wellatleastitried.mediagarrdclient.MediaGarrdProperties;
import wellatleastitried.mediagarrdclient.protocol.Endpoints;

@Service
public class ServerDiscoveryService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ServerDiscoveryService.class);

    private static final List<Integer> COMMON_PORTS = List.of(38471, 8080, 80);
    private static final List<String> VIRTUAL_INTERFACE_PREFIXES = List.of("docker", "br-", "veth", "virbr", "vmnet", "vboxnet", "cni", "flannel", "cali", "tun", "tap", "wg", "zt", "tailscale");
    private static final int MIN_SCAN_PREFIX_LENGTH = 24;
    private static final int MIN_CONFIGURED_PREFIX_LENGTH = 22;
    private static final int MAX_CONFIGURED_HOSTS = 2048;
    private static final int MAX_SCAN_PORTS = 16;
    private static final int PROBE_LENGTH = 64;
    private static final int MAX_REPLY_LENGTH = 128;
    private static final int MAX_UDP_REPLIES = 32;
    private static final String PROBE_PREFIX = "MEDIAGARRD-DISCOVER 1 ";
    private static final Pattern IPV4_CIDR = Pattern.compile("(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})(?:/(\\d{1,2}))?");
    private static final Duration UDP_WINDOW = Duration.ofMillis(1500);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int FIRST_UNPRIVILEGED_PORT = 1024;
    private static final int MAX_PORT = 65535;
    private static final int HTTPS_PORT = 443;
    private static final int MAX_CONCURRENT_PROBES = 256;
    private static final int MAX_PROBE_BODY = 16 * 1024;
    private static final Duration CONNECT_TIMEOUT = Duration.ofMillis(500);
    private static final Duration HEALTH_TIMEOUT = Duration.ofSeconds(2);
    static final Duration PREFERRED_ATTEMPT_DEADLINE = Duration.ofSeconds(3);
    private static final int ATTEMPT_PENDING = 0;
    private static final int ATTEMPT_RUNNING = 1;
    private static final int ATTEMPT_ABANDONED = 2;
    private static final Duration SCAN_DEADLINE = Duration.ofSeconds(20);

    enum Probe { OPEN, REFUSED, UNREACHABLE }

    record Candidate(String scheme, String host, InetAddress address, int port) {
        Candidate(String host, InetAddress address, int port) {
            this("http", host, address, port);
        }

        String url() {
            String authority = host.contains(":") ? "[" + host + "]" : host;
            boolean defaultPort = "https".equals(scheme) && port == HTTPS_PORT;
            return scheme + "://" + authority + (defaultPort ? "" : ":" + port);
        }
    }

    record HostInput(String scheme, String host, Integer port) {
        boolean https() {
            return "https".equals(scheme);
        }
    }

    record UdpReply(InetAddress source, String scheme, int port) {
    }

    private record ProbeResult(Probe probe, String server) {
    }

    private record QuickResult(Optional<String> server, boolean hostAlive) {
    }

    private final MediaGarrdProperties configuration;
    private final ClientStateService stateService;
    private final ObjectMapper mapper;
    private final HttpClient httpClient;
    private final ExecutorService executor;
    private final Duration preferredDeadline;
    private final AtomicBoolean preferredAttempt = new AtomicBoolean();
    private final Semaphore probeSlots = new Semaphore(MAX_CONCURRENT_PROBES);
    private volatile Integer lastServerPort;

    @Autowired
    public ServerDiscoveryService(MediaGarrdProperties configuration, ClientStateService stateService, ObjectMapper mapper, ServerTls tls) {
        this(configuration, stateService, mapper, tls, Executors.newVirtualThreadPerTaskExecutor(), PREFERRED_ATTEMPT_DEADLINE);
    }

    ServerDiscoveryService(MediaGarrdProperties configuration, ClientStateService stateService, ObjectMapper mapper, ServerTls tls, ExecutorService executor, Duration preferredDeadline) {
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT.multipliedBy(2))
            .followRedirects(HttpClient.Redirect.NEVER)
            .sslContext(tls.context())
            .build();
        this.executor = executor;
        this.preferredDeadline = preferredDeadline;
        this.configuration = configuration;
        this.stateService = stateService;
        this.mapper = mapper;
    }

    @Scheduled(initialDelay = 1_000, fixedDelay = 4_000)
    public void connectPreferredServer() {
        String active = stateService.getActiveServer();
        if ((active != null && !active.isBlank()) || !preferredAttempt.compareAndSet(false, true)) {
            return;
        }
        AtomicInteger phase = new AtomicInteger(ATTEMPT_PENDING);
        Future<Optional<String>> attempt;
        try {
            attempt = executor.submit(() -> {
                if (!phase.compareAndSet(ATTEMPT_PENDING, ATTEMPT_RUNNING)) {
                    return Optional.<String>empty();
                }
                try {
                    return resolvePreferredServer();
                } finally {
                    preferredAttempt.set(false);
                }
            });
        } catch (RuntimeException e) {
            preferredAttempt.set(false);
            return;
        }
        try {
            attempt.get(preferredDeadline.toMillis(), TimeUnit.MILLISECONDS).ifPresent(stateService::setActiveServerIfBlank);
        } catch (TimeoutException e) {
            abandon(attempt, phase);
            LOGGER.debug("Resolving the preferred server took longer than {} ms, retrying on the next tick", preferredDeadline.toMillis());
        } catch (ExecutionException e) {
            LOGGER.debug("Resolving the preferred server failed: {}", e.getCause() == null ? e.getMessage() : e.getCause().getMessage());
        } catch (InterruptedException e) {
            abandon(attempt, phase);
            Thread.currentThread().interrupt();
        }
    }

    private void abandon(Future<?> attempt, AtomicInteger phase) {
        attempt.cancel(true);
        if (phase.compareAndSet(ATTEMPT_PENDING, ATTEMPT_ABANDONED)) {
            preferredAttempt.set(false);
        }
    }

    public List<String> discover() {
        long start = System.nanoTime();
        rememberPort(stateService.getActiveServer());
        Set<String> discovered = new LinkedHashSet<>();
        resolvePreferredServer().ifPresent(discovered::add);

        List<InetAddress> configuredHosts = configuredSubnetHosts();
        discovered.addAll(udpDiscover(udpTargets(configuredHosts), configuration.getDiscoveryPort(), UDP_WINDOW));

        Set<InetAddress> hosts = new LinkedHashSet<>(localSubnetHosts());
        hosts.addAll(configuredHosts);
        List<Integer> ports = quickPorts(null);
        List<Candidate> candidates = hosts.stream()
            .flatMap(host -> ports.stream().map(port -> new Candidate(host.getHostAddress(), host, port)))
            .toList();
        LOGGER.info("Scanning {} host(s) on ports {} ({} candidates)", hosts.size(), ports, candidates.size());
        discovered.addAll(findServers(candidates, deadline()));
        discovered.forEach(this::rememberPort);

        LOGGER.info("Network discovery found {} server(s) in {} ms: {}", discovered.size(), elapsedMillis(start), discovered);
        return List.copyOf(discovered);
    }

    List<String> udpDiscover(Collection<InetAddress> targets, int port, Duration window) {
        List<UdpReply> replies = udpProbe(targets, port, window);
        long deadline = deadline();
        Set<String> servers = replies.stream()
            .map(reply -> CompletableFuture.supplyAsync(() -> verifyUdpReply(reply, deadline), executor))
            .toList().stream()
            .map(CompletableFuture::join)
            .flatMap(Optional::stream)
            .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        LOGGER.info("UDP discovery got {} reply(ies) and verified {} server(s)", replies.size(), servers.size());
        return List.copyOf(servers);
    }

    private Optional<String> verifyUdpReply(UdpReply reply, long deadline) {
        String host = reply.source().getHostAddress();
        Candidate advertised = new Candidate(reply.scheme(), host, reply.source(), reply.port());
        if (isMediaGarrdServer(advertised)) {
            return Optional.of(advertised.url());
        }
        return quickResolve(host, reply.source(), null, deadline).server();
    }

    List<UdpReply> udpProbe(Collection<InetAddress> targets, int port, Duration window) {
        byte[] nonce = new byte[16];
        RANDOM.nextBytes(nonce);
        String hex = HexFormat.of().formatHex(nonce);
        byte[] probe = String.format("%-" + PROBE_LENGTH + "s", PROBE_PREFIX + hex).getBytes(StandardCharsets.UTF_8);
        Pattern replyPattern = Pattern.compile("MEDIAGARRD-HERE 1 " + hex + " (http|https) ([0-9]{1,5}) *");
        Map<InetAddress, UdpReply> replies = new LinkedHashMap<>();
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setBroadcast(true);
            for (InetAddress target : targets) {
                try {
                    socket.send(new DatagramPacket(probe, probe.length, target, port));
                } catch (IOException e) {
                    LOGGER.debug("Could not send a discovery probe to {}: {}", target.getHostAddress(), e.getMessage());
                }
            }
            long end = System.nanoTime() + window.toNanos();
            byte[] buffer = new byte[MAX_REPLY_LENGTH + 1];
            while (replies.size() < MAX_UDP_REPLIES) {
                long remaining = Duration.ofNanos(end - System.nanoTime()).toMillis();
                if (remaining <= 0) {
                    break;
                }
                socket.setSoTimeout((int) remaining);
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(packet);
                } catch (SocketTimeoutException e) {
                    break;
                }
                if (packet.getLength() > MAX_REPLY_LENGTH) {
                    continue;
                }
                Matcher matcher = replyPattern.matcher(new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8));
                if (!matcher.matches()) {
                    continue;
                }
                int advertisedPort = Integer.parseInt(matcher.group(2));
                if (advertisedPort < 1 || advertisedPort > MAX_PORT) {
                    continue;
                }
                replies.putIfAbsent(packet.getAddress(), new UdpReply(packet.getAddress(), matcher.group(1), advertisedPort));
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("UDP discovery failed: {}", e.getMessage());
        }
        return List.copyOf(replies.values());
    }

    private List<InetAddress> udpTargets(List<InetAddress> configuredHosts) {
        Set<InetAddress> targets = new LinkedHashSet<>();
        for (NetworkInterface networkInterface : scannableInterfaces()) {
            for (InterfaceAddress address : networkInterface.getInterfaceAddresses()) {
                if (address.getAddress() instanceof Inet4Address && address.getBroadcast() != null) {
                    targets.add(address.getBroadcast());
                }
            }
        }
        targets.add(toAddress(-1));
        targets.addAll(configuredHosts);
        return List.copyOf(targets);
    }

    private void rememberPort(String serverUrl) {
        HostInput input = serverUrl == null ? null : parseHost(serverUrl);
        if (input != null && input.port() != null) {
            lastServerPort = input.port();
        }
    }

    public Optional<String> resolvePreferredServer() {
        String preferred = configuration.getPreferredServerIp();
        if (preferred == null || preferred.isBlank()) {
            return Optional.empty();
        }
        HostInput input = parseHost(preferred);
        InetAddress address = input == null ? null : resolve(input.host());
        if (address == null) {
            return Optional.empty();
        }
        if (input.https()) {
            return probeSecure(input, input.port());
        }
        return quickResolve(input.host(), address, input.port(), deadline()).server();
    }

    private Optional<String> probeSecure(HostInput input, Integer port) {
        Candidate candidate = new Candidate("https", input.host(), null, port != null ? port : HTTPS_PORT);
        boolean found = isMediaGarrdServer(candidate);
        if (found) {
            LOGGER.info("Resolved MediaGarrd server at {}", candidate.url());
        } else {
            LOGGER.debug("No MediaGarrd server answered at {}", candidate.url());
        }
        return found ? Optional.of(candidate.url()) : Optional.empty();
    }

    public Optional<String> resolveServerByIp(String input, Integer port) {
        HostInput parsed = parseHost(input);
        InetAddress address = parsed == null ? null : resolve(parsed.host());
        if (address == null) {
            LOGGER.warn("Cannot resolve a server from '{}'", input);
            return Optional.empty();
        }
        Integer preferredPort = port != null ? port : parsed.port();
        if (parsed.https()) {
            return probeSecure(parsed, preferredPort);
        }
        long deadline = deadline();
        QuickResult quick = quickResolve(parsed.host(), address, preferredPort, deadline);
        if (quick.server().isPresent() || !quick.hostAlive()) {
            return quick.server();
        }

        LOGGER.info("No MediaGarrd server on the common ports of {}, scanning ports {}-{}", parsed.host(), FIRST_UNPRIVILEGED_PORT, MAX_PORT);
        long start = System.nanoTime();
        Set<Integer> probed = Set.copyOf(quickPorts(preferredPort));
        List<Candidate> candidates = IntStream.rangeClosed(FIRST_UNPRIVILEGED_PORT, MAX_PORT)
            .filter(candidatePort -> !probed.contains(candidatePort))
            .mapToObj(candidatePort -> new Candidate(parsed.host(), address, candidatePort))
            .toList();
        Optional<String> found = findServers(candidates, deadline).stream().findFirst();
        LOGGER.info("Port scan of {} finished in {} ms: {}", parsed.host(), elapsedMillis(start), found.orElse("no server found"));
        return found;
    }

    private QuickResult quickResolve(String host, InetAddress address, Integer preferredPort, long deadline) {
        List<CompletableFuture<ProbeResult>> probes = quickPorts(preferredPort).stream()
            .map(port -> probeAsync(new Candidate(host, address, port), deadline))
            .toList();
        List<ProbeResult> results = probes.stream().map(CompletableFuture::join).toList();
        Optional<String> server = results.stream().map(ProbeResult::server).filter(Objects::nonNull).findFirst();
        boolean alive = results.stream().anyMatch(result -> result.probe() != Probe.UNREACHABLE);
        server.ifPresent(this::rememberPort);
        server.ifPresentOrElse(
            url -> LOGGER.info("Resolved MediaGarrd server at {}", url),
            () -> LOGGER.debug("No MediaGarrd server on the common ports of {} (host {})", host, alive ? "reachable" : "unreachable"));
        return new QuickResult(server, alive);
    }

    private List<String> findServers(List<Candidate> candidates, long deadline) {
        List<CompletableFuture<ProbeResult>> probes = candidates.stream().map(candidate -> probeAsync(candidate, deadline)).toList();
        return probes.stream()
            .map(CompletableFuture::join)
            .map(ProbeResult::server)
            .filter(Objects::nonNull)
            .distinct()
            .toList();
    }

    private CompletableFuture<ProbeResult> probeAsync(Candidate candidate, long deadline) {
        return CompletableFuture.supplyAsync(() -> {
            Probe probe = connect(candidate, deadline);
            return new ProbeResult(probe, probe == Probe.OPEN && isMediaGarrdServer(candidate) ? candidate.url() : null);
        }, executor);
    }

    private Probe connect(Candidate candidate, long deadline) {
        try {
            probeSlots.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Probe.UNREACHABLE;
        }
        try (Socket socket = new Socket()) {
            if (System.nanoTime() > deadline) {
                return Probe.UNREACHABLE;
            }
            socket.connect(new InetSocketAddress(candidate.address(), candidate.port()), (int) CONNECT_TIMEOUT.toMillis());
            return Probe.OPEN;
        } catch (ConnectException e) {
            return e.getMessage() != null && e.getMessage().contains("refused") ? Probe.REFUSED : Probe.UNREACHABLE;
        } catch (IOException | IllegalArgumentException e) {
            return Probe.UNREACHABLE;
        } finally {
            probeSlots.release();
        }
    }

    boolean isMediaGarrdServer(Candidate candidate) {
        return isMediaGarrdServer(candidate.url());
    }

    public boolean isMediaGarrdServer(String serverUrl) {
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(serverUrl + Endpoints.SERVER_HEALTH.getPath()))
                .timeout(HEALTH_TIMEOUT)
                .GET()
                .build();
        } catch (IllegalArgumentException e) {
            return false;
        }
        try {
            HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                if (response.statusCode() != 200) {
                    return false;
                }
                byte[] bytes = body.readNBytes(MAX_PROBE_BODY + 1);
                if (bytes.length > MAX_PROBE_BODY) {
                    return false;
                }
                JsonNode health = mapper.readTree(bytes);
                return health.path("healthy").isBoolean() && health.has("backupInterval");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException | IllegalArgumentException | JacksonException e) {
            LOGGER.debug("{} is not a MediaGarrd server: {}", serverUrl, e.getMessage());
            return false;
        }
    }

    List<Integer> quickPorts(Integer preferredPort) {
        Stream<Integer> extra = configuration.getScanPorts().stream()
            .filter(port -> port != null && port >= 1 && port <= MAX_PORT)
            .limit(MAX_SCAN_PORTS);
        return Stream.of(Stream.of(preferredPort, lastServerPort, configuration.getServerPort()), extra, COMMON_PORTS.stream())
            .flatMap(stream -> stream)
            .filter(Objects::nonNull)
            .distinct()
            .toList();
    }

    private List<InetAddress> configuredSubnetHosts() {
        Set<InetAddress> hosts = new LinkedHashSet<>();
        for (String subnet : configuration.getScanSubnets()) {
            if (subnet == null || subnet.isBlank()) {
                continue;
            }
            try {
                hosts.addAll(cidrHosts(subnet.trim()));
            } catch (IllegalArgumentException e) {
                LOGGER.warn("Ignoring scan subnet '{}': {}", subnet, e.getMessage());
            }
            if (hosts.size() >= MAX_CONFIGURED_HOSTS) {
                LOGGER.warn("Scan subnets cover more than {} hosts, the rest are ignored", MAX_CONFIGURED_HOSTS);
                return hosts.stream().limit(MAX_CONFIGURED_HOSTS).toList();
            }
        }
        return List.copyOf(hosts);
    }

    static List<InetAddress> cidrHosts(String cidr) {
        Matcher matcher = IPV4_CIDR.matcher(cidr);
        if (!matcher.matches()) {
            throw new IllegalArgumentException("not an IPv4 address or CIDR block");
        }
        int ip = 0;
        for (int group = 1; group <= 4; group++) {
            int octet = Integer.parseInt(matcher.group(group));
            if (octet > 255) {
                throw new IllegalArgumentException("not an IPv4 address or CIDR block");
            }
            ip = ip << 8 | octet;
        }
        int prefix = matcher.group(5) == null ? 32 : Integer.parseInt(matcher.group(5));
        if (prefix > 32) {
            throw new IllegalArgumentException("prefix length must be at most 32");
        }
        if (prefix < MIN_CONFIGURED_PREFIX_LENGTH) {
            throw new IllegalArgumentException("blocks larger than /" + MIN_CONFIGURED_PREFIX_LENGTH + " are not scanned");
        }
        int mask = prefix == 0 ? 0 : -1 << (32 - prefix);
        int network = ip & mask;
        int broadcast = network | ~mask;
        boolean wholeBlock = prefix >= 31;
        List<InetAddress> hosts = new ArrayList<>();
        for (long host = Integer.toUnsignedLong(network) + (wholeBlock ? 0 : 1); host <= Integer.toUnsignedLong(broadcast) - (wholeBlock ? 0 : 1); host++) {
            hosts.add(toAddress((int) host));
        }
        return hosts;
    }

    private List<InetAddress> localSubnetHosts() {
        Set<InetAddress> hosts = new LinkedHashSet<>();
        for (NetworkInterface networkInterface : scannableInterfaces()) {
            for (InterfaceAddress address : networkInterface.getInterfaceAddresses()) {
                if (address.getAddress() instanceof Inet4Address ipv4) {
                    hosts.addAll(subnetHosts(ipv4, address.getNetworkPrefixLength()));
                }
            }
        }
        return List.copyOf(hosts);
    }

    private static List<NetworkInterface> scannableInterfaces() {
        List<NetworkInterface> interfaces = new ArrayList<>();
        try {
            for (NetworkInterface networkInterface : NetworkInterface.networkInterfaces().toList()) {
                if (networkInterface.isUp() && !networkInterface.isLoopback() && !networkInterface.isVirtual() && !isVirtualBridge(networkInterface)) {
                    interfaces.add(networkInterface);
                }
            }
        } catch (SocketException e) {
            LOGGER.warn("Could not list network interfaces: {}", e.getMessage());
        }
        return interfaces;
    }

    static List<InetAddress> subnetHosts(Inet4Address address, int prefixLength) {
        int prefix = Math.min(Math.max(prefixLength, MIN_SCAN_PREFIX_LENGTH), 30);
        int ip = toInt(address.getAddress());
        int mask = -1 << (32 - prefix);
        int network = ip & mask;
        int broadcast = network | ~mask;
        List<InetAddress> hosts = new ArrayList<>(broadcast - network - 1);
        for (int host = network + 1; host < broadcast; host++) {
            hosts.add(toAddress(host));
        }
        return hosts;
    }

    private static boolean isVirtualBridge(NetworkInterface networkInterface) {
        String name = networkInterface.getName();
        return VIRTUAL_INTERFACE_PREFIXES.stream().anyMatch(name::startsWith);
    }

    static HostInput parseHost(String input) {
        if (input == null || input.isBlank()) {
            return null;
        }
        String trimmed = input.trim();
        try {
            URI uri = URI.create(trimmed.contains("://") ? trimmed : "http://" + trimmed);
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                return null;
            }
            String host = uri.getHost().startsWith("[") ? uri.getHost().substring(1, uri.getHost().length() - 1) : uri.getHost();
            String scheme = "https".equalsIgnoreCase(uri.getScheme()) ? "https" : "http";
            return new HostInput(scheme, host, uri.getPort() > 0 ? uri.getPort() : null);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static int toInt(byte[] bytes) {
        return (bytes[0] & 0xFF) << 24 | (bytes[1] & 0xFF) << 16 | (bytes[2] & 0xFF) << 8 | (bytes[3] & 0xFF);
    }

    private static InetAddress toAddress(int ip) {
        try {
            return InetAddress.getByAddress(new byte[] {(byte) (ip >>> 24), (byte) (ip >>> 16), (byte) (ip >>> 8), (byte) ip});
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }

    private static InetAddress resolve(String host) {
        try {
            return InetAddress.getByName(host);
        } catch (UnknownHostException e) {
            LOGGER.debug("Cannot resolve host {}: {}", host, e.getMessage());
            return null;
        }
    }

    private static long deadline() {
        return System.nanoTime() + SCAN_DEADLINE.toNanos();
    }

    private static long elapsedMillis(long start) {
        return Duration.ofNanos(System.nanoTime() - start).toMillis();
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
