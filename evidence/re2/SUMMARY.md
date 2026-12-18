# RE2 benchmark results

| Backend | Build | Median s | Compile hits / requests | Download MiB¹ | Upload MiB¹ | Avoided compiler s² |
|---|---|---:|---:|---:|---:|---:|
| local | cold | 23.23 | 0/46 | 0.00 | 0.00 | 0.00 |
| local | unchanged | 23.93 | 0/46 | 0.00 | 0.00 | 0.00 |
| local | one-source | 22.62 | 0/46 | 0.00 | 0.00 | 0.00 |
| local | shared-header | 21.55 | 0/46 | 0.00 | 0.00 | 0.00 |
| bazel-remote | cold | 23.38 | 0/46 | 0.00 | 9.76 | 0.00 |
| bazel-remote | unchanged | 12.04 | 46/46 | 9.73 | 0.00 | 21.98 |
| bazel-remote | one-source | 13.36 | 44/46 | 4.07 | 0.00 | 20.05 |
| bazel-remote | shared-header | 22.18 | 0/46 | 5.62 | 0.00 | 0.00 |
| java | cold | 20.51 | 0/46 | 0.00 | 9.76 | 0.00 |
| java | unchanged | 13.27 | 46/46 | 9.73 | 0.00 | 21.98 |
| java | one-source | 13.31 | 44/46 | 4.07 | 0.00 | 20.05 |
| java | shared-header | 22.63 | 0/46 | 5.62 | 0.00 | 0.00 |
| java | node-outage | 12.92 | 46/46 | 9.73 | 0.00 | 21.98 |

Unchanged clean-worker build: median paired time difference -10.67 s (java unchanged minus local unchanged).

Storage-node outage: median paired time difference -0.35 s (java node-outage minus java unchanged).

¹ Median HTTP payload per build at the worker relay, excluding headers and internal replication.
² Sum of matched local compile-action durations for cache hits, then median across trials. Parallel action time can exceed elapsed wall time.
