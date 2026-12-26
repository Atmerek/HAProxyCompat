package xyz.atmerek.haproxycompat.servertest;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

// Local end-to-end test. For each target it installs a real dedicated server (cached under
// .servertest/), drops in the mod jar, starts it and talks the Minecraft protocol to it with and
// without PROXY headers. Run through Gradle: ./gradlew serverTest [-Ptargets=...]
public final class ServerTest {

    private static final List<String> NEOFORGE_VERSIONS = List.of(
            "1.21", "1.21.1", "1.21.2", "1.21.3", "1.21.4", "1.21.5", "1.21.6", "1.21.7", "1.21.8", "1.21.9",
            "1.21.10", "1.21.11", "26.1", "26.1.1", "26.1.2", "26.2", "26.3", "26.4", "26.4.1");
    private static final List<String> FABRIC_VERSIONS = List.of("26.1", "26.1.1", "26.1.2", "26.2", "26.3", "26.4", "26.4.1");

    // Range endpoints plus every minor line.
    private static final String DEFAULT_TARGETS =
            "neoforge:1.21,neoforge:1.21.1,neoforge:1.21.11,neoforge:26.1.2,neoforge:26.2,neoforge:26.3,neoforge:26.4,neoforge:26.4.1,"
                    + "fabric:26.1,fabric:26.2,fabric:26.3,fabric:26.4,fabric:26.4.1";

