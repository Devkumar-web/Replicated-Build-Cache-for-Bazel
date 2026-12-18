package dev.buildcache;

import build.bazel.remote.execution.v2.*;
import com.google.protobuf.ByteString;
import java.io.ByteArrayInputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static java.util.concurrent.TimeUnit.SECONDS;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "cache.max-bytes=131072")
class CacheHttpTest {
    @TempDir static Path data;
    @LocalServerPort int port;
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @DynamicPropertySource
    static void root(DynamicPropertyRegistry properties) {
        properties.add("cache.root", () -> data.toString());
    }

    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private HttpResponse<byte[]> request(String method, String path, HttpRequest.BodyPublisher body)
            throws Exception {
        URI uri = URI.create("http://127.0.0.1:" + port + "/" + path);
        return client.send(HttpRequest.newBuilder(uri).method(method, body).build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<byte[]> get(String path) throws Exception {
        return request("GET", path, BodyPublishers.noBody());
    }

    private int put(String path, byte[] bytes) throws Exception {
        return request("PUT", path, BodyPublishers.ofByteArray(bytes)).statusCode();
    }

    private static byte[] raw(String value) {
        return ActionResult.newBuilder().setStdoutRaw(ByteString.copyFromUtf8(value)).build().toByteArray();
    }

    private static Digest digest(byte[] value) throws Exception {
        return Digest.newBuilder().setHash(hash(value)).setSizeBytes(value.length).build();
    }

    @Test void validatesTreeDescendantsAndExternalStreamsBeforeReplacingAction() throws Exception {
        byte[] leaf = {17};
        Digest content = digest(leaf);
        Directory child = Directory.newBuilder().addFiles(FileNode.newBuilder().setName("report").setDigest(content)).build();
        Directory root = Directory.newBuilder().addDirectories(DirectoryNode.newBuilder()
                .setName("nested").setDigest(digest(child.toByteArray()))).build();
        byte[] tree = Tree.newBuilder().setRoot(root).addChildren(child).build().toByteArray();
        byte[] stdout = {22}, stderr = {23};
        var result = ActionResult.newBuilder().addOutputDirectories(OutputDirectory.newBuilder()
                .setPath("out").setTreeDigest(digest(tree))).setStdoutDigest(digest(stdout)).setStderrDigest(digest(stderr));
        String path = "ac/" + hash(tree);
        assertThat(put(path, raw("old"))).isEqualTo(204);
        for (byte[] bytes : new byte[][]{tree, stdout, stderr, leaf}) {
            assertThat(put(path, result.build().toByteArray())).isEqualTo(409);
            assertThat(get(path).body()).isEqualTo(raw("old"));
            assertThat(put("cas/" + hash(bytes), bytes)).isEqualTo(204);
        }
        byte[] valid = result.build().toByteArray();
        assertThat(put(path, valid)).isEqualTo(204);
        assertThat(get(path).body()).isEqualTo(valid);
        assertThat(put(path, new byte[]{(byte) 255})).isEqualTo(400);
        byte[] badTree = Tree.newBuilder().setRoot(root).build().toByteArray();
        assertThat(put("cas/" + hash(badTree), badTree)).isEqualTo(204);
        result.getOutputDirectoriesBuilder(0).setTreeDigest(digest(badTree));
        assertThat(put(path, result.build().toByteArray())).isEqualTo(400);
        assertThat(get(path).body()).isEqualTo(valid);
        Files.delete(data.resolve("cas").resolve(content.getHash()));
        assertThat(get(path).statusCode()).isEqualTo(404);
    }

    @Test void rejectsUnsupportedAndMissingFileReferences() throws Exception {
        String path = "ac/" + "1".repeat(64);
        byte[] value = {96};
        var output = OutputFile.newBuilder().setPath("report").setDigest(digest(value));
        var result = ActionResult.newBuilder().addOutputFiles(output);
        assertThat(put(path, result.build().toByteArray())).isEqualTo(409);
        assertThat(put("cas/" + hash(value), value)).isEqualTo(204);
        assertThat(put(path, result.build().toByteArray())).isEqualTo(204);
        result.getOutputFilesBuilder(0).setDigest(digest(value).toBuilder().setSizeBytes(5));
        assertThat(put(path, result.build().toByteArray())).isEqualTo(409);
        assertThat(put(path, ActionResult.newBuilder().addOutputSymlinks(OutputSymlink.newBuilder()
                .setPath("link").setTarget("other")).build().toByteArray())).isEqualTo(400);
    }

    @Test void implicitEmptyBlobIsAvailableWithoutUpload() throws Exception {
        byte[] bytes = {};
        Digest empty = digest(bytes);
        String path = "ac/" + hash("empty stream".getBytes(StandardCharsets.UTF_8));
        byte[] result = ActionResult.newBuilder().setStdoutDigest(empty).setStderrDigest(empty).build().toByteArray();
        assertThat(get("cas/" + empty.getHash()).statusCode()).isEqualTo(200);
        assertThat(put(path, result)).isEqualTo(204);
        assertThat(get(path).body()).isEqualTo(result);
    }

    @Test void failedReferenceInsertRollsBackActionReplacement() throws Exception {
        byte[] sample = {41};
        String key = hash(sample);
        String path = "ac/" + key;
        assertThat(put("cas/" + key, sample)).isEqualTo(204);
        assertThat(put(path, raw("prior"))).isEqualTo(204);
        byte[] next = ActionResult.newBuilder().setStderrDigest(digest(sample)).build().toByteArray();
        try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + data.resolve("actions.sqlite"));
             var sql = db.createStatement()) {
            sql.execute("CREATE TRIGGER fail_reference BEFORE INSERT ON refs BEGIN SELECT RAISE(ABORT,'test'); END");
            try {
                assertThat(put(path, next)).isEqualTo(500);
                assertThat(get(path).body()).isEqualTo(raw("prior"));
            } finally {
                sql.execute("DROP TRIGGER fail_reference");
            }
        }
        assertThat(put(path, next)).isEqualTo(204);
        assertThat(get(path).body()).isEqualTo(next);
    }

