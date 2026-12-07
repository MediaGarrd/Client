package wellatleastitried.mediagarrdclient.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.scheduling.annotation.Scheduled;

import tools.jackson.databind.json.JsonMapper;
import com.sun.net.httpserver.HttpServer;

import wellatleastitried.mediagarrdclient.MediaGarrdProperties;
import wellatleastitried.mediagarrdclient.service.ServerDiscoveryService.HostInput;

@Timeout(10)
class ServerDiscoveryServiceTest {

    private static final String HEALTH = "{\"healthy\":true,\"running\":false,\"backupRetentionCount\":4,\"backupInterval\":\"PT6H\"}";

    private final MediaGarrdProperties configuration = new MediaGarrdProperties();
    private final ClientStateService state = mock(ClientStateService.class);
    private final ServerDiscoveryService discovery = new ServerDiscoveryService(configuration, state, JsonMapper.builder().build(), ServerTls.defaults());
    private HttpServer mediaGarrd;
    private HttpServer otherApp;

    @BeforeEach
    void startServers() throws IOException {
        mediaGarrd = serve(HEALTH);
        otherApp = serve("<html>ok</html>");
    }

    @AfterEach
    void stopServers() {
        mediaGarrd.stop(0);
        otherApp.stop(0);
        discovery.shutdown();
    }

    @Test
    void resolvesTheGivenPort() {
        assertEquals(Optional.of(url(mediaGarrd)), discovery.resolveServerByIp("127.0.0.1", port(mediaGarrd)));
    }

    @Test
    void readsThePortFromTheAddress() {
        assertEquals(Optional.of(url(mediaGarrd)), discovery.resolveServerByIp("127.0.0.1:" + port(mediaGarrd), null));
    }

    @Test
    void scansEveryPortWhenTheGivenPortIsNotAMediaGarrdServer() {
        long start = System.nanoTime();

        Optional<String> found = discovery.resolveServerByIp("127.0.0.1", port(otherApp));

        assertTrue(found.isPresent(), "no MediaGarrd server found by the port scan");
        assertNotEquals(url(otherApp), found.get());
        assertTrue(Duration.ofNanos(System.nanoTime() - start).toSeconds() < 15, "full port scan took too long");
    }

    @Test
    void connectsThePreferredServerOnlyWhileNoneIsSelected() {
        configuration.setPreferredServerIp("localhost:" + port(mediaGarrd));

        discovery.connectPreferredServer();
        when(state.getActiveServer()).thenReturn("http://other:38471");
        discovery.connectPreferredServer();

        verify(state, times(1)).setActiveServerIfBlank("http://localhost:" + port(mediaGarrd));
    }

    @Test
    void keepsRetryingUntilThePreferredServerComesUp() throws IOException {
        int freePort;
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            freePort = probe.getLocalPort();
        }
        configuration.setPreferredServerIp("127.0.0.1:" + freePort);

        discovery.connectPreferredServer();
        discovery.connectPreferredServer();
        verify(state, never()).setActiveServerIfBlank(anyString());