    private static final String KICK_MESSAGE = "HAProxyCompat server test: proxy required";
    private static final Duration START_TIMEOUT = Duration.ofMinutes(10);
    private static final Duration LOG_WAIT = Duration.ofSeconds(10);

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(20))
            .build();
    private static final boolean WINDOWS = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");

    private static volatile Process current;

    record Target(String loader, String mc) {
        int javaVersion() {
            return mc.startsWith("1.") ? 21 : 25;
        }

        @Override
        public String toString() {
            return loader + " " + mc;
        }
    }

    record Check(String name, Status status, String detail) {}

    enum Status { PASS, FAIL, SKIP }

    record Result(Target target, String loaderVersion, List<Check> checks, Duration took) {
        boolean passed() {
            return !checks.isEmpty() && checks.stream().noneMatch(c -> c.status == Status.FAIL);
        }
    }

    public static void main(final String[] args) throws Exception {
        final Path modJar = Path.of(required("servertest.jar"));
        final Path root = Path.of(required("servertest.dir"));
        final Map<Integer, Path> javas = Map.of(
                21, Path.of(required("servertest.java21")),
                25, Path.of(required("servertest.java25")));
        final List<Target> targets = parseTargets(System.getProperty("servertest.targets", "default"));

        Files.createDirectories(root.resolve("cache"));
        Runtime.getRuntime().addShutdownHook(new Thread(ServerTest::killCurrent));

        System.out.println("Mod jar: " + modJar);
        System.out.println("Targets: " + targets);
        final List<Result> results = new ArrayList<>();
        for (final Target target : targets) {
            results.add(runTarget(target, modJar, root, javas.get(target.javaVersion())));
        }

        System.out.println();
        System.out.println("================ Server test summary ================");
        for (final Result r : results) {
            System.out.printf("%-5s %-18s %-22s %4ds%n", r.passed() ? "PASS" : "FAIL", r.target,
                    r.loaderVersion == null ? "-" : r.loaderVersion, r.took.toSeconds());
            for (final Check c : r.checks) {
                if (c.status != Status.PASS) {
                    System.out.printf("        %s %s: %s%n", c.status, c.name, c.detail);
                }
            }
        }
        final long failed = results.stream().filter(r -> !r.passed()).count();
        System.out.println(failed == 0 ? "All targets passed." : failed + " of " + results.size() + " targets failed.");
        System.exit(failed == 0 ? 0 : 1);
    }

    // ---------------------------------------------------------------- targets

    private static List<Target> parseTargets(final String spec) {
        final String expanded = switch (spec.trim()) {
            case "", "default" -> DEFAULT_TARGETS;
            case "all" -> "neoforge,fabric";
            default -> spec;
        };
        final List<Target> out = new ArrayList<>();
        for (final String raw : expanded.split(",")) {
            final String item = raw.trim();
            if (item.isEmpty()) continue;
            final String[] parts = item.split(":", 2);
            final String loader = parts[0].toLowerCase(Locale.ROOT);
            final List<String> known = switch (loader) {
                case "neoforge" -> NEOFORGE_VERSIONS;
                case "fabric" -> FABRIC_VERSIONS;
                default -> throw new IllegalArgumentException("Unknown loader '" + parts[0] + "' in targets");
            };
            if (parts.length == 1) {
                known.forEach(mc -> out.add(new Target(loader, mc)));
            } else if (known.contains(parts[1])) {
                out.add(new Target(loader, parts[1]));
            } else {
                throw new IllegalArgumentException(loader + " " + parts[1] + " is not a supported target. Known: " + known);
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- one target

    private static Result runTarget(final Target target, final Path modJar, final Path root, final Path java) {
        final long start = System.nanoTime();
        final List<Check> checks = new ArrayList<>();
        String loaderVersion = null;
        System.out.println();
        System.out.println("=== " + target + " (Java " + target.javaVersion() + ")");
        Server server = null;
        try {
            final Installation inst = target.loader.equals("neoforge")
                    ? installNeoForge(target, root, java)
                    : installFabric(target, root);
            loaderVersion = inst.loaderVersion;
            final int port = freePort();
            prepare(target, inst.dir, modJar, port);

            final List<String> cmd = new ArrayList<>();
            cmd.add(java.toString());
            cmd.add("-Xmx2G");
            cmd.addAll(inst.launchArgs);
            cmd.add("nogui");
            System.out.println("Starting server on port " + port + " in " + inst.dir);
            server = Server.start(cmd, inst.dir);
            if (!server.awaitLine(l -> l.contains("Done (") && l.contains("help"), START_TIMEOUT)) {
                checks.add(new Check("server start", Status.FAIL, server.alive()
                        ? "no 'Done' line within " + START_TIMEOUT.toMinutes() + " min"
                        : "server exited with code " + server.process.exitValue()));
                return new Result(target, loaderVersion, checks, since(start));
            }
            checks.add(new Check("server start", Status.PASS, ""));
            runProbes(server, port, checks);
        } catch (final Exception e) {
            checks.add(new Check("harness", Status.FAIL, e.toString()));
        } finally {
            if (server != null) {
                final boolean clean = server.stop();
                checks.add(new Check("clean shutdown", clean ? Status.PASS : Status.FAIL,
                        clean ? "" : "had to kill the server process"));
                checkLogForErrors(server, checks);
                System.out.println("Server log: " + server.logFile);
            }
        }
        for (final Check c : checks) {
            System.out.println("  " + c.status + " " + c.name + (c.detail.isEmpty() ? "" : ": " + c.detail));
        }
        return new Result(target, loaderVersion, checks, since(start));
    }

    private static void runProbes(final Server server, final int port, final List<Check> checks) throws Exception {
        checks.add(check("mod loaded", () ->
                server.hasLine(l -> l.contains("HAProxyCompat loaded")) ? "" : fail("no 'HAProxyCompat loaded' line")));
        checks.add(check("config applied", () ->
                server.awaitLine(l -> l.contains("HAProxyCompat active: 2 trusted proxy range(s), require_proxy_protocol=true, log_connections=true"), LOG_WAIT)
                        ? "" : fail("startup status line missing or shows the wrong config")));

        // Status through a PROXY v2 header, sent in the same write as the handshake. "Done" is logged
        // before the first tick builds the status response, so early pings get closed: retry briefly.
        final int[] protocol = {-1};
        checks.add(check("status via PROXY v2", () -> {
            String json = null;
            for (int attempt = 1; json == null; attempt++) {
                try (McClient c = new McClient(port, null)) {
                    c.write(concat(proxyV2("203.0.113.10", 40001, port), c.handshakePacket(0, port, 1), c.packet(0x00, new byte[0])));
                    json = c.readStatus();
                } catch (final EOFException e) {
                    if (attempt == 20) throw e;
                    Thread.sleep(500);
                }
            }
            protocol[0] = protocolOf(json);
            if (protocol[0] < 0) return fail("got protocol " + protocol[0] + ": " + json);
            return server.awaitLine(l -> l.contains("real client /203.0.113.10:40001"), LOG_WAIT)
                    ? "" : fail("no 'real client /203.0.113.10:40001' log line");
        }));
        if (protocol[0] < 0) {
            checks.add(new Check("remaining probes", Status.SKIP, "need the protocol version from the first status ping"));
            return;
        }

        // Status through a PROXY v1 header, sent separately from the handshake.
        checks.add(check("status via PROXY v1", () -> {
            final String json;
            try (McClient c = new McClient(port, null)) {
                c.write(("PROXY TCP4 203.0.113.11 127.0.0.1 40002 " + port + "\r\n").getBytes(StandardCharsets.US_ASCII));
                Thread.sleep(200);
                c.write(concat(c.handshakePacket(protocol[0], port, 1), c.packet(0x00, new byte[0])));
                json = c.readStatus();
            }
            if (protocolOf(json) < 0) return fail("got " + json);
            return server.awaitLine(l -> l.contains("real client /203.0.113.11:40002"), LOG_WAIT)
                    ? "" : fail("no 'real client /203.0.113.11:40002' log line");
        }));

        // PROXY v2 LOCAL (health check): no client address, the connection is served as-is.
        checks.add(check("PROXY v2 LOCAL health check", () -> {
            final String json;
            try (McClient c = new McClient(port, null)) {
                c.write(concat(proxyV2Local(), c.handshakePacket(protocol[0], port, 1), c.packet(0x00, new byte[0])));
                json = c.readStatus();
            }
            if (protocolOf(json) < 0) return fail("got " + json);
            return server.awaitLine(l -> l.contains("PROXY LOCAL/health-check"), LOG_WAIT)
                    ? "" : fail("no 'PROXY LOCAL/health-check' log line");
        }));

        // Direct status ping: red X with the kick message as MOTD.
        checks.add(check("direct status shows red X", () -> {
            final String json;
            try (McClient c = new McClient(port, null)) {
                c.write(concat(c.handshakePacket(protocol[0], port, 1), c.packet(0x00, new byte[0])));
                json = c.readStatus();
            }
            if (protocolOf(json) != -1) return fail("expected protocol -1, got " + json);
            return json.contains(KICK_MESSAGE) ? "" : fail("kick message missing from " + json);
        }));

        // Direct pre-1.7 ping: closed without revealing the MOTD or player count.
        checks.add(check("direct legacy ping gets no answer", () -> {
            try (McClient c = new McClient(port, null)) {
                c.write(new byte[]{(byte) 0xFE, 0x01});
                return c.readsEof() ? "" : fail("server answered a legacy ping");
            }
        }));

        // Direct login: kicked with the configured message.
        checks.add(check("direct login is kicked", () -> {
            try (McClient c = new McClient(port, null)) {
                c.write(concat(c.handshakePacket(protocol[0], port, 2), c.loginStart("DirectPlayer")));
                final McClient.Packet p = c.readPacket();
                final String text = new String(p.payload(), StandardCharsets.UTF_8);
                if (p.id() != 0x00) return fail("expected login disconnect (0x00), got packet 0x" + Integer.toHexString(p.id()));
                return text.contains(KICK_MESSAGE) ? "" : fail("disconnect reason was " + text);
            }
        }));

        // Login through a PROXY v2 header: accepted, and vanilla itself logs the real address.
        checks.add(check("login via PROXY v2", () -> {
            try (McClient c = new McClient(port, null)) {
                c.write(concat(proxyV2("203.0.113.12", 40003, port), c.handshakePacket(protocol[0], port, 2), c.loginStart("ProxiedPlayer")));
                final McClient.Packet p = c.readPacket();
                if (p.id() == 0x00) return fail("kicked: " + new String(p.payload(), StandardCharsets.UTF_8));
                if (p.id() != 0x02 && p.id() != 0x03) return fail("unexpected login packet 0x" + Integer.toHexString(p.id()));
            }
            return server.awaitLine(l -> l.contains("203.0.113.12") && !l.contains("real client"), LOG_WAIT)
                    ? "" : fail("vanilla never logged the real address 203.0.113.12");
        }));

        // PROXY header from an address outside trusted_proxies: dropped without a response.
        final InetAddress untrusted = InetAddress.getByName("127.0.0.2");
        if (!canBind(untrusted)) {
            checks.add(new Check("untrusted PROXY header rejected", Status.SKIP, "cannot bind 127.0.0.2 on this machine"));
        } else {
            checks.add(check("untrusted PROXY header rejected", () -> {
                try (McClient c = new McClient(port, untrusted)) {
                    c.write(concat(proxyV2("203.0.113.13", 40004, port), c.handshakePacket(protocol[0], port, 1), c.packet(0x00, new byte[0])));
                    if (c.readsEof()) {
                        return server.awaitLine(l -> l.contains("Rejecting PROXY header from untrusted source"), LOG_WAIT)
                                ? "" : fail("connection closed but no rejection log line");
                    }
                    return fail("server answered a PROXY header from an untrusted address");
                }
            }));
        }
    }

    private static final Pattern[] ERROR_PATTERNS = {
            Pattern.compile("InvalidInjectionException|InvalidMixinException|MixinApplyError|MixinTransformerError"),
            Pattern.compile("Mixin apply .*failed", Pattern.CASE_INSENSITIVE),
            Pattern.compile("NoSuchMethodError|NoSuchFieldError|NoClassDefFoundError|AbstractMethodError|IncompatibleClassChangeError"),
            Pattern.compile("ERROR.*haproxycompat|haproxycompat.*ERROR", Pattern.CASE_INSENSITIVE),
    };

    // Netty probing for the macOS/Linux native transports on other platforms; harmless log4j noise.
    private static final Pattern IGNORED = Pattern.compile("io\\.netty\\.channel\\.(kqueue|epoll)");

    private static void checkLogForErrors(final Server server, final List<Check> checks) {
        final List<String> hits = new ArrayList<>();
        for (final String line : server.lines()) {
            if (IGNORED.matcher(line).find()) continue;
            for (final Pattern p : ERROR_PATTERNS) {
                if (p.matcher(line).find()) {
                    hits.add(line.strip());
                    break;
                }
            }
        }
        checks.add(hits.isEmpty()
                ? new Check("no mixin/linkage errors in log", Status.PASS, "")
                : new Check("no mixin/linkage errors in log", Status.FAIL, hits.size() + " line(s), first: " + hits.get(0)));
    }

    // ---------------------------------------------------------------- install

    record Installation(Path dir, String loaderVersion, List<String> launchArgs) {}

    private static Installation installNeoForge(final Target t, final Path root, final Path java) throws Exception {
        final String version = resolveNeoForgeVersion(t.mc);
        final Path dir = root.resolve("neoforge-" + t.mc + "-" + version);
        final String argsFile = "libraries/net/neoforged/neoforge/" + version + "/" + (WINDOWS ? "win_args.txt" : "unix_args.txt");
        if (!Files.exists(dir.resolve(".installed"))) {
            System.out.println("Installing NeoForge " + version + " into " + dir);
            Files.createDirectories(dir);
            final Path installer = root.resolve("cache/neoforge-" + version + "-installer.jar");
            download("https://maven.neoforged.net/releases/net/neoforged/neoforge/" + version
                    + "/neoforge-" + version + "-installer.jar", installer);
            final Process p = new ProcessBuilder(java.toString(), "-jar", installer.toString(), "--installServer", dir.toString())
                    .directory(dir.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(dir.resolve("installer-output.log").toFile())
                    .start();
            current = p;
            if (!p.waitFor(15, TimeUnit.MINUTES) || p.exitValue() != 0 || !Files.exists(dir.resolve(argsFile))) {
                p.destroyForcibly();
                throw new IOException("NeoForge installer failed, see " + dir.resolve("installer-output.log"));
            }
            Files.writeString(dir.resolve(".installed"), version);
        }
        return new Installation(dir, version, List.of("@" + argsFile));
    }

    private static Installation installFabric(final Target t, final Path root) throws Exception {
        final String loader = latestStable(fetch("https://meta.fabricmc.net/v2/versions/loader"));
        final String installer = latestStable(fetch("https://meta.fabricmc.net/v2/versions/installer"));
        final Path dir = root.resolve("fabric-" + t.mc + "-" + loader);
        if (!Files.exists(dir.resolve(".installed"))) {
            System.out.println("Installing Fabric Loader " + loader + " into " + dir);
            Files.createDirectories(dir);
            download("https://meta.fabricmc.net/v2/versions/loader/" + t.mc + "/" + loader + "/" + installer + "/server/jar",
                    dir.resolve("fabric-server-launch.jar"));
            Files.writeString(dir.resolve(".installed"), loader);
        }
        return new Installation(dir, loader, List.of("-jar", "fabric-server-launch.jar"));
    }

    private static String neoForgeMetadata;

    // MC 1.21.x maps to NeoForge 21.x.*, MC 26.a.b to NeoForge 26.a.b.*. Newest stable wins,
    // falling back to the newest beta when a line has no stable build yet.
    private static String resolveNeoForgeVersion(final String mc) throws Exception {
        if (neoForgeMetadata == null) {
            neoForgeMetadata = fetch("https://maven.neoforged.net/releases/net/neoforged/neoforge/maven-metadata.xml");
        }
        final String[] p = mc.split("\\.");
        final String prefix = p[0].equals("1")
                ? p[1] + "." + (p.length > 2 ? p[2] : "0") + "."
                : p[0] + "." + p[1] + "." + (p.length > 2 ? p[2] : "0") + ".";
        final List<String> candidates = new ArrayList<>();
        final Matcher m = Pattern.compile("<version>([^<]+)</version>").matcher(neoForgeMetadata);
        while (m.find()) {
            final String v = m.group(1);
            if (v.startsWith(prefix) && !v.contains("alpha") && !v.contains("snapshot")) candidates.add(v);
        }
        final Comparator<String> byNumber = Comparator.comparing(ServerTest::numericParts, ServerTest::compareParts);
        return candidates.stream().filter(v -> !v.contains("-")).max(byNumber)
                .or(() -> candidates.stream().max(byNumber))
                .orElseThrow(() -> new IOException("No NeoForge build found for Minecraft " + mc));
    }

    private static int[] numericParts(final String version) {
        return Stream.of(version.split("-")[0].split("\\.")).mapToInt(Integer::parseInt).toArray();
    }

    private static int compareParts(final int[] a, final int[] b) {
        for (int i = 0; i < Math.min(a.length, b.length); i++) {
            if (a[i] != b[i]) return Integer.compare(a[i], b[i]);
        }
        return Integer.compare(a.length, b.length);
    }

    private static String latestStable(final String json) throws IOException {
        final Matcher m = Pattern.compile("\"version\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"stable\"\\s*:\\s*true").matcher(json);
        if (!m.find()) throw new IOException("No stable version in Fabric meta response");
        return m.group(1);
    }

    private static void prepare(final Target t, final Path dir, final Path modJar, final int port) throws IOException {
        Files.writeString(dir.resolve("eula.txt"), "eula=true\n");
        Files.writeString(dir.resolve("server.properties"), String.join("\n",
                "server-port=" + port,
                "online-mode=false",
                "enforce-secure-profile=false",
                "white-list=false",
                "network-compression-threshold=-1",
                "log-ips=true",
                "level-type=minecraft\\:flat",
                "generate-structures=false",
                "view-distance=3",
                "simulation-distance=3",
                "spawn-protection=0",
                "sync-chunk-writes=false",
                "motd=HAProxyCompat server test",
                ""));

        final Path mods = Files.createDirectories(dir.resolve("mods"));
        try (Stream<Path> old = Files.list(mods)) {
            for (final Path f : old.filter(f -> f.getFileName().toString().startsWith("haproxycompat")).toList()) {
                Files.delete(f);
            }
        }
        Files.copy(modJar, mods.resolve(modJar.getFileName()), StandardCopyOption.REPLACE_EXISTING);

        final Path config = Files.createDirectories(dir.resolve("config"));
        if (t.loader.equals("neoforge")) {
            Files.writeString(config.resolve("haproxycompat-common.toml"), String.join("\n",
                    "[general]",
                    "\tenabled = true",
                    "\trequire_proxy_protocol = true",
                    "\ttrusted_proxies = [\"127.0.0.1/32\", \"::1/128\"]",
                    "\tlog_connections = true",
                    "\tkick_message = \"" + KICK_MESSAGE + "\"",
                    ""));
        } else {
            Files.writeString(config.resolve("haproxycompat.json"), String.join("\n",
                    "{",
                    "  \"enabled\": true,",
                    "  \"requireProxyProtocol\": true,",
                    "  \"trustedProxies\": [\"127.0.0.1/32\", \"::1/128\"],",
                    "  \"logConnections\": true,",
                    "  \"kickMessage\": \"" + KICK_MESSAGE + "\"",
                    "}",
                    ""));
        }
    }

    // ---------------------------------------------------------------- server process

    static final class Server {
        final Process process;
        final Path logFile;
        private final List<String> lines = new ArrayList<>();
        private final Writer stdin;

        private Server(final Process process, final Path logFile) {
            this.process = process;
            this.logFile = logFile;
            this.stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        }

        static Server start(final List<String> cmd, final Path dir) throws IOException {
            final Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
            current = p;
            final Server s = new Server(p, dir.resolve("servertest-latest.log"));
            final Thread reader = new Thread(() -> s.pump(p.getInputStream()), "server-output");
            reader.setDaemon(true);
            reader.start();
            return s;
        }

        private void pump(final InputStream in) {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                 Writer log = Files.newBufferedWriter(logFile, StandardCharsets.UTF_8)) {
                String line;
                while ((line = r.readLine()) != null) {
                    log.write(line);
                    log.write('\n');
                    log.flush();
                    synchronized (this) {
                        lines.add(line);
                        notifyAll();
                    }
                }
            } catch (final IOException ignored) {
                // Process ended.
            } finally {
                synchronized (this) {
                    notifyAll();
                }
            }
        }

        synchronized List<String> lines() {
            return List.copyOf(lines);
        }

        synchronized boolean hasLine(final Predicate<String> match) {
            return lines.stream().anyMatch(match);
        }

        synchronized boolean awaitLine(final Predicate<String> match, final Duration timeout) throws InterruptedException {
            final long deadline = System.nanoTime() + timeout.toNanos();
            int seen = 0;
            while (true) {
                for (; seen < lines.size(); seen++) {
                    if (match.test(lines.get(seen))) return true;
                }
                final long left = deadline - System.nanoTime();
                if (left <= 0 || !process.isAlive()) return false;
                wait(Math.max(1, Math.min(TimeUnit.NANOSECONDS.toMillis(left), 1000)));
            }
        }

        boolean alive() {
            return process.isAlive();
        }

        // Sends "stop" and waits; returns false if the process had to be killed.
        boolean stop() {
            if (!process.isAlive()) return true;
            try {
                stdin.write("stop\n");
                stdin.flush();
                if (process.waitFor(90, TimeUnit.SECONDS)) return true;
            } catch (final IOException | InterruptedException ignored) {
                // Fall through to kill.
            }
            killCurrent();
            return false;
        }
    }

    private static void killCurrent() {
        final Process p = current;
        if (p != null && p.isAlive()) {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
        }
    }

    // ---------------------------------------------------------------- Minecraft protocol client

    static final class McClient implements AutoCloseable {
        record Packet(int id, byte[] payload) {}

        private final Socket socket = new Socket();
        private final DataOutputStream out;
        private final DataInputStream in;

        McClient(final int port, final InetAddress bindLocal) throws IOException {
            if (bindLocal != null) socket.bind(new InetSocketAddress(bindLocal, 0));
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5000);
            socket.setSoTimeout(15000);
            out = new DataOutputStream(socket.getOutputStream());
            in = new DataInputStream(socket.getInputStream());
        }

        void write(final byte[] bytes) throws IOException {
            out.write(bytes);
            out.flush();
        }

        byte[] packet(final int id, final byte[] payload) {
            final ByteArrayOutputStream body = new ByteArrayOutputStream();
            writeVarInt(body, id);
            body.writeBytes(payload);
            final ByteArrayOutputStream framed = new ByteArrayOutputStream();
            writeVarInt(framed, body.size());
            framed.writeBytes(body.toByteArray());
            return framed.toByteArray();
        }

        byte[] handshakePacket(final int protocol, final int port, final int intent) {
            final ByteArrayOutputStream b = new ByteArrayOutputStream();
            writeVarInt(b, protocol);
            writeString(b, "localhost");
            b.write((port >> 8) & 0xFF);
            b.write(port & 0xFF);
            writeVarInt(b, intent);
            return packet(0x00, b.toByteArray());
        }

        byte[] loginStart(final String name) {
            final ByteArrayOutputStream b = new ByteArrayOutputStream();
            writeString(b, name);
            final UUID id = UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
            for (final long half : new long[]{id.getMostSignificantBits(), id.getLeastSignificantBits()}) {
                for (int i = 7; i >= 0; i--) b.write((int) (half >>> (i * 8)) & 0xFF);
            }
            return packet(0x00, b.toByteArray());
        }

        Packet readPacket() throws IOException {
            final int length = readVarInt(in);
            final byte[] data = in.readNBytes(length);
            if (data.length != length) throw new EOFException("connection closed mid-packet");
            final DataInputStream body = new DataInputStream(new java.io.ByteArrayInputStream(data));
            final int id = readVarInt(body);
            return new Packet(id, body.readAllBytes());
        }

        String readStatus() throws IOException {
            final Packet p = readPacket();
            if (p.id != 0x00) throw new IOException("expected status response, got packet 0x" + Integer.toHexString(p.id));
            final DataInputStream body = new DataInputStream(new java.io.ByteArrayInputStream(p.payload));
            final int len = readVarInt(body);
            return new String(body.readNBytes(len), StandardCharsets.UTF_8);
        }

        // True when the server closes the connection without sending anything.
        boolean readsEof() throws IOException {
            try {
                return in.read() == -1;
            } catch (final SocketException e) {
                return true; // Connection reset.
            } catch (final SocketTimeoutException e) {
                return false;
            }
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }

        private static void writeVarInt(final ByteArrayOutputStream out, int value) {
            while ((value & ~0x7F) != 0) {
                out.write((value & 0x7F) | 0x80);
                value >>>= 7;
            }
            out.write(value);
        }

        private static void writeString(final ByteArrayOutputStream out, final String s) {
            final byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
            writeVarInt(out, bytes.length);
            out.writeBytes(bytes);
        }

        private static int readVarInt(final DataInputStream in) throws IOException {
            int value = 0;
            for (int i = 0; i < 5; i++) {
                final int b = in.read();
                if (b < 0) throw new EOFException("connection closed");
                value |= (b & 0x7F) << (7 * i);
                if ((b & 0x80) == 0) return value;
            }
            throw new IOException("VarInt too long");
        }
    }

    private static final byte[] V2_SIGNATURE = {0x0D, 0x0A, 0x0D, 0x0A, 0x00, 0x0D, 0x0A, 0x51, 0x55, 0x49, 0x54, 0x0A};

    private static byte[] proxyV2(final String srcIp, final int srcPort, final int dstPort) throws IOException {
        final ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.writeBytes(V2_SIGNATURE);
        b.write(0x21); // version 2, PROXY
        b.write(0x11); // TCP over IPv4
        b.write(0);
        b.write(12);
        b.writeBytes(InetAddress.getByName(srcIp).getAddress());
        b.writeBytes(InetAddress.getByName("127.0.0.1").getAddress());
        b.write((srcPort >> 8) & 0xFF);
        b.write(srcPort & 0xFF);
        b.write((dstPort >> 8) & 0xFF);
        b.write(dstPort & 0xFF);
        return b.toByteArray();
    }

    private static byte[] proxyV2Local() {
        final ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.writeBytes(V2_SIGNATURE);
        b.write(0x20); // version 2, LOCAL
        b.write(0x00); // UNSPEC
        b.write(0);
        b.write(0);
        return b.toByteArray();
    }

    // ---------------------------------------------------------------- helpers

    @FunctionalInterface
    interface Probe {
        // Returns "" on success, or throws ProbeFailure via fail(...).
        String run() throws Exception;
    }

    static final class ProbeFailure extends Exception {
        ProbeFailure(final String message) {
            super(message);
        }
    }

    private static String fail(final String message) throws ProbeFailure {
        throw new ProbeFailure(message);
    }

    private static Check check(final String name, final Probe probe) {
        try {
            probe.run();
            return new Check(name, Status.PASS, "");
        } catch (final ProbeFailure e) {
            return new Check(name, Status.FAIL, e.getMessage());
        } catch (final Exception e) {
            return new Check(name, Status.FAIL, e.toString());
        }
    }

    private static int protocolOf(final String statusJson) {
        final Matcher m = Pattern.compile("\"protocol\"\\s*:\\s*(-?\\d+)").matcher(statusJson);
        return m.find() ? Integer.parseInt(m.group(1)) : Integer.MIN_VALUE;
    }

    private static byte[] concat(final byte[]... parts) {
        final ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (final byte[] p : parts) b.writeBytes(p);
        return b.toByteArray();
    }

    private static boolean canBind(final InetAddress address) {
        try (Socket s = new Socket()) {
            s.bind(new InetSocketAddress(address, 0));
            return true;
        } catch (final IOException e) {
            return false;
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private static String fetch(final String url) throws IOException, InterruptedException {
        return withRetries(url, () -> {
            final HttpResponse<String> r = HTTP.send(request(url), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) throw new IOException("HTTP " + r.statusCode() + " for " + url);
            return r.body();
        });
    }

    private static void download(final String url, final Path target) throws IOException, InterruptedException {
        if (Files.exists(target)) return;
        final Path tmp = target.resolveSibling(target.getFileName() + ".part");
        withRetries(url, () -> {
            final HttpResponse<Path> r = HTTP.send(request(url), HttpResponse.BodyHandlers.ofFile(tmp));
            if (r.statusCode() != 200) {
                Files.deleteIfExists(tmp);
                throw new IOException("HTTP " + r.statusCode() + " for " + url);
            }
            return null;
        });
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
    }

    @FunctionalInterface
    interface Request<T> {
        T send() throws IOException, InterruptedException;
    }

    // Maven and Fabric meta occasionally answer with a transient error.
    private static <T> T withRetries(final String url, final Request<T> request) throws IOException, InterruptedException {
        for (int attempt = 1; ; attempt++) {
            try {
                return request.send();
            } catch (final IOException e) {
                if (attempt == 4) throw e;
                System.out.println("Retrying " + url + " (" + e.getMessage() + ")");
                Thread.sleep(2000L * attempt);
            }
        }
    }

    private static HttpRequest request(final String url) {
        return HttpRequest.newBuilder(URI.create(url))
                .header("User-Agent", "HAProxyCompat-servertest (github.com/Atmerek/HAProxyCompat)")
                .timeout(Duration.ofMinutes(5))
                .build();
    }

    private static String required(final String key) {
        final String v = System.getProperty(key);
        if (v == null || v.isBlank()) throw new IllegalStateException("Missing -D" + key + " (run via ./gradlew serverTest)");
        return v;
    }

    private static Duration since(final long startNanos) {
        return Duration.ofNanos(System.nanoTime() - startNanos);
    }
}
