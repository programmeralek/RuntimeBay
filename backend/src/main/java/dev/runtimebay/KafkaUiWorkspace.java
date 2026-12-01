package dev.runtimebay;

import com.google.gson.*;
import com.sun.net.httpserver.HttpExchange;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Runs the maintained Kafbat UI beside a linked Kafka container and exposes it only through the authenticated app gateway. */
final class KafkaUiWorkspace implements AutoCloseable {
    static final String VERSION = "1.5.1";
    static final String IMAGE = "docker.io/kafbat/kafka-ui:v1.5.1@sha256:c0585fdfed6a9b8adedc3b0965113d4a84f292d61e58a2c7dcc603394defb7d1";
    record View(String state, String message, String framePath, String version) {}
    private static final class Session {
        final String key, projectId, linkId, containerName, prefix, cookieName, gate = secret();
        final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
        volatile String state = "closed", message = "Open Kafbat UI to manage this Kafka container.";
        volatile URI origin;
        volatile Process forward;
        volatile WorkflowContainers.Link link;
        Session(String projectId, String linkId) {
            this.projectId = projectId; this.linkId = linkId; key = projectId + "-" + linkId;
            containerName = "runtimebay-kafbat-" + linkId.replaceAll("[^a-zA-Z0-9]", "").substring(0, 16);
            prefix = "/kafka/" + projectId + "/" + linkId + "/"; cookieName = "runtimebay-kafka-" + linkId;
        }
        View view() { return new View(state, message, state.equals("ready") ? prefix : null, VERSION); }
    }
    private final DockerService docker;
    private final WorkflowContainers containers;
    private final MachineHosts hosts;
    private final HostPasswords passwords;
    private final Path controls;
    private final String appOrigin;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final ExecutorService jobs = Executors.newVirtualThreadPerTaskExecutor();
    private final Set<Process> forwards = ConcurrentHashMap.newKeySet();
    private volatile boolean closing;

