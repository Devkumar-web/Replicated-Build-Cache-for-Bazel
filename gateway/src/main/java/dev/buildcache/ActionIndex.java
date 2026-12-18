package dev.buildcache;

import build.bazel.remote.execution.v2.Digest;
import jakarta.annotation.PreDestroy;
import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.security.DigestInputStream;
import java.sql.*;
import java.util.HexFormat;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import static java.nio.file.StandardOpenOption.*;

@Component
final class ActionIndex {
    private final Path root;
    private final FileChannel owner;
    private final Connection db;
    private final ReplicaSet replicas;
    record Copies(long size, String first, String second) {}

    ActionIndex(@Value("${cache.root}") Path root, ReplicaSet replicas) throws SQLException, IOException {
        this.replicas = replicas;
        this.root = root.toAbsolutePath().normalize();
        createDirectory(this.root);
        owner = FileChannel.open(this.root.resolve(".owner"), CREATE, WRITE);
        try {
            if (owner.tryLock() == null) throw new IOException("Cache directory already in use");
            createDirectory(this.root.resolve("cas"));
            createDirectory(this.root.resolve("ac"));
            Path layout = this.root.resolve("cluster.layout");
            if (Files.exists(layout)) {
                if (!Files.readString(layout).equals(replicas.topology()))
                    throw new IOException("Storage membership differs from the existing cluster");
            } else if (replicas.enabled()) {
                if (Files.exists(this.root.resolve("actions.sqlite")))
                    throw new IOException("Use a new metadata directory when enabling cluster mode");
                Files.writeString(layout, replicas.topology(), CREATE_NEW, WRITE, SYNC);
                syncDirectory(this.root);
            }
            db = DriverManager.getConnection("jdbc:sqlite:" + this.root.resolve("actions.sqlite"));
            try {
                try (Statement sql = db.createStatement()) {
                    sql.execute("PRAGMA journal_mode=WAL");
                    sql.execute("PRAGMA synchronous=FULL");
                    sql.execute("PRAGMA foreign_keys=ON");
                    sql.execute("CREATE TABLE IF NOT EXISTS replicas(hash TEXT PRIMARY KEY,size INTEGER NOT NULL,first TEXT NOT NULL,second TEXT NOT NULL,CHECK(first<>second))");
                    sql.execute("CREATE TABLE IF NOT EXISTS actions(key TEXT PRIMARY KEY, result BLOB NOT NULL)");
                    sql.execute("""
                            CREATE TABLE IF NOT EXISTS refs(
                                action_key TEXT NOT NULL REFERENCES actions(key) ON DELETE CASCADE,
                                hash TEXT NOT NULL, size INTEGER NOT NULL, location TEXT NOT NULL,
                                PRIMARY KEY(action_key,hash))
                            """);
                }
                try (var sql = db.createStatement()) {
                    sql.execute("CREATE TABLE IF NOT EXISTS inventory(hash TEXT PRIMARY KEY,size INTEGER NOT NULL,touched INTEGER NOT NULL,retiring INTEGER NOT NULL)");
                    sql.execute("DELETE FROM replicas WHERE hash IN (SELECT hash FROM inventory WHERE retiring=1)");
                    sql.execute("INSERT OR IGNORE INTO inventory SELECT hash,size,unixepoch()*1000,0 FROM replicas");
                    sql.execute("""
                        CREATE TRIGGER IF NOT EXISTS orphan_since AFTER DELETE ON refs
                        WHEN NOT EXISTS(SELECT 1 FROM refs WHERE hash=old.hash)
                        BEGIN UPDATE inventory SET touched=CAST(unixepoch('subsec')*1000 AS INTEGER) WHERE hash=old.hash; END
                        """);
                    sql.execute("CREATE TABLE IF NOT EXISTS access(action_key TEXT PRIMARY KEY REFERENCES actions(key) ON DELETE CASCADE,used INTEGER NOT NULL)");
                    boolean migrate;
                    try (var columns = sql.executeQuery("SELECT 1 FROM pragma_table_info('access') WHERE name='frequency'")) {
                        migrate = !columns.next();
                    }
                    if (migrate) sql.execute("ALTER TABLE access ADD COLUMN frequency INTEGER NOT NULL DEFAULT 1");
                }
                syncDirectory(this.root);
                reconcile();
            } catch (Exception failure) {
                db.close();
                throw failure;
            }
        } catch (Exception failure) {
            owner.close();
            throw failure;
        }
    }

