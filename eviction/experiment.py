"""Replay a frozen compiler trace on two fresh replicated Java caches."""
import argparse
import csv
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile
from urllib.error import HTTPError
from urllib.request import urlopen

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(1, str(ROOT))
from demo import Cluster, action, call

TRACE = ROOT / "eviction/corpus/trace.json"
FIELDS = "policy split commit unit key digest size hit reserved evictions".split()
WARMUP = 16


def workload():
    trace = json.loads(TRACE.read_bytes())["commits"]
    assert len(trace) == len({c["commit"] for c in trace}) == 48
    assert trace[-1]["commit"] == "60e5075d4ac77424809f855ba3e398df7aacefe8"
    objects = {}
    for commit in trace:
        for row in commit["actions"]:
            digest = row["digest"]
            if digest not in objects:
                blob = (TRACE.parent / "objects" / digest).read_bytes()
                assert hashlib.sha256(blob).hexdigest() == digest
                objects[digest] = blob
            assert len(objects[digest]) == row["size"]
    first = {row["digest"] for row in trace[0]["actions"]}
    budget = 2 * sum(len(objects[digest]) for digest in first)
    return trace, objects, budget


def replay(policy, output, trace, objects, budget, writer):
    with tempfile.TemporaryDirectory() as tmp:
        cluster = Cluster(Path(tmp))
        try:
            for n in "abcg":
                flags = [f"--cache.nodes={cluster.nodes}", f"--cache.replica-budget={budget}",
                         f"--cache.eviction-policy={policy}", "--cache.scan-ms=3600000"] if n == "g" else ["--cache.storage-admin=true"]
                with (output / f"{policy}-{n}.log").open("wb") as log:
                    cluster.procs[n] = subprocess.Popen([
                        "java", "-XX:ActiveProcessorCount=2", "-Xmx128m", "-jar", str(ROOT / "bin/gateway.jar"),
                        f"--cache.root={tmp}/{n}", "--server.address=127.0.0.1",
                        f"--server.port={cluster.ports[n]}", *flags], stdout=log, stderr=log)
            for n in "abcg":
                cluster.ready(n)
            for i, commit in enumerate(trace):
                for row in commit["actions"]:
                    blob = objects[row["digest"]]
                    ac = cluster.base + "/ac/" + row["key"]
                    cas = cluster.base + "/cas/" + row["digest"]
                    result = action(blob)
                    try:
                        with urlopen(ac, timeout=15) as response:
                            assert response.read() == result
                        assert call(cas) == blob
                        hit = 1
                    except HTTPError as err:
                        if err.code != 404:
                            raise
                        call(cas, blob, 204)
                        call(ac, result, 204)
                        hit = 0
                    metrics = cluster.metrics()
                    reserved = int(metrics["cache_reserved_replica_bytes"])
                    assert reserved <= budget
                    writer.writerow(dict(policy=policy, split="warmup" if i < WARMUP else "held-out",
                                         commit=commit["commit"], **row, hit=hit, reserved=reserved,
                                         evictions=int(metrics["cache_evicted_actions_total"])))
            assert sum(cluster.metrics(n)["cache_local_blob_bytes"] for n in "abc") == reserved
        finally:
            for n in list(cluster.procs):
                cluster.stop(n)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("output", type=Path, help="new results directory")
    args = parser.parse_args()
    trace, objects, budget = workload()
    args.output.mkdir(parents=True)
    with (args.output / "requests.csv").open("w", newline="") as f:
        writer = csv.DictWriter(f, fieldnames=FIELDS)
        writer.writeheader()
        for policy in ("lru", "lfu"):
            replay(policy, args.output, trace, objects, budget, writer)
            print(f"Finished {policy}", flush=True)
    from verify import verify
    print(verify(args.output))