    @Test void parallelPublicationsRemainWhole() throws Exception {
        byte[] bytes = {72, 73};
        String key = hash(bytes);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(6)) {
            var jobs = new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
            for (int i = 0; i < 12; i++) {
                byte[] result = raw(i % 2 == 0 ? "first" : "second");
                jobs.add(pool.submit(() -> put("cas/" + key, bytes)));
                jobs.add(pool.submit(() -> put("ac/" + key, result)));
            }
            for (var job : jobs) assertThat(job.get()).isEqualTo(204);
        }
        assertThat(get("cas/" + key).body()).isEqualTo(bytes);
        assertThat(java.util.Arrays.equals(get("ac/" + key).body(), raw("first"))
                || java.util.Arrays.equals(get("ac/" + key).body(), raw("second"))).isTrue();
    }

    @Test void readsBinaryAtLimitAndEmptyBlob() throws Exception {
        byte[] full = new byte[131072];
        new java.util.Random(42).nextBytes(full);
        for (byte[] bytes : new byte[][]{full, new byte[0]}) {
            String path = "cas/" + hash(bytes);
            assertThat(put(path, bytes)).isEqualTo(204);
            assertThat(put(path, bytes)).isEqualTo(204);
            var reply = get(path);
            assertThat(reply.statusCode()).isEqualTo(200);
            assertThat(reply.body()).isEqualTo(bytes);
            assertThat(reply.headers().firstValueAsLong("Content-Length")).hasValue(bytes.length);
        }
    }

    @Test void actionResultsAreIndependentAndReplaceable() throws Exception {
        byte[] blob = {3, 7};
        String key = hash(blob);
        assertThat(put("cas/" + key, blob)).isEqualTo(204);
        assertThat(put("ac/" + key, raw("one"))).isEqualTo(204);
        assertThat(put("ac/" + key, raw("two"))).isEqualTo(204);
        assertThat(get("ac/" + key).body()).isEqualTo(raw("two"));
        assertThat(get("cas/" + key).body()).isEqualTo(blob);
        assertThat(put("cas/" + key, new byte[]{2})).isEqualTo(400);
        assertThat(get("cas/" + key).body()).isEqualTo(blob);
    }

    @Test void distinguishesMissInvalidKeyAndWrongContent() throws Exception {
        String path = "cas/" + "a".repeat(64);
        assertThat(get(path).statusCode()).isEqualTo(404);
        assertThat(put(path, new byte[]{1})).isEqualTo(400);
        assertThat(get(path).statusCode()).isEqualTo(404);
        assertThat(put("cas/xyz", new byte[0])).isEqualTo(400);
        assertThat(get("ac/" + "a".repeat(65)).statusCode()).isEqualTo(400);
    }

    @Test void rejectsFixedAndChunkedOversizeUploads() throws Exception {
        byte[] big = new byte[131073];
        String path = "ac/" + hash(big);
        assertThat(put(path, big)).isEqualTo(413);
        assertThat(request("PUT", path, BodyPublishers.ofInputStream(
                () -> new ByteArrayInputStream(big))).statusCode()).isEqualTo(413);
        assertThat(get(path).statusCode()).isEqualTo(404);
        assertThat(stagedCount("ac")).isZero();
    }

    private long stagedCount(String space) throws Exception {
        try (var files = Files.list(data.resolve(space))) {
            return files.filter(file -> file.getFileName().toString().startsWith(".upload-")).count();
        }
    }

    @Test void disconnectDuringUploadCleansUpAndPreservesPriorResult() throws Exception {
        String path = "ac/" + "b".repeat(64);
        byte[] original = raw("original");
        assertThat(put(path, original)).isEqualTo(204);
        try (var socket = new Socket("127.0.0.1", port)) {
            String partial = "PUT /" + path + " HTTP/1.1\r\nHost: localhost\r\nContent-Length: 90000\r\n\r\npartial";
            socket.getOutputStream().write(partial.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            await().atMost(5, SECONDS).until(() -> stagedCount("ac") == 1);
            assertThat(get(path).body()).isEqualTo(original);
        }
        await().atMost(5, SECONDS).until(() -> stagedCount("ac") == 0);
        assertThat(get(path).body()).isEqualTo(original);
    }

    @Test void backendFailureIsReportedAsServerError() throws Exception {
        Path cas = data.resolve("cas");
        Path offline = data.resolve("offline");
        Files.move(cas, offline);
        try {
            String path = "cas/" + "e".repeat(64);
            assertThat(get(path).statusCode()).isEqualTo(500);
            assertThat(put(path, new byte[0])).isEqualTo(500);
        } finally {
            Files.move(offline, cas);
        }
    }
}
