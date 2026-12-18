"""Audit raw observations against the frozen corpus and independent eviction model."""
import csv
from collections import Counter
from pathlib import Path
import sys

from experiment import WARMUP, workload


def verify(directory):
    trace, objects, budget = workload()
    with (directory / "requests.csv").open() as f:
        rows = iter(list(csv.DictReader(f)))
    summary = []
    for policy in ("lru", "lfu"):
        entries, refs = {}, Counter()
        used = evictions = clock = hits = total = hit_bytes = total_bytes = 0
        for i, commit in enumerate(trace):
            for action in commit["actions"]:
                row = next(rows)
                clock += 1
                assert row["commit"] == commit["commit"] and row["policy"] == policy
                split = "warmup" if i < WARMUP else "held-out"
                assert row["split"] == split
                assert all(row[k] == str(v) for k, v in action.items())
                key, digest, size = action["key"], action["digest"], action["size"]
                hit = key in entries
                assert int(row["hit"]) == hit, (policy, clock, "hit")
                if hit:
                    _, frequency, _ = entries[key]
                    entries[key] = (digest, frequency + 1, clock)
                else:
                    if not refs[digest]:
                        while used + 2 * size > budget:
                            def priority(k):
                                _, freq, last = entries[k]
                                return (freq if policy == "lfu" else 0, last, k)
                            victim = min(entries, key=priority)
                            old, _, _ = entries.pop(victim)
                            refs[old] -= 1
                            if not refs[old]:
                                used -= 2 * len(objects[old])
                            evictions += 1
                        used += 2 * size
                    refs[digest] += 1
                    entries[key] = (digest, 1, clock)
                assert int(row["reserved"]) == used <= budget, (policy, clock, "budget")
                assert int(row["evictions"]) == evictions, (policy, clock, "victim count")
                if i >= WARMUP:
                    total += 1
                    hits += hit
                    total_bytes += size
                    hit_bytes += size * hit
        assert evictions > 0
        summary.append(f"{policy.upper()}: {hits}/{total} held-out action hits ({hits/total:.1%}), "
                       f"{hit_bytes}/{total_bytes} requested object bytes served on hits ({hit_bytes/total_bytes:.1%})")
    assert next(rows, None) is None
    return f"Replica budget: {budget:,} bytes. {WARMUP} warm-up commits, {len(trace)-WARMUP} held out.\n" + "\n".join(summary)


if __name__ == "__main__":
    print(verify(Path(sys.argv[1])))