        HttpServer late = serve(HEALTH, freePort);
        try {
            discovery.connectPreferredServer();
            verify(state, times(1)).setActiveServerIfBlank("http://127.0.0.1:" + freePort);
        } finally {
            late.stop(0);
        }
    }

    @Test
    void abandonsAHangingResolveAtTheDeadlineAndNeverOverlapsAttempts() throws InterruptedException {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger attempts = new AtomicInteger();
        AtomicBoolean resolveFinished = new AtomicBoolean();
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        Duration deadline = Duration.ofMillis(300);
        ServerDiscoveryService hanging = new ServerDiscoveryService(configuration, state, JsonMapper.builder().build(), ServerTls.defaults(), pool, deadline) {
            @Override
            public Optional<String> resolvePreferredServer() {
                attempts.incrementAndGet();
                long end = System.nanoTime() + Duration.ofSeconds(30).toNanos();
                while (release.getCount() > 0 && System.nanoTime() < end) {
                    try {
                        release.await(50, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ignored) {
                    }
                }
                resolveFinished.set(true);
                return Optional.empty();
            }
        };
        try {
            hanging.connectPreferredServer();
            assertFalse(resolveFinished.get(), "the tick waited for the hanging resolve instead of abandoning it at the deadline");

            hanging.connectPreferredServer();
            hanging.connectPreferredServer();
            assertEquals(1, attempts.get());

            release.countDown();
            long waitUntil = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (attempts.get() < 2 && System.nanoTime() < waitUntil) {
                hanging.connectPreferredServer();
                Thread.sleep(20);
            }
            assertEquals(2, attempts.get());
        } finally {
            release.countDown();
            hanging.shutdown();
            pool.shutdownNow();
        }
    }

    @Test
    void anAttemptCancelledBeforeItStartsDoesNotBlockLaterAttempts() {
        List<Runnable> queued = new CopyOnWriteArrayList<>();
        ExecutorService deferred = new AbstractExecutorService() {
            @Override
            public void execute(Runnable command) {
                queued.add(command);
            }

            @Override
            public void shutdown() {
            }

            @Override
            public List<Runnable> shutdownNow() {
                return List.of();
            }

            @Override
            public boolean isShutdown() {
                return false;
            }

            @Override
            public boolean isTerminated() {
                return false;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return true;
            }
        };
        ServerDiscoveryService service = new ServerDiscoveryService(configuration, state, JsonMapper.builder().build(), ServerTls.defaults(), deferred, Duration.ofMillis(100));

        service.connectPreferredServer();
        assertEquals(1, queued.size());
        service.connectPreferredServer();

        assertEquals(2, queued.size(), "the guard stayed set after the attempt was cancelled before starting");
        queued.forEach(Runnable::run);
        verify(state, never()).setActiveServerIfBlank(anyString());
    }

    @Test
    void doesNotProbeOnceAServerIsSelected() throws IOException {
        AtomicInteger requests = new AtomicInteger();
        mediaGarrd.stop(0);
        mediaGarrd = serve(HEALTH, 0, requests);
        configuration.setPreferredServerIp("127.0.0.1:" + port(mediaGarrd));
        when(state.getActiveServer()).thenReturn("http://other:38471");

        discovery.connectPreferredServer();
        discovery.connectPreferredServer();

        assertEquals(0, requests.get());
        verify(state, never()).setActiveServerIfBlank(anyString());
    }

    @Test
    void givesUpQuicklyOnAnUnreachableHost() {
        long start = System.nanoTime();

        assertEquals(Optional.empty(), discovery.resolveServerByIp("192.0.2.1", 8123));
        assertTrue(Duration.ofNanos(System.nanoTime() - start).toSeconds() < 3, "unreachable host was port scanned");
    }

    @Test
    void ignoresUnresolvableHosts() {
        assertEquals(Optional.empty(), discovery.resolveServerByIp("no-such-host.invalid", null));
        assertEquals(Optional.empty(), discovery.resolveServerByIp("  ", null));
    }

    @Test
    void rejectsHealthResponsesThatAreNotFromAMediaGarrdServer() throws IOException {
        HttpServer lookalike = serve("{\"status\":\"UP\"}");
        try {
            InetAddress loopback = InetAddress.getLoopbackAddress();
            assertFalse(discovery.isMediaGarrdServer(new ServerDiscoveryService.Candidate("127.0.0.1", loopback, port(lookalike))));
            assertFalse(discovery.isMediaGarrdServer(new ServerDiscoveryService.Candidate("127.0.0.1", loopback, port(otherApp))));
            assertTrue(discovery.isMediaGarrdServer(new ServerDiscoveryService.Candidate("127.0.0.1", loopback, port(mediaGarrd))));
        } finally {
            lookalike.stop(0);
        }
    }

    @ParameterizedTest
    @CsvSource({"24, 254, 192.168.1.1, 192.168.1.254", "16, 254, 192.168.1.1, 192.168.1.254", "30, 2, 192.168.1.77, 192.168.1.78", "32, 2, 192.168.1.77, 192.168.1.78"})
    void listsTheHostsOfTheLocalSubnet(int prefix, int count, String first, String last) throws IOException {
        List<InetAddress> hosts = ServerDiscoveryService.subnetHosts((Inet4Address) InetAddress.getByName("192.168.1.77"), prefix);

        assertEquals(count, hosts.size());
        assertEquals(first, hosts.getFirst().getHostAddress());
        assertEquals(last, hosts.getLast().getHostAddress());
    }

    @ParameterizedTest
    @CsvSource(value = {"192.168.1.5, 192.168.1.5, null", "192.168.1.5:9000, 192.168.1.5, 9000", "http://server:38471/, server, 38471", "[::1]:8080, ::1, 8080"}, nullValues = "null")
    void parsesHostsWithOptionalPorts(String input, String host, Integer port) {
        assertEquals(new HostInput("http", host, port), ServerDiscoveryService.parseHost(input));
    }

    @Test
    void rejectsInputWithoutAHost() {
        assertNull(ServerDiscoveryService.parseHost("http://"));
    }

    @Test
    void usesTheUdpReplySourceAndVerifiesItWithTheHealthProbe() throws Exception {
        try (UdpResponder responder = new UdpResponder((nonce) -> "MEDIAGARRD-HERE 1 " + nonce + " http " + port(mediaGarrd))) {
            List<String> found = discovery.udpDiscover(List.of(InetAddress.getLoopbackAddress()), responder.port(), Duration.ofMillis(400));

            assertEquals(List.of(url(mediaGarrd)), found);
        }
    }

    @Test
    void fallsBackToTheQuickPortsWhenTheAdvertisedPortFailsVerification() throws Exception {
        configuration.setServerPort(port(mediaGarrd));
        try (UdpResponder responder = new UdpResponder((nonce) -> "MEDIAGARRD-HERE 1 " + nonce + " http " + port(otherApp))) {
            List<String> found = discovery.udpDiscover(List.of(InetAddress.getLoopbackAddress()), responder.port(), Duration.ofMillis(400));

            assertEquals(List.of(url(mediaGarrd)), found);
        }
    }

    @Test
    void ignoresUdpRepliesWithAWrongNonceOrAMalformedBody() throws Exception {
        String wrongNonce = "MEDIAGARRD-HERE 1 " + "0".repeat(32) + " http " + port(mediaGarrd);
        for (String reply : List.of(wrongNonce, "garbage", "MEDIAGARRD-HERE 1 {nonce} ftp 80", "MEDIAGARRD-HERE 1 {nonce} http 0", "MEDIAGARRD-HERE 1 {nonce} http 99999")) {
            try (UdpResponder responder = new UdpResponder((nonce) -> reply.replace("{nonce}", nonce))) {
                assertEquals(List.of(), discovery.udpProbe(List.of(InetAddress.getLoopbackAddress()), responder.port(), Duration.ofMillis(300)), reply);
            }
        }
    }

    @Test
    void sendsAPaddedV1ProbeAndReturnsNothingWithoutAnAnswer() throws Exception {
        try (DatagramSocket silent = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            silent.setSoTimeout(2000);
            List<ServerDiscoveryService.UdpReply> replies = discovery.udpProbe(List.of(InetAddress.getLoopbackAddress()), silent.getLocalPort(), Duration.ofMillis(200));
            DatagramPacket packet = new DatagramPacket(new byte[256], 256);
            silent.receive(packet);

            String probe = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8);
            assertEquals(64, packet.getLength());
            assertTrue(probe.matches("MEDIAGARRD-DISCOVER 1 [0-9a-f]{32} *"), probe);
            assertEquals(List.of(), replies);
        }
    }

    @Test
    void addsTheLastGoodPortAndConfiguredPortsToTheQuickPorts() {
        configuration.setScanPorts(List.of(9001, 0, 70000, 9002));
        assertEquals(List.of(38471, 9001, 9002, 8080, 80), discovery.quickPorts(null));

        discovery.resolveServerByIp("127.0.0.1", port(mediaGarrd));

        assertEquals(port(mediaGarrd), discovery.quickPorts(null).getFirst());
        assertEquals(List.of(7000, port(mediaGarrd), 38471, 9001, 9002, 8080, 80), discovery.quickPorts(7000));
    }

    @ParameterizedTest
    @CsvSource({"10.1.2.0/24, 254, 10.1.2.1, 10.1.2.254", "10.1.2.77/24, 254, 10.1.2.1, 10.1.2.254", "10.1.0.0/22, 1022, 10.1.0.1, 10.1.3.254", "10.1.2.3/31, 2, 10.1.2.2, 10.1.2.3", "10.1.2.3, 1, 10.1.2.3, 10.1.2.3", "10.1.2.3/32, 1, 10.1.2.3, 10.1.2.3"})
    void listsTheHostsOfAConfiguredSubnet(String cidr, int count, String first, String last) {
        List<InetAddress> hosts = ServerDiscoveryService.cidrHosts(cidr);

        assertEquals(count, hosts.size());
        assertEquals(first, hosts.getFirst().getHostAddress());
        assertEquals(last, hosts.getLast().getHostAddress());
    }

    @ParameterizedTest
    @CsvSource({"10.0.0.0/16", "10.0.0.0/8", "0.0.0.0/0", "10.0.0.0/33", "300.1.1.1/24", "example.com", "::1", "10.0.0/24", "''"})
    void rejectsUnsupportedSubnets(String cidr) {
        assertThrows(IllegalArgumentException.class, () -> ServerDiscoveryService.cidrHosts(cidr));
    }

    private static final class UdpResponder implements AutoCloseable {
        private final DatagramSocket socket;
        private final Thread thread;

        UdpResponder(java.util.function.Function<String, String> reply) throws IOException {
            socket = new DatagramSocket(0, InetAddress.getLoopbackAddress());
            thread = Thread.ofVirtual().start(() -> {
                byte[] buffer = new byte[256];
                while (!socket.isClosed()) {
                    DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                    try {
                        socket.receive(packet);
                        String probe = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8).trim();
                        String body = reply.apply(probe.substring(probe.lastIndexOf(' ') + 1));
                        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                        socket.send(new DatagramPacket(bytes, bytes.length, packet.getSocketAddress()));
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        int port() {
            return socket.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            socket.close();
            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static HttpServer serve(String body) throws IOException {
        return serve(body, 0);
    }

    private static HttpServer serve(String body, int port) throws IOException {
        return serve(body, port, new AtomicInteger());
    }

    private static HttpServer serve(String body, int port, AtomicInteger requests) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        return server;
    }

    private static int port(HttpServer server) {
        return server.getAddress().getPort();
    }

    private static String url(HttpServer server) {
        return "http://127.0.0.1:" + port(server);
    }

    @ParameterizedTest
    @CsvSource(value = {"https://garrd.example.com, garrd.example.com, null", "https://garrd.example.com:8443/, garrd.example.com, 8443", "HTTPS://Host, Host, null"}, nullValues = "null")
    void keepsTheHttpsSchemeOfAnAddress(String input, String host, Integer port) {
        HostInput parsed = ServerDiscoveryService.parseHost(input);

        assertEquals(new HostInput("https", host, port), parsed);
        assertTrue(parsed.https());
    }

    @Test
    void anHttpsCandidateOmitsTheDefaultPort() {
        assertEquals("https://garrd.example.com", new ServerDiscoveryService.Candidate("https", "garrd.example.com", null, 443).url());
        assertEquals("https://garrd.example.com:8443", new ServerDiscoveryService.Candidate("https", "garrd.example.com", null, 8443).url());
        assertEquals("http://10.0.0.5:80", new ServerDiscoveryService.Candidate("10.0.0.5", null, 80).url());
    }

    @Test
    void anHttpsAddressWithoutAPortIsProbedExactlyOnceOnPort443() {
        List<String> probed = new java.util.concurrent.CopyOnWriteArrayList<>();
        ServerDiscoveryService service = new ServerDiscoveryService(configuration, state, JsonMapper.builder().build(), ServerTls.defaults()) {
            @Override
            boolean isMediaGarrdServer(Candidate candidate) {
                probed.add(candidate.url());
                return true;
            }
        };

        assertEquals(java.util.Optional.of("https://127.0.0.1"), service.resolveServerByIp("https://127.0.0.1", null));
        assertEquals(java.util.Optional.of("https://127.0.0.1:8443"), service.resolveServerByIp("https://127.0.0.1:8443", null));
        assertEquals(java.util.Optional.of("https://127.0.0.1:9443"), service.resolveServerByIp("https://127.0.0.1", 9443));

        assertEquals(List.of("https://127.0.0.1", "https://127.0.0.1:8443", "https://127.0.0.1:9443"), probed);
    }

    @Test
    void anHttpsPreferredServerIsProbedOnce() {
        MediaGarrdProperties https = new MediaGarrdProperties();
        https.setPreferredServerIp("https://127.0.0.1");
        List<String> probed = new java.util.concurrent.CopyOnWriteArrayList<>();
        ServerDiscoveryService service = new ServerDiscoveryService(https, state, JsonMapper.builder().build(), ServerTls.defaults()) {
            @Override
            boolean isMediaGarrdServer(Candidate candidate) {
                probed.add(candidate.url());
                return false;
            }
        };

        assertTrue(service.resolvePreferredServer().isEmpty());

        assertEquals(List.of("https://127.0.0.1"), probed);
    }
}
