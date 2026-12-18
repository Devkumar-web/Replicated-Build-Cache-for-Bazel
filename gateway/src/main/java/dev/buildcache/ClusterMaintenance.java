package dev.buildcache;

import java.io.IOException;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** The index monitor serializes publication and retirement. A scrub pins only its current blob. */
@Component
@EnableScheduling
class ClusterMaintenance {
    private static final Logger LOG = LoggerFactory.getLogger(ClusterMaintenance.class);
    private final ActionIndex index;
    private final Connection db;
    private final ReplicaSet replicas;
    private final CacheMetrics metrics;
    private final long budget, grace, rate;
    private final Path stage;
    private final String victimQuery;
    private String pinned;
    private final Set<String> inventoried = new HashSet<>();
    private final Set<String> damaged = new HashSet<>();

    ClusterMaintenance(ActionIndex index, ReplicaSet replicas, CacheMetrics metrics,
            @Value("${cache.replica-budget:8589934592}") long budget,
            @Value("${cache.orphan-grace-ms:300000}") long grace,
            @Value("${cache.repair-bytes-per-second:4194304}") long rate,
            @Value("${cache.eviction-policy:lru}") String policy,
            @Value("${cache.root}") Path root) {
        if (budget <= 0 || grace < 0 || rate <= 0) throw new IllegalArgumentException("Invalid maintenance limits");
        String order = switch (policy) {
            case "lru" -> "coalesce(used,0),key";
            case "lfu" -> "coalesce(frequency,1),coalesce(used,0),key";
            default -> throw new IllegalArgumentException("Unknown eviction policy: " + policy);
        };
        this.victimQuery = "SELECT key FROM actions LEFT JOIN access ON action_key=key ORDER BY " + order + " LIMIT 1";
        this.index = index;
        this.db = index.connection();
        this.replicas = replicas;
        this.metrics = metrics;
        this.budget = budget;
        this.grace = grace;
        this.rate = rate;
        this.stage = root.resolve("cas");
    }

    private int update(String sql, Object... args) throws SQLException {
        try (var stmt = db.prepareStatement(sql)) {
            bind(stmt, args);
            return stmt.executeUpdate();
        }
    }

    private static void bind(PreparedStatement stmt, Object[] args) throws SQLException {
        for (int i = 0; i < args.length; i++) stmt.setObject(i + 1, args[i]);
    }

    private List<String> keys(String sql, Object... args) throws SQLException {
        var list = new ArrayList<String>();
        try (var stmt = db.prepareStatement(sql)) {
            bind(stmt, args);
            try (var rows = stmt.executeQuery()) {
                while (rows.next()) list.add(rows.getString(1));
            }
        }
        return list;
    }

    long reserved() throws SQLException {
        synchronized (index) {
            return Long.parseLong(keys("SELECT 2*coalesce(sum(size),0) FROM inventory").getFirst());
        }
    }

    void store(String hash, Path file, long size) throws IOException, SQLException {
        synchronized (index) {
            if (hash.equals(ActionIndex.EMPTY)) return;
            if (size > budget / 2) throw full();
            if (keys("SELECT hash FROM inventory WHERE hash=?", hash).isEmpty()) {
                makeRoom(size * 2);
                update("INSERT INTO inventory VALUES(?,?,?,0)", hash, size, now());
            } else {
                update("UPDATE inventory SET touched=?,retiring=0 WHERE hash=?", now(), hash);
            }
            // Reservation survives a crash or a one-copy PUT. Retrying targets the same pair.
            index.confirm(hash, size, replicas.write(hash, file));
        }
    }

    private long now() { return System.currentTimeMillis(); }
    private ResponseStatusException full() {
        return new ResponseStatusException(HttpStatus.INSUFFICIENT_STORAGE, "Replica budget exhausted");
    }

    private void makeRoom(long bytes) throws SQLException, IOException {
        while (reserved() > budget - bytes) {
            if (collectGarbage() && reserved() <= budget - bytes) return;
            var oldest = keys(victimQuery);
            if (oldest.isEmpty()) throw full();
            String key = oldest.getFirst();
            db.setAutoCommit(false);
            try {
                // Only outputs whose last referencing action is evicted can be retired.
                var candidates = keys("SELECT hash FROM refs WHERE action_key=?", key);
                update("DELETE FROM actions WHERE key=?", key);
                for (String hash : candidates) {
                    update("UPDATE inventory SET touched=0 WHERE hash=? AND NOT EXISTS(SELECT 1 FROM refs WHERE hash=?)",
                            hash, hash);
                }
                db.commit();
                metrics.evictions.increment();
            } catch (SQLException e) {
                db.rollback();
                throw e;
            } finally { db.setAutoCommit(true); }
        }
    }

