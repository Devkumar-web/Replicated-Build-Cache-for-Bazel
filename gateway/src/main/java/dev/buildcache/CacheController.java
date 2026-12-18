package dev.buildcache;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.READ;

@RestController
public class CacheController {
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private final ActionIndex index;
    private final Path root;
    private final ReplicaSet replicas;
    private final long maxBytes;
    private final ClusterMaintenance maintenance;
    private final CacheMetrics metrics;

    CacheController(@Value("${cache.root}") Path root, @Value("${cache.max-bytes}") long maxBytes, ActionIndex index, ReplicaSet replicas, ClusterMaintenance maintenance, CacheMetrics metrics)
            throws IOException {
        if (maxBytes < 0) throw new IllegalArgumentException("cache.max-bytes must be nonnegative");
        this.root = root;
        this.maxBytes = maxBytes;
        this.index = index;
        this.metrics = metrics;
        this.maintenance = maintenance;
        this.replicas = replicas;
    }

    private Path objectPath(String space, String key) {
        if (!SHA256.matcher(key).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected a lowercase SHA-256 key");
        }
        return root.resolve(space).resolve(key);
    }

    @GetMapping("/{space:cas|ac}/{key}")
    void read(@PathVariable String space, @PathVariable String key, HttpServletResponse response)
            throws IOException, java.sql.SQLException {
        Path file = objectPath(space, key);
        if (space.equals("ac")) {
            byte[] result = index.read(key);
            if (result == null) {
                response.setStatus(HttpServletResponse.SC_NOT_FOUND);
                return;
            }
            response.setContentType("application/octet-stream");
            response.setContentLength(result.length);
            response.getOutputStream().write(result);
            return;
        }
        if (replicas.enabled() && !key.equals(ActionIndex.EMPTY)) {
            Path tmp = Files.createTempFile(file.getParent(), ".upload-", ".tmp");
            try {
                synchronized (index) {
                    var copies = index.copies(key);
                    if (copies == null) {
                        response.setStatus(404);
                        return;
                    }
                    replicas.download(key, copies, tmp);
                }
                response.setContentType("application/octet-stream");
                response.setContentLengthLong(Files.size(tmp));
                Files.copy(tmp, response.getOutputStream());
            } finally {
                Files.deleteIfExists(tmp);
            }
            return;
        }
        FileChannel channel;
        try {
            channel = FileChannel.open(file, READ);
        } catch (NoSuchFileException missing) {
            // A missing storage directory is a backend failure rather than an ordinary miss.
            if (!Files.isDirectory(file.getParent())) throw missing;
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        try (channel) {
            response.setContentType("application/octet-stream");
            response.setContentLengthLong(channel.size());
            Channels.newInputStream(channel).transferTo(response.getOutputStream());
        }
    }

    @PutMapping("/{space:cas|ac}/{key}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void write(@PathVariable String space, @PathVariable String key, HttpServletRequest request)
            throws IOException, java.sql.SQLException {
        Path file = objectPath(space, key);
        long declared = request.getContentLengthLong();
        long limit = space.equals("ac") ? Math.min(maxBytes, ResultReferences.METADATA_LIMIT) : maxBytes;
        checkLimit(declared, limit);
        MessageDigest digest = space.equals("cas") ? ResultReferences.sha256() : null;
        Path staged = Files.createTempFile(file.getParent(), ".upload-", ".tmp");
        try {
            long total = 0;
            try (InputStream source = request.getInputStream();
                 FileChannel stage = FileChannel.open(staged, java.nio.file.StandardOpenOption.WRITE)) {
                OutputStream sink = Channels.newOutputStream(stage);
                byte[] buffer = new byte[64 * 1024];
                int count;
                while ((count = source.read(buffer)) != -1) {
                    total += count;
                    checkLimit(total, limit);
                    if (digest != null) digest.update(buffer, 0, count);
                    sink.write(buffer, 0, count);
                }
                if (digest != null) stage.force(true);
            }
            if (declared >= 0 && declared != total) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Incomplete upload");
            }
            if (digest != null && !HexFormat.of().formatHex(digest.digest()).equals(key)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "CAS digest mismatch");
            }
            if (digest == null) {
                index.publish(key, Files.readAllBytes(staged));
            } else if (replicas.enabled()) {
                maintenance.store(key, staged, total);
            } else {
                Files.move(staged, file, ATOMIC_MOVE, REPLACE_EXISTING);
                ActionIndex.syncDirectory(file.getParent());
            }
            metrics.uploads.add(total);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    @GetMapping(value="/metrics", produces="text/plain")
    String metrics() throws IOException, java.sql.SQLException {
        return metrics.render(maintenance.reserved());
    }

    @ExceptionHandler(ResponseStatusException.class)
    void rejected(ResponseStatusException error, HttpServletResponse response) throws IOException {
        response.sendError(error.getStatusCode().value(), error.getReason());
    }

    @ExceptionHandler(IOException.class)
    void diskError(IOException error, HttpServletResponse response) throws IOException {
        boolean full = error.getMessage() != null && error.getMessage().contains("No space left on device");
        if (response.isCommitted()) throw error;
        response.sendError(full ? 507 : 500);
    }

    private void checkLimit(long bytes, long limit) {
        if (bytes > limit) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Object exceeds size limit");
        }
    }
}
