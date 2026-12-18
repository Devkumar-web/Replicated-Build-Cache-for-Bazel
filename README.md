# Replicated Build Cache for Bazel

A Java 21 and Spring Boot service lets clean Bazel workers reuse compiled outputs. One gateway maintains an action catalog in SQLite. Three storage nodes hold two verified copies of each artifact. The gateway detects corruption, repairs missing copies and evicts results to stay within a configured byte budget.

![System architecture](docs/architecture.png)

## Run the professor demo

Extract the complete ZIP. Open a terminal inside `replicated-build-cache`. Use Linux x86-64 or Ubuntu under Windows WSL2 with Java 21 and Python 3.11+ on PATH.

    python3 demo.py

This offline command starts four Java processes, simulates a storage volume replacement, damages one replica, restarts the gateway, and applies storage pressure while checking a shared output. It then stops the processes and prints the path to **report.html**. Open that file to present the live checks, architecture diagram and recorded RE2 comparison. Each run creates a new directory under `runs/`.

For a presentation without setup, open [the saved demo report](evidence/demo/report.html) in a browser. Its recovery checks come from a recorded run. For a guided source walkthrough, read [how the cache works](docs/guide.md).

## Use the cache for a real build

With Docker Compose installed, run the cluster from this directory:

    docker compose up -d
    curl --fail http://127.0.0.1:17892/metrics

In a Bazel workspace, build a target using the gateway. For example, with Bazel 6.5 and a C++ compiler installed:

    cd examples/invoice
    bazel build --remote_cache=http://127.0.0.1:17892 //:invoice
    ./bazel-bin/invoice

The example prints `total=42`. A second clean worker can use the same URL to fetch the result. The benchmark automates clean-worker setup and verifies hits from Bazel's action records. Back in the project root, `docker compose down` stops the services and retains their named data volumes.

## Reproduce the experiments

- [Real C++ builds, source edits and storage-node outage](benchmarks/README.md) — measured times, transferred payload and compilation reuse.
- [Eviction policy study](docs/guide.md) — compare LRU and LFU under identical storage limits.
- [Recorded build results](evidence/re2/results.csv) — trial-level CSV accompanied by per-action logs.

## Build the server from source

The runnable JAR is included at `bin/gateway.jar`. With JDK 21 and access to the Maven dependencies, build and test a fresh copy:

    (cd gateway && bash mvnw --batch-mode clean verify)
    cp gateway/target/gateway-0.6.0.jar bin/gateway.jar

The project uses a single metadata gateway and trusted private networking. Two replicas provide reads during a storage-node outage when a healthy copy remains. A new replicated write requires both designated nodes to acknowledge it.

To package your own copy with the same release inputs, run `python3 package.py ../replicated-build-cache.zip`. The command prints a SHA-256 checksum for the ZIP.
