package dev.buildcache;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
final class ReplicaSet {
    private static final Logger LOG = LoggerFactory.getLogger(ReplicaSet.class);
    private final Map<String, URI> nodes = new TreeMap<>();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    private final CacheMetrics metrics;
    ReplicaSet(@Value("${cache.nodes:}") String config, CacheMetrics metrics) {
        this.metrics = metrics;
        if (config.isBlank()) return;
        for (String entry : config.split(",")) {
            String[] parts = entry.split("=", 2);
            if (parts.length != 2 || !parts[0].matches("[a-zA-Z0-9_-]+"))
                throw new IllegalArgumentException("Expected node-id=http://host:port");
            URI uri = URI.create(parts[1]);
            if (!"http".equals(uri.getScheme()) || uri.getHost() == null || uri.getPort() < 1
                    || !uri.getPath().isEmpty() || uri.getUserInfo() != null || uri.getQuery() != null
                    || uri.getFragment() != null || nodes.containsValue(uri) || nodes.put(parts[0], uri) != null)
                throw new IllegalArgumentException("Expected unique node IDs and HTTP endpoints");
        }
        if (nodes.size() != 3) throw new IllegalArgumentException("Three storage nodes required");
    }

    boolean enabled() { return !nodes.isEmpty(); }
    String topology() { return String.join(",", nodes.keySet()); }

    private String score(String hash, String node) {
        return HexFormat.of().formatHex(ResultReferences.sha256().digest(
                (hash + ":" + node).getBytes(StandardCharsets.UTF_8)));
    }

    List<String> pair(String hash) {
        return nodes.keySet().stream().sorted(Comparator.<String,String>comparing(n -> score(hash, n))
                .reversed().thenComparing(Comparator.naturalOrder())).limit(2).toList();
    }

    private URI endpoint(String node, String hash) {
        return nodes.get(node).resolve("/cas/" + hash);
    }

    List<String> write(String hash, Path file) throws IOException {
        List<String> pair = pair(hash);
        for (String node : pair) {
            put(node, hash, HttpRequest.BodyPublishers.ofFile(file), Duration.ofSeconds(15));
        }
        return pair;
    }

    private void put(String node, String hash, HttpRequest.BodyPublisher body, Duration timeout) throws IOException {
        var request = HttpRequest.newBuilder(endpoint(node, hash)).timeout(timeout).PUT(body).build();
        int status = status(request);
        if (status == 507) throw new ResponseStatusException(HttpStatus.INSUFFICIENT_STORAGE, "Replica disk full");
        if (status != 204) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Replica write failed");
    }

    private int status(HttpRequest request) throws IOException {
        try {
            return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } catch (IOException e) {
            return 503;
        }
    }

    Set<String> members() { return Set.copyOf(nodes.keySet()); }

    String inventory(String node, String after) throws IOException {
        var req = HttpRequest.newBuilder(nodes.get(node).resolve("/internal/inventory?after=" + after))
                .timeout(Duration.ofSeconds(10)).GET().build();
        try {
            var response = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) throw new IOException("Inventory unavailable on " + node);
            return response.body();
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
    }

    int check(String node, String hash) throws IOException {
        return status(HttpRequest.newBuilder(nodes.get(node).resolve("/internal/check/" + hash))
                .timeout(Duration.ofSeconds(20)).GET().build());
    }

    boolean remove(String node, String hash) throws IOException {
        return status(HttpRequest.newBuilder(nodes.get(node).resolve("/internal/blob/" + hash))
                .timeout(Duration.ofSeconds(5)).DELETE().build()) == 204;
    }

    void restore(String node, String hash, Path file, long rate) throws IOException {
        long size = Files.size(file);
        var source = HttpRequest.BodyPublishers.ofInputStream(() -> {
            try {
                return new FilterInputStream(Files.newInputStream(file)) {
                    final long start = System.nanoTime();
                    long count;
                    @Override public int read(byte[] buf, int off, int len) throws IOException {
                        int n = super.read(buf, off, Math.min(len, 16384));
                        if (n > 0) {
                            count += n;
                            pace(start, count, rate);
                        }
                        return n;
                    }
                };
            } catch (IOException e) { throw new UncheckedIOException(e); }
        });
        put(node, hash, HttpRequest.BodyPublishers.fromPublisher(source, size),
                Duration.ofSeconds(30 + size / rate));
    }

    private static void pace(long start, long bytes, long rate) throws IOException {
        long wait = (long)(bytes * 1e9 / rate) - (System.nanoTime() - start);
        if (wait <= 0) return;
        try { TimeUnit.NANOSECONDS.sleep(wait); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
    }

    void download(String hash, ActionIndex.Copies copies, Path target) throws IOException {
        download(hash, copies, target, 0);
    }

    void download(String hash, ActionIndex.Copies copies, Path target, long rate) throws IOException {
        for (String node : List.of(copies.first(), copies.second())) {
            HttpURLConnection conn = (HttpURLConnection) endpoint(node, hash).toURL().openConnection(Proxy.NO_PROXY);
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(3000);
            conn.setInstanceFollowRedirects(false);
            long start = System.nanoTime();
            long deadline = start + TimeUnit.SECONDS.toNanos(15 + (rate == 0 ? 0 : copies.size()/rate));
            try {
                if (conn.getResponseCode() != 200 || conn.getContentLengthLong() != copies.size())
                    throw new IOException("Missing or wrong length");
                var digest = ResultReferences.sha256();
                long count = 0;
                try (var input = conn.getInputStream(); var out = Files.newOutputStream(target)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = input.read(buf)) != -1) {
                        count += n;
                        if (count > copies.size() || System.nanoTime() > deadline) throw new IOException("Read limit");
                        if (rate > 0) pace(start, count, rate);
                        digest.update(buf, 0, n);
                        out.write(buf, 0, n);
                    }
                }
                if (count != copies.size() || !HexFormat.of().formatHex(digest.digest()).equals(hash))
                    throw new IOException("Digest mismatch");
                LOG.info("Replica GET served node={} hash={}", node, hash);
                return;
            } catch (IOException failure) {
                if (node.equals(copies.first())) metrics.retries.increment();
                LOG.warn("Replica GET failed node={} hash={}", node, hash);
            } finally {
                conn.disconnect();
            }
        }
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "No readable confirmed replica");
    }
}