    KafkaUiWorkspace(DockerService docker, WorkflowContainers containers, MachineHosts hosts, HostPasswords passwords, Path controls, String appOrigin) {
        this.docker = docker; this.containers = containers; this.hosts = hosts; this.passwords = passwords; this.controls = controls; this.appOrigin = appOrigin;
    }
    private Session session(String projectId, String linkId) {
        if (projectId == null || !projectId.matches("[A-Za-z0-9-]{1,80}") || linkId == null || !linkId.matches("[A-Za-z0-9-]{1,80}")) throw new ApiException(400, "Invalid Kafka container selection");
        return sessions.computeIfAbsent(projectId + "/" + linkId, ignored -> new Session(projectId, linkId));
    }
    View status(String projectId, String linkId) {
        Session value = session(projectId, linkId);
        if (value.state.equals("ready") && (value.origin == null || value.forward != null && !value.forward.isAlive())) {
            value.state = "failed"; value.message = "The Kafka UI connection stopped. Open it again to reconnect.";
        }
        return value.view();
    }
    View start(String projectId, WorkflowContainers.Link link) {
        if (closing) throw new ApiException(503, "Kafka workspaces are shutting down");
        if (!isKafka(link)) throw new ApiException(400, "Kafka UI is available for Kafka containers only");
        Session value = session(projectId, link.id());
        synchronized (value) {
            if (value.state.equals("ready") && value.origin != null && (value.forward == null || value.forward.isAlive())) return value.view();
            value.link = link; value.state = "starting"; value.message = "Preparing Kafbat UI and connecting to Kafka…";
        }
        try { launch(value, link); }
        catch (Exception error) {
            stopResources(value);
            value.state = "failed";
            value.message = error instanceof ApiException ? error.getMessage() : "Kafbat UI could not connect to this Kafka container. Check its advertised listener and Docker network.";
        }
        return value.view();
    }
    private void launch(Session value, WorkflowContainers.Link link) throws Exception {
        JsonObject kafka = docker.inspectLinked(link), config = child(kafka, "Config"), state = child(kafka, "State");
        if (!bool(state, "Running")) throw new ApiException(409, "Start the Kafka container before opening its UI.");
        JsonObject networkSettings = child(kafka, "NetworkSettings"), networkMap = child(networkSettings, "Networks");
        String network = networkMap.keySet().stream().sorted().findFirst().orElse("bridge");
        if (network.equals("host")) throw new ApiException(409, "Kafka uses host networking. Kafbat UI needs a dedicated container network to connect safely.");
        String kafkaName = text(kafka, "Name").replaceFirst("^/", "");
        if (!kafkaName.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")) throw new ApiException(409, "Kafka container name is not supported for automatic connection.");
        int port = brokerPort(child(config, "ExposedPorts"));
        String broker = "runtimebay-kafka:" + port;
        String prefix = value.prefix.substring(0, value.prefix.length() - 1);
        var run = new ArrayList<>(List.of("container", "run", "--detach", "--rm", "--name", value.containerName,
            "--label", "dev.runtimebay.component=kafka-workspace", "--label", "dev.runtimebay.project=" + value.projectId,
            "--label", "dev.runtimebay.kafka-link=" + link.id(), "--publish", "127.0.0.1::8080", "--network", network,
            "--env", "KAFKA_CLUSTERS_0_NAME=" + safeClusterName(link.name()), "--env", "KAFKA_CLUSTERS_0_BOOTSTRAPSERVERS=" + broker,
            "--env", "SERVER_SERVLET_CONTEXT_PATH=" + prefix, IMAGE));
        if (network.equals("bridge")) { int at = run.indexOf("--env"); run.addAll(at, List.of("--link", kafkaName, "--link", kafkaName + ":runtimebay-kafka")); }
        // On user-defined networks Docker DNS provides the stable alias.
        else { run.add(run.indexOf("--env"), "--network-alias"); run.add(run.indexOf("--env"), "runtimebay-kafka"); }
        value.message = "Downloading Kafbat UI on the same Docker host…";
        try { docker.runLinked(link, List.of("image", "inspect", IMAGE), Duration.ofSeconds(20)); }
        catch (ApiException missing) { docker.runLinked(link, List.of("image", "pull", IMAGE), Duration.ofMinutes(8)); }
        docker.runLinked(link, run, Duration.ofMinutes(6));
        String published = docker.runLinked(link, List.of("container", "port", value.containerName, "8080/tcp"), Duration.ofSeconds(20)).stdout().strip();
        var match = java.util.regex.Pattern.compile("127\\.0\\.0\\.1:([0-9]{1,5})").matcher(published);
        if (!match.find()) throw new ApiException(502, "Kafbat UI started without a loopback-only web port. It was stopped for safety.");
        int remotePort = Integer.parseInt(match.group(1));
        HostRegistry.Host sshHost = docker.sshHost(link.context(), link.endpoint());
        if (sshHost == null) value.origin = URI.create("http://127.0.0.1:" + remotePort);
        else {
            int localPort = freePort(); passwords.restore(sshHost);
            var command = new ArrayList<>(HostRegistry.sshArguments(sshHost, false, controls)); int destination = command.indexOf("--");
            command.addAll(destination, List.of("-N", "-o", "ExitOnForwardFailure=yes", "-o", "BatchMode=yes", "-L", "127.0.0.1:" + localPort + ":127.0.0.1:" + remotePort));
            ProcessBuilder builder = new ProcessBuilder(command); builder.environment().keySet().removeIf(key -> key.startsWith("RUNTIMEBAY_"));
            builder.environment().put("PATH", "/opt/homebrew/bin:/usr/local/bin:" + builder.environment().getOrDefault("PATH", "/usr/bin:/bin:/usr/sbin:/sbin")); passwords.configure(builder, sshHost.id());
            value.forward = builder.start(); forwards.add(value.forward); Process forward = value.forward;
            jobs.submit(() -> { try { forward.getErrorStream().transferTo(OutputStream.nullOutputStream()); forward.waitFor(); } catch (Exception ignored) {} finally { forwards.remove(forward); } });
            value.origin = URI.create("http://127.0.0.1:" + localPort);
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (!closing && System.nanoTime() < deadline) {
            try {
                var response = value.client.send(HttpRequest.newBuilder(value.origin.resolve(prefix + "/")).timeout(Duration.ofSeconds(3)).GET().build(), HttpResponse.BodyHandlers.discarding());
                if (response.statusCode() == 200) { value.state = "ready"; value.message = "Kafbat UI · Kafka topics, messages, brokers and consumer groups"; return; }
            } catch (IOException ignored) { }
            if (value.forward != null && !value.forward.isAlive()) throw new ApiException(502, "Could not open a secure SSH path to the Kafka UI on this host.");
            Thread.sleep(300);
        }
        throw new ApiException(502, "Kafbat UI did not become ready. Check the Kafka container network and advertised listeners.");
    }
    private static int brokerPort(JsonObject exposed) {
        if (exposed.has("9092/tcp")) return 9092;
        if (exposed.has("9094/tcp")) return 9094;
        return 9092;
    }
    private static String safeClusterName(String name) { String value = name.replaceAll("[^A-Za-z0-9_.-]", "-"); return value.isBlank() ? "Kafka" : value.substring(0, Math.min(value.length(), 80)); }
    private static boolean isKafka(WorkflowContainers.Link link) { return (link.image() + " " + link.name()).toLowerCase(Locale.ROOT).matches(".*(^|[^a-z])(kafka|cp-kafka)([^a-z]|$).*"); }
    void authorizeFrame(HttpExchange exchange, String projectId, String linkId) {
        Session value = session(projectId, linkId);
        exchange.getResponseHeaders().add("Set-Cookie", value.cookieName + "=" + value.gate + "; Path=" + value.prefix + "; HttpOnly; SameSite=Strict");
    }
    void proxy(HttpExchange exchange) throws Exception {
        String path = exchange.getRequestURI().getPath(); String[] parts = path.split("/", 5);
        if (parts.length < 5 || !parts[1].equals("kafka")) throw new ApiException(404, "Kafka UI not found");
        Session value = sessions.get(parts[2] + "/" + parts[3]); if (value == null) throw new ApiException(404, "Kafka UI not found");
        String requestOrigin = exchange.getRequestHeaders().getFirst("Origin"); if (requestOrigin != null && !appOrigin.equals(requestOrigin)) throw new ApiException(403, "Invalid origin");
        String cookies = exchange.getRequestHeaders().getFirst("Cookie");
        String credential = cookies == null ? "" : Arrays.stream(cookies.split(";")).map(String::trim).filter(item -> item.startsWith(value.cookieName + "=")).findFirst().orElse("");
        if (!MessageDigest.isEqual((value.cookieName + "=" + value.gate).getBytes(StandardCharsets.UTF_8), credential.getBytes(StandardCharsets.UTF_8))) throw new ApiException(401, "Open Kafbat UI from Runtime Bay");
        if (!value.state.equals("ready") || value.origin == null) throw new ApiException(503, "Kafbat UI is not running");
        if ("websocket".equalsIgnoreCase(exchange.getRequestHeaders().getFirst("Upgrade"))) throw new ApiException(426, "Kafbat UI's websocket transport is not available through this workspace");
        String raw = exchange.getRequestURI().getRawPath();
        if (!raw.startsWith(value.prefix) || path.contains("..") || path.indexOf('\\') >= 0 || raw.toLowerCase(Locale.ROOT).matches(".*%(2f|5c).*")) throw new ApiException(400, "Invalid Kafka UI path");
        String query = exchange.getRequestURI().getRawQuery(); URI upstream = URI.create(value.origin + raw + (query == null ? "" : "?" + query)); String method = exchange.getRequestMethod();
        if (!List.of("GET", "HEAD", "POST", "PUT", "DELETE", "PATCH", "OPTIONS").contains(method)) throw new ApiException(405, "Method not allowed");
        HttpRequest.Builder request = HttpRequest.newBuilder(upstream).timeout(Duration.ofSeconds(120));
        for (String header : List.of("Content-Type", "Accept", "Accept-Language", "Range", "If-None-Match")) { String headerValue = exchange.getRequestHeaders().getFirst(header); if (headerValue != null) request.header(header, headerValue); }
        request.header("Origin", value.origin.toString()); request.method(method, List.of("GET", "HEAD").contains(method) ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofInputStream(exchange::getRequestBody));
        HttpResponse<InputStream> response = value.client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        for (String header : List.of("Content-Type", "Content-Disposition", "Content-Range", "Accept-Ranges", "ETag")) response.headers().firstValue(header).ifPresent(v -> exchange.getResponseHeaders().set(header, v));
        response.headers().firstValue("Location").ifPresent(location -> { URI target = upstream.resolve(location); if (target.getRawPath().startsWith(value.prefix) && Objects.equals(target.getHost(), upstream.getHost()) && target.getPort() == upstream.getPort()) exchange.getResponseHeaders().set("Location", target.getRawPath() + (target.getRawQuery() == null ? "" : "?" + target.getRawQuery())); });
        exchange.getResponseHeaders().set("Content-Security-Policy", "default-src 'self' data: blob:; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self' data:; connect-src 'self'; worker-src 'self' blob:; object-src 'none'; base-uri 'self'; frame-ancestors 'self'");
        try (InputStream input = response.body()) { boolean empty = method.equals("HEAD") || List.of(204, 304).contains(response.statusCode()); exchange.sendResponseHeaders(response.statusCode(), empty ? -1 : 0); if (!empty) input.transferTo(exchange.getResponseBody()); }
    }
    View stop(String projectId, String linkId) {
        Session value = session(projectId, linkId); stopResources(value); value.state = "closed"; value.message = "Kafbat UI closed. The Kafka container was left running."; return value.view();
    }
    private void stopResources(Session value) {
        Process forward = value.forward; value.forward = null;
        if (forward != null) { forward.destroy(); try { if (!forward.waitFor(1, TimeUnit.SECONDS)) forward.destroyForcibly(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); forward.destroyForcibly(); } forwards.remove(forward); }
        value.origin = null;
        if (value.link != null) try { docker.runLinked(value.link, List.of("container", "rm", "--force", value.containerName), Duration.ofSeconds(30)); } catch (Exception ignored) { }
    }
    private static int freePort() throws IOException { try (ServerSocket socket = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) { return socket.getLocalPort(); } }
    private static String secret() { byte[] bytes = new byte[32]; new SecureRandom().nextBytes(bytes); return HexFormat.of().formatHex(bytes); }
    private static boolean bool(JsonObject value, String key) { return value.has(key) && !value.get(key).isJsonNull() && value.get(key).getAsBoolean(); }
    private static String text(JsonObject value, String key) { JsonElement element = value.get(key); return element == null || element.isJsonNull() ? "" : element.getAsString(); }
    private static JsonObject child(JsonObject value, String key) { return value.has(key) && value.get(key).isJsonObject() ? value.getAsJsonObject(key) : new JsonObject(); }
    @Override public void close() { closing = true; sessions.values().parallelStream().forEach(this::stopResources); forwards.forEach(Process::destroyForcibly); jobs.shutdownNow(); sessions.values().forEach(value -> value.client.shutdownNow()); }
}
