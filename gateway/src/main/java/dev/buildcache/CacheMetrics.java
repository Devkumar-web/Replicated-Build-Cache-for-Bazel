package dev.buildcache;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.concurrent.atomic.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
class CacheMetrics extends OncePerRequestFilter {
    final LongAdder hits = new LongAdder(), misses = new LongAdder(), retries = new LongAdder();
    final LongAdder uploads = new LongAdder(), downloads = new LongAdder(), calls = new LongAdder(), nanos = new LongAdder();
    final LongAdder repairs = new LongAdder(), repairBytes = new LongAdder(), repairNanos = new LongAdder();
    final LongAdder corrupt = new LongAdder(), evictions = new LongAdder();
    final AtomicLong backlog = new AtomicLong();
    private final Path root;
    CacheMetrics(@Value("${cache.root}") Path root) { this.root = root; }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws IOException, ServletException {
        long start = System.nanoTime();
        try { chain.doFilter(req, res); }
        finally {
            String path = req.getRequestURI();
            if (path.startsWith("/cas/") || path.startsWith("/ac/")) {
                calls.increment();
                nanos.add(System.nanoTime() - start);
                if (req.getMethod().equals("GET")) {
                    if (res.getStatus() == 200) hits.increment();
                    if (res.getStatus() == 404) misses.increment();
                    String length = res.getHeader("Content-Length");
                    if (length != null && res.getStatus() == 200) downloads.add(Long.parseLong(length));
                }
            }
        }
    }

    String render(long reserved) throws IOException {
        var fs = Files.getFileStore(root);
        long localBytes = 0;
        try (var files = Files.newDirectoryStream(root.resolve("cas"))) {
            for (var file : files) {
                if (ResultReferences.HASH.matcher(file.getFileName().toString()).matches()) {
                    try { localBytes += Files.size(file); } catch (NoSuchFileException retired) { /* Concurrent GC. */ }
                }
            }
        }
        return "cache_local_blob_bytes " + localBytes + "\ncache_get_hits_total " + hits + "\ncache_get_misses_total " + misses
            + "\ncache_read_retries_total " + retries + "\ncache_upload_bytes_total " + uploads
            + "\ncache_download_bytes_total " + downloads + "\ncache_request_duration_seconds_count " + calls
            + "\ncache_request_duration_seconds_sum " + nanos.sum()/1e9
            + "\ncache_repair_backlog " + backlog + "\ncache_repairs_total " + repairs
            + "\ncache_repair_bytes_total " + repairBytes + "\ncache_repair_duration_seconds_sum " + repairNanos.sum()/1e9
            + "\ncache_corrupt_copies_total " + corrupt + "\ncache_evicted_actions_total " + evictions
            + "\ncache_reserved_replica_bytes " + reserved
            + "\ncache_filesystem_usable_bytes " + fs.getUsableSpace()
            + "\ncache_filesystem_used_bytes " + (fs.getTotalSpace()-fs.getUnallocatedSpace()) + "\n";
    }
}
