package dev.buildcache;

import java.io.*;
import java.nio.file.*;
import java.security.DigestInputStream;
import java.util.HexFormat;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@ConditionalOnProperty(name="cache.storage-admin", havingValue="true")
class StorageAdmin {
    private final Path cas;
    StorageAdmin(@Value("${cache.root}") Path root) { cas = root.resolve("cas"); }

    private Path file(String hash) {
        if (!ResultReferences.HASH.matcher(hash).matches())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return cas.resolve(hash);
    }

    @GetMapping("/internal/check/{hash}")
    ResponseEntity<Void> check(@PathVariable String hash) throws IOException {
        var digest = ResultReferences.sha256();
        try (var in = new DigestInputStream(Files.newInputStream(file(hash)), digest)) {
            in.transferTo(OutputStream.nullOutputStream());
        } catch (NoSuchFileException missing) {
            if (!Files.isDirectory(cas)) throw missing;
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.status(HexFormat.of().formatHex(digest.digest()).equals(hash) ? 204 : 422).build();
    }

    @GetMapping(value="/internal/inventory", produces="text/plain")
    String inventory(@RequestParam(defaultValue="") String after) throws IOException {
        if (!after.isEmpty() && !ResultReferences.HASH.matcher(after).matches())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var page = new java.util.TreeMap<String,Long>();
        try (var files = Files.newDirectoryStream(cas)) {
            for (Path file : files) {
                String hash = file.getFileName().toString();
                if (hash.compareTo(after) <= 0 || !ResultReferences.HASH.matcher(hash).matches()) continue;
                try { page.put(hash, Files.size(file)); } catch (NoSuchFileException retired) { continue; }
                if (page.size() > 512) page.pollLastEntry();
            }
        }
        var text = new StringBuilder();
        page.forEach((hash,size) -> text.append(hash).append(' ').append(size).append('\n'));
        return text.toString();
    }

    @DeleteMapping("/internal/blob/{hash}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(@PathVariable String hash) throws IOException {
        if (!hash.equals(ActionIndex.EMPTY)) Files.deleteIfExists(file(hash));
        ActionIndex.syncDirectory(cas);
    }
}