    private boolean collectGarbage() throws SQLException, IOException {
        boolean freed = false;
        for (String hash : keys("""
                SELECT hash FROM inventory WHERE (retiring=1 OR touched<=?)
                AND NOT EXISTS(SELECT 1 FROM refs WHERE refs.hash=inventory.hash)
                """, now() - grace)) {
            if (hash.equals(pinned)) continue;
            // Readers finish spooling under the index lock. Persist retirement intent before network I/O.
            update("UPDATE inventory SET retiring=1 WHERE hash=?", hash);
            update("DELETE FROM replicas WHERE hash=?", hash);
            boolean deleted = true;
            for (String node : replicas.pair(hash)) deleted &= replicas.remove(node, hash);
            if (deleted) {
                update("DELETE FROM inventory WHERE hash=?", hash);
                damaged.remove(hash);
                freed = true;
            }
        }
        metrics.backlog.set(damaged.size());
        return freed;
    }

    // Import untracked partial uploads from pre-reservation gateways on first contact.
    private void discover(String node) throws IOException, SQLException {
        String after = "";
        while (true) {
            synchronized (index) {
                // Import each page before an eviction can retire any entry from it.
                String page = replicas.inventory(node, after);
                if (page.isBlank()) break;
                for (String line : page.lines().toList()) {
                    String[] entry = line.split(" ");
                    if (entry.length != 2 || !ResultReferences.HASH.matcher(entry[0]).matches()
                            || entry[0].compareTo(after) <= 0) throw new IOException("Invalid inventory");
                    after = entry[0];
                    if (!after.equals(ActionIndex.EMPTY) && replicas.pair(after).contains(node))
                        update("INSERT OR IGNORE INTO inventory VALUES(?,?,?,0)", after, Long.parseLong(entry[1]), now());
                }
            }
        }
        inventoried.add(node);
    }

    @Scheduled(fixedDelayString="${cache.scan-ms:30000}", initialDelayString="${cache.scan-ms:30000}")
    void scan() throws IOException, SQLException {
        if (!replicas.enabled()) return;
        for (String node : replicas.members()) {
            if (!inventoried.contains(node)) {
                try { discover(node); }
                catch (IOException unavailable) { LOG.debug("Inventory deferred on {}", node); }
            }
        }
        List<String> hashes;
        synchronized (index) {
            try { makeRoom(0); }
            catch (ResponseStatusException pressure) { LOG.warn("Budget recovery pending"); }
            collectGarbage();
            hashes = keys("SELECT hash FROM replicas ORDER BY hash");
        }
        for (String hash : hashes) {
            ActionIndex.Copies copies;
            synchronized (index) {
                copies = index.copies(hash);
                if (copies == null || hash.equals(ActionIndex.EMPTY)) continue;
            }
            try { scrub(hash, copies); }
            catch (Exception e) { LOG.warn("Scrub deferred hash={} reason={}", hash, e.toString()); }
            finally { synchronized (index) { pinned = null; } }
        }
    }

    private void scrub(String hash, ActionIndex.Copies copies) throws IOException, SQLException {
        int first = replicas.check(copies.first(), hash);
        int second = replicas.check(copies.second(), hash);
        if (first == 422 || second == 422) metrics.corrupt.increment();
        synchronized (index) {
            // Checksum probes are read-only. Only an actual repair needs to block retirement.
            if (!copies.equals(index.copies(hash))) return;
            if (first == 204 && second == 204) damaged.remove(hash);
            else damaged.add(hash);
            metrics.backlog.set(damaged.size());
            if ((first == 204) == (second == 204)) return;
            int bad = first == 204 ? second : first;
            if (bad != 404 && bad != 422) return;
            pinned = hash;
        }
        String target = first == 204 ? copies.second() : copies.first();
        Path file = Files.createTempFile(stage, ".upload-", ".tmp");
        long start = System.nanoTime();
        try {
            replicas.download(hash, copies, file, rate);
            replicas.restore(target, hash, file, rate);
            if (replicas.check(target, hash) != 204) throw new IOException("Repaired copy failed verification");
            metrics.repairs.increment();
            metrics.repairBytes.add(copies.size());
            metrics.repairNanos.add(System.nanoTime()-start);
            synchronized (index) {
                damaged.remove(hash);
                metrics.backlog.set(damaged.size());
            }
            LOG.info("Repaired node={} hash={} bytes={}", target, hash, copies.size());
        } finally { Files.deleteIfExists(file); }
    }
}