    private static void createDirectory(Path path) throws IOException {
        if (Files.isDirectory(path)) return;
        createDirectory(path.getParent());
        Files.createDirectory(path);
        syncDirectory(path.getParent());
    }

    static void syncDirectory(Path dir) throws IOException {
        try (var channel = FileChannel.open(dir, READ)) {
            channel.force(true);
        }
    }

    private void reconcile() throws IOException, SQLException {
        for (String space : new String[]{"cas", "ac"}) {
            Path dir = root.resolve(space);
            try (var files = Files.newDirectoryStream(dir, ".upload-*.tmp")) {
                for (Path file : files) Files.delete(file);
            }
            syncDirectory(dir);
        }
        // Rehash durable blobs once on startup, including uploads orphaned before AC commit.
        Path cas = root.resolve("cas");
        try (var blobs = Files.newDirectoryStream(cas)) {
            for (Path blob : blobs) {
                String hash = blob.getFileName().toString();
                if (!ResultReferences.HASH.matcher(hash).matches()) continue;
                var digest = ResultReferences.sha256();
                try (var input = new DigestInputStream(Files.newInputStream(blob), digest)) {
                    input.transferTo(OutputStream.nullOutputStream());
                }
                if (!HexFormat.of().formatHex(digest.digest()).equals(hash)) Files.delete(blob);
            }
        }
        // Bazel can reference the canonical empty blob without sending a CAS PUT.
        Path empty = cas.resolve(HexFormat.of().formatHex(ResultReferences.sha256().digest()));
        try (var channel = FileChannel.open(empty, CREATE, WRITE)) {
            channel.force(true);
        }
        syncDirectory(cas);
        try (var scan = db.createStatement();
             var rows = scan.executeQuery("SELECT DISTINCT hash,size FROM refs");
             var invalidate = db.prepareStatement("DELETE FROM actions WHERE key IN (SELECT action_key FROM refs WHERE hash=?)")) {
            while (rows.next()) {
                if (!present(rows.getString(1), rows.getLong(2))) {
                    invalidate.setString(1, rows.getString(1));
                    invalidate.addBatch();
                }
            }
            invalidate.executeBatch();
        }
        // Older catalogs stored raw action results as files. Import only validated records.
        Path ac = root.resolve("ac");
        try (var files = Files.newDirectoryStream(ac)) {
            for (Path file : files) {
                String key = file.getFileName().toString();
                if (!ResultReferences.HASH.matcher(key).matches()) continue;
                if (Files.size(file) <= ResultReferences.METADATA_LIMIT) {
                    try {
                        publish(key, Files.readAllBytes(file));
                    } catch (ResponseStatusException uncacheable) {
                        // A legacy entry that cannot be validated becomes a cache miss.
                    }
                }
                Files.delete(file);
            }
        }
        syncDirectory(ac);
    }

    synchronized void confirm(String hash, long size, java.util.List<String> nodes) throws SQLException {
        try (var put = db.prepareStatement("INSERT OR REPLACE INTO replicas VALUES(?,?,?,?)")) {
            put.setString(1, hash);
            put.setLong(2, size);
            put.setString(3, nodes.get(0));
            put.setString(4, nodes.get(1));
            put.executeUpdate();
        }
    }

