# How the project works

Start with `examples/invoice/main.cc`. It buys six items at seven units each. Bazel compiles the two C++ source files and links them into a program that prints `total=42`. A clean build worker can reuse another worker's results through the Java service.

![Gateway, catalog and replica nodes](architecture.png)

1. **Look up the work.** Bazel sends the action key to the gateway. The action cache holds the result description, including output names, SHA-256 digests and sizes. A missing result tells the worker to compile locally.
2. **Store the bytes.** The worker uploads each output to content-addressable storage. The gateway checks its hash, reserves space for two copies and chooses two storage nodes using the digest. Only a successful two-copy write can confirm a new blob.
3. **Publish the result.** The gateway validates output references before committing the action result and its references together in SQLite.
4. **Reuse the work.** A clean worker retrieves the action result, then its output bytes. The gateway verifies a copy and tries the surviving replica if needed. The compiler runs on the worker.
5. **Make space safely.** The gateway evicts actions by LRU or resident LFU. Shared objects survive as long as another live action references them. Background checksum checks discover missing or corrupt replicas and repair them from healthy bytes.

## Where to read the implementation

| Path | Responsibility |
|---|---|
| gateway/src/main/java/dev/buildcache/Gateway.java | Spring Boot entry point |
| CacheController.java in the same folder | HTTP reads, validated uploads and error handling |
| ActionIndex.java and ResultReferences.java | Catalog, atomic publication, output references and restart recovery |
| ReplicaSet.java and StorageAdmin.java | Deterministic placement, node-to-node operations and verified reads |
| ClusterMaintenance.java and CacheMetrics.java | Repair, eviction, garbage collection and counters |
| gateway/src/test | HTTP integration tests |
| demo.py | Starts the four processes, introduces failures, checks results and shuts them down |
| benchmarks | Pinned RE2 workload, reproducible build trials, HTTP payload meter and report |
| eviction | Chronological LRU/LFU replay and independent verifier |
| bin/gateway.jar | Prebuilt server used by the demo and Compose |
| evidence | Measured outcomes, action records and logs |

## Eviction experiment

The frozen hiredis workload contains seven compilation requests for each of 48 real commits. The first 16 commits warm each cache. Both policies receive the same two-copy budget of 235,072 bytes. On the next 32 commits LFU serves 96 of 224 requests while LRU serves zero. The repeated access order and small budget explain why those numbers depend on this workload.

    python3 eviction/verify.py evidence/eviction
    python3 eviction/experiment.py my-eviction-run

## Boundaries

A storage-node outage can leave an available verified replica. The metadata gateway is a single point of availability. The replicated byte budget excludes database, filesystem and staging overhead. The included configurations assume trusted clients and private node endpoints.
