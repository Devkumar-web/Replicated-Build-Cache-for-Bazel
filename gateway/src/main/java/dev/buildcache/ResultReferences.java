package dev.buildcache;

import build.bazel.remote.execution.v2.*;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

final class ResultReferences {
    static final int METADATA_LIMIT = 4 * 1024 * 1024;
    static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private final Path cas;
    private final Set<Digest> refs = new HashSet<>();

    interface Size { long of(String hash) throws IOException; }
    interface Bytes { byte[] of(String hash) throws IOException; }
    private final Size size;
    private final Bytes bytes;
    ResultReferences(Path cas, Size size, Bytes bytes) {
        this.size = size;
        this.bytes = bytes;
        this.cas = cas;
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void require(boolean ok, String reason) {
        if (!ok) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }

    private static void known(Message message) {
        require(message.getUnknownFields().asMap().isEmpty(), "Unsupported protobuf fields");
    }

    private static void name(String name, Set<String> siblings) {
        require(!name.isEmpty() && !name.equals(".") && !name.equals("..")
                && !name.contains("/") && !name.contains("\0") && siblings.add(name), "Invalid directory entry");
    }

    private static void outputPath(String path, Set<String> outputs) {
        require(outputs.add(path), "Duplicate output");
        for (String part : path.split("/", -1)) {
            require(!part.isEmpty() && !part.equals(".") && !part.equals("..") && !part.contains("\0"), "Invalid output path");
        }
    }

    private void reference(Digest digest) throws IOException {
        known(digest);
        require(HASH.matcher(digest.getHash()).matches() && digest.getSizeBytes() >= 0, "Invalid CAS digest");
        if (refs.add(digest)) {
            try {
                if (size.of(digest.getHash()) != digest.getSizeBytes()) throw unavailable(digest);
            } catch (NoSuchFileException e) {
                if (!Files.isDirectory(cas)) throw e;
                throw unavailable(digest);
            }
        }
    }

    private static ResponseStatusException unavailable(Digest digest) {
        return new ResponseStatusException(HttpStatus.CONFLICT, "CAS object missing or wrong size: " + digest.getHash());
    }

    Set<Digest> collect(byte[] bytes) throws IOException {
        try {
            ActionResult result = ActionResult.parseFrom(bytes);
            known(result);
            require(result.getExitCode() == 0 && result.getOutputSymlinksCount() == 0
                    && result.getOutputFileSymlinksCount() == 0 && result.getOutputDirectorySymlinksCount() == 0,
                    "Unsupported result type");
            Set<String> outputs = new HashSet<>();
            for (OutputFile file : result.getOutputFilesList()) {
                known(file);
                outputPath(file.getPath(), outputs);
                require(file.getContents().isEmpty(), "Inline output files unsupported");
                reference(file.getDigest());
            }
            for (OutputDirectory dir : result.getOutputDirectoriesList()) {
                known(dir);
                outputPath(dir.getPath(), outputs);
                reference(dir.getTreeDigest());
                require(dir.getTreeDigest().getSizeBytes() <= METADATA_LIMIT, "Tree exceeds metadata budget");
                validateTree(Tree.parseFrom(this.bytes.of(dir.getTreeDigest().getHash())));
            }
            if (result.hasStdoutDigest()) {
                require(result.getStdoutRaw().isEmpty(), "Ambiguous stdout");
                reference(result.getStdoutDigest());
            }
            if (result.hasStderrDigest()) {
                require(result.getStderrRaw().isEmpty(), "Ambiguous stderr");
                reference(result.getStderrDigest());
            }
            return refs;
        } catch (InvalidProtocolBufferException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid REAPI protobuf", invalid);
        }
    }

    private void validateTree(Tree tree) throws IOException {
        known(tree);
        require(tree.hasRoot(), "Missing tree root");
        Map<Digest, Directory> children = new HashMap<>();
        for (Directory child : tree.getChildrenList()) {
            byte[] bytes = child.toByteArray();
            String hash = HexFormat.of().formatHex(sha256().digest(bytes));
            children.put(Digest.newBuilder().setHash(hash).setSizeBytes(bytes.length).build(), child);
        }
        Set<Digest> visited = new HashSet<>();
        Deque<Directory> queue = new ArrayDeque<>();
        queue.add(tree.getRoot());
        while (!queue.isEmpty()) {
            Directory current = queue.remove();
            known(current);
            require(current.getSymlinksCount() == 0, "Tree symlinks unsupported");
            Set<String> names = new HashSet<>();
            for (FileNode file : current.getFilesList()) {
                known(file);
                name(file.getName(), names);
                reference(file.getDigest());
            }
            for (DirectoryNode node : current.getDirectoriesList()) {
                known(node);
                name(node.getName(), names);
                Directory next = children.get(node.getDigest());
                require(next != null, "Tree missing child directory");
                if (visited.add(node.getDigest())) queue.add(next);
            }
        }
        require(visited.size() == children.size(), "Unreachable tree children");
    }
}