    synchronized Copies copies(String hash) throws SQLException {
        try (var find = db.prepareStatement("SELECT r.size,r.first,r.second FROM replicas r JOIN inventory i ON i.hash=r.hash WHERE r.hash=? AND i.retiring=0")) {
            find.setString(1, hash);
            try (var r = find.executeQuery()) {
                return r.next() ? new Copies(r.getLong(1), r.getString(2), r.getString(3)) : null;
            }
        }
    }

    static final String EMPTY = HexFormat.of().formatHex(ResultReferences.sha256().digest());

    private long blobSize(String hash) throws IOException {
        if (!replicas.enabled() || hash.equals(EMPTY)) return Files.size(root.resolve("cas").resolve(hash));
        try {
            Copies c = copies(hash);
            if (c == null) throw new NoSuchFileException(hash);
            return c.size();
        } catch (SQLException e) {
            throw new IOException(e);
        }
    }

    private byte[] treeBytes(String hash) throws IOException {
        if (!replicas.enabled() || hash.equals(EMPTY)) return Files.readAllBytes(root.resolve("cas").resolve(hash));
        Path tmp = Files.createTempFile(root.resolve("cas"), ".upload-", ".tmp");
        try {
            replicas.download(hash, copies(hash), tmp);
            return Files.readAllBytes(tmp);
        } catch (SQLException e) {
            throw new IOException(e);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private boolean present(String hash, long size) throws IOException {
        try {
            return blobSize(hash) == size;
        } catch (NoSuchFileException missing) {
            if (!Files.isDirectory(root.resolve("cas"))) throw missing;
            return false;
        }
    }

    Connection connection() { return db; } // Caller holds this index's monitor.

    private void touch(String key) throws SQLException {
        try (var stmt = db.prepareStatement("""
                INSERT INTO access(action_key,used,frequency) VALUES(?,?,1)
                ON CONFLICT(action_key) DO UPDATE SET used=excluded.used,frequency=access.frequency+1
                """)) {
            stmt.setString(1, key);
            stmt.setLong(2, System.currentTimeMillis());
            stmt.executeUpdate();
        }
    }

    synchronized byte[] read(String key) throws SQLException, IOException {
        try (var refs = db.prepareStatement("SELECT hash,size FROM refs WHERE action_key=?");
             var action = db.prepareStatement("SELECT result FROM actions WHERE key=?")) {
            refs.setString(1, key);
            try (var rows = refs.executeQuery()) {
                while (rows.next()) if (!present(rows.getString(1), rows.getLong(2))) return null;
            }
            action.setString(1, key);
            try (var rows = action.executeQuery()) {
                if (!rows.next()) return null;
                byte[] value = rows.getBytes(1);
                touch(key);
                return value;
            }
        }
    }

    synchronized void publish(String key, byte[] result) throws SQLException, IOException {
        Set<Digest> references = new ResultReferences(root.resolve("cas"), this::blobSize, this::treeBytes).collect(result);
        // A concurrent CAS writer may have renamed a complete blob but still be syncing its directory.
        syncDirectory(root.resolve("cas"));
        db.setAutoCommit(false);
        try (var action = db.prepareStatement("INSERT OR REPLACE INTO actions(key,result) VALUES(?,?)");
             var ref = db.prepareStatement("INSERT INTO refs(action_key,hash,size,location) VALUES(?,?,?,?)")) {
            action.setString(1, key);
            action.setBytes(2, result);
            action.executeUpdate();
            for (Digest digest : references) {
                ref.setString(1, key);
                ref.setString(2, digest.getHash());
                ref.setLong(3, digest.getSizeBytes());
                ref.setString(4, replicas.enabled() && !digest.getHash().equals(EMPTY) ? "replicas/" + digest.getHash() : "cas/" + digest.getHash());
                ref.addBatch();
            }
            ref.executeBatch();
            touch(key);
            db.commit();
        } catch (SQLException | RuntimeException failure) {
            db.rollback();
            throw failure;
        } finally {
            db.setAutoCommit(true);
        }
    }

    @PreDestroy
    void close() throws SQLException, IOException {
        try {
            db.close();
        } finally {
            owner.close();
        }
    }
}
