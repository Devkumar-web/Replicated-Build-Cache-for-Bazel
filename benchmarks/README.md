# Clean-worker benchmark on Google RE2

**Question:** When do cache hits reduce the elapsed time of a real C++ build, and what happens if a storage node goes offline while Bazel is downloading an artifact?

The project includes the RE2 library sources and upstream installation test from commit `5723bb8950318135ed9cf4fc76bed988a087f536` (release 2022-06-01). We added a Bazel executable target called `//:cache_probe` to build the existing test program against RE2. Every measured executable must pass its matching and integer-extraction checks. Upstream license and attribution are in `re2/LICENSE` and `re2/AUTHORS`. [RE2 revision](https://github.com/google/re2/tree/5723bb8950318135ed9cf4fc76bed988a087f536)

## What is measured

Each backend starts a trial with an empty cache. Every build uses a fresh Bazel output base, a new batch-mode JVM, GCC with two jobs, and the same source tree. Both remote backends use the same loopback payload meter. It counts bytes crossing the worker-facing HTTP API, excluding headers and internal replication. OS page cache, Bazel installation and dependency archives can be reused. Timing covers the Bazel command through exit; service startup and subsequent execution of the test binary are outside the interval.

| Build | Input and check |
|---|---|
| Cold | Compile the original library, link and run the test. Only this build uploads to the cache. |
| Unchanged | Rebuild the identical inputs on a fresh worker. Every eligible remote action must hit. |
| One source | Simplify the bounds guard in `re2/stringpiece.cc`. Rebuild and run the test. |
| Shared header | Reset the source edit. Change the implementation of `end()` in `re2/stringpiece.h`. Rebuild and run the test. |
| Node outage | Restore all original files. As the Java worker requests its first CAS download, kill storage node A. Verify cache hits, the test result and the executable digest against the healthy build. |

The edit scenarios read the seeded cache without writing new entries. Their results are independent of edit order. The summary also estimates compile work avoided by adding up the corresponding local compiler-action durations. This sum counts parallel work and is a separate quantity from wall-clock savings.

## Repeat locally

On Linux x86-64, install Java 21, Python 3.11+, GCC/G++, standard C++ headers, curl and sha256sum. From the project root:

    bash benchmarks/fetch.sh tools
    python3 benchmarks/run.py my-re2-run --tools tools
    python3 benchmarks/report.py my-re2-run

The default runs two trials. Allow several minutes. The tool directory contains checksum-pinned Bazel 6.5.0, bazel-remote 2.5.1 and rule archives. Source edits and service shutdowns affect only disposable directories and processes started by this command. To check the packaged results immediately, run `python3 benchmarks/report.py evidence/re2`.

## Run with two machines

Use a dedicated empty cache for each trial. On the **cache machine**, start this project's Compose deployment on an unused port using the provided port mapping, or start bazel-remote with its own empty directory. Keep the gateway on loopback. On the **worker machine**, forward the cache through SSH, substituting your own SSH destination:

    ssh -N -L 17893:127.0.0.1:17892 user@cache-machine

Leave SSH running, then run on the worker:

    python3 benchmarks/run.py network-java --tools tools --backend java --trials 1 --endpoint http://127.0.0.1:17893
    python3 benchmarks/report.py network-java

For the bazel-remote arm, start the pinned binary on the cache machine with `--dir=/path/to/new-empty-cache --max_size=1 --http_address=127.0.0.1:17892 --grpc_address=none` after freeing that port. Run the worker command with a new output directory and `--backend bazel-remote`. Run `--backend local --trials 1` on the same worker for its local baseline. Repeat with empty remote caches for additional trials. The two-machine transport includes SSH overhead. For a dedicated Compose deployment with the default project name, the worker can also inject the outage on the remote host. Set `CACHE_SSH_HOST=user@cache-machine` and add `--outage-hook benchmarks/remote-node.sh` to the external Java command. The hook requires SSH key authentication and Docker access. It stops only the dedicated node-A container on the first CAS read and starts it again on exit. The default external run leaves all services running.

## Recorded results

![RE2 timings by scenario](../evidence/re2/build-times.png)

See [the measured summary](../evidence/re2/SUMMARY.md), [raw measurements](../evidence/re2/results.csv) and [environment](../evidence/re2/environment.json). These trials used one host. Differences between close timings should be interpreted in light of the small trial count and machine load.
