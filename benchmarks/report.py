"""Audit independent action records and summarize RE2 build results."""
import argparse
import csv
import json
from pathlib import Path
from statistics import median

STAGES = ("cold","unchanged","one-source","shared-header")
NAMES = ("local","bazel-remote","java")


def audit(directory):
    config=json.loads((directory/"environment.json").read_text())
    with (directory/"results.csv").open() as f:
        rows=list(csv.DictReader(f))
    data={}
    for row in rows:
        trial=int(row["trial"])
        name,stage=row["backend"],row["scenario"]
        key=(trial,name,stage)
        assert key not in data
        logs=directory/f"{trial}-{name}"
        actions=json.loads((logs/(stage+".actions.json")).read_text())
        hits=[r for r in actions if r["runner"]=="remote cache hit"]
        comp=[r for r in actions if r["kind"]=="CppCompile"]
        assert len(actions)==int(row["actions"]) and len(comp)==int(row["compile_actions"])>=20
        assert len(hits)==int(row["hits"])
        assert sum(r["kind"]=="CppCompile" for r in hits)==int(row["compile_hits"])
        assert all(r["runner"] in ("local","remote cache hit") for r in actions)
        assert "Build completed successfully" in (logs/(stage+".log")).read_text()
        assert float(row["seconds"])>0
        if name=="local" or stage=="cold":
            assert not hits
        if name!="local" and stage in ("unchanged","node-outage"):
            assert len(hits)==len(actions) and int(row["download_bytes"])>0
        if stage in ("one-source", "shared-header") and name != "local":
            assert any(action["runner"] == "local" for action in comp)
        assert int(row["upload_bytes"]) >= 0 and int(row["download_bytes"]) >= 0
        if name == "local":
            assert int(row["upload_bytes"]) == int(row["download_bytes"]) == 0
        elif stage == "cold":
            assert int(row["upload_bytes"]) > 0
        if stage=="node-outage" and config["topology"]=="single host, loopback":
            assert "Replica GET failed node=a" in (logs/"gateway.log").read_text()
        data[key]=(row,actions)
    names=NAMES if config["backend"]=="all" else [config["backend"]]
    for trial in range(1,config["trials"]+1):
        for name in names:
            expected=set(STAGES)
            if name=="java" and (config["topology"]=="single host, loopback" or config.get("external_outage")): expected.add("node-outage")
            assert {s for t,n,s in data if t==trial and n==name}==expected
            for stage in expected:
                row,_=data[trial,name,stage]
                if stage in ("unchanged","node-outage"):
                    assert row["executable_sha256"]==data[trial,name,"cold"][0]["executable_sha256"]
                if (trial,"local",stage) in data:
                    assert row["executable_sha256"]==data[trial,"local",stage][0]["executable_sha256"]
    assert all(1<=t<=config["trials"] and n in names for t,n,s in data)
    return data


def summarize(directory):
    data=audit(directory)
    print("| Backend | Build | Median s | Compile hits / requests | Download MiB¹ | Upload MiB¹ | Avoided compiler s² |")
    print("|---|---|---:|---:|---:|---:|---:|")
    for name in NAMES:
        for stage in (*STAGES,"node-outage"):
            selected=[(t,r,a) for (t,n,s),(r,a) in data.items() if n==name and s==stage]
            if not selected: continue
            saved=[]
            for t,r,actions in selected:
                reference=data.get((t,"local","unchanged" if stage=="node-outage" else stage))
                if reference is None: break
                cost={a["name"]:a["seconds"] for a in reference[1] if a["kind"]=="CppCompile"}
                saved.append(sum(cost[a["name"]] for a in actions if a["kind"]=="CppCompile" and a["runner"]=="remote cache hit"))
            def med(field):
                return median(float(row[field]) for _,row,_ in selected)
            hits=sum(int(r["compile_hits"]) for _,r,_ in selected)
            total=sum(int(r["compile_actions"]) for _,r,_ in selected)
            estimate=f"{median(saved):.2f}" if len(saved)==len(selected) else "—"
            print(f"| {name} | {stage} | {med('seconds'):.2f} | {hits}/{total} | {med('download_bytes')/2**20:.2f} | {med('upload_bytes')/2**20:.2f} | {estimate} |")
    comparisons = [
        ("Unchanged clean-worker build", ("local", "unchanged"), ("java", "unchanged")),
        ("Storage-node outage", ("java", "unchanged"), ("java", "node-outage")),
    ]
    for label, baseline, comparison in comparisons:
        differences = []
        for trial in sorted({t for t, _, _ in data}):
            first = data.get((trial, *baseline))
            second = data.get((trial, *comparison))
            if first and second:
                differences.append(float(second[0]["seconds"]) - float(first[0]["seconds"]))
        if differences:
            print(f"\n{label}: median paired time difference {median(differences):+.2f} s "
                  f"({comparison[0]} {comparison[1]} minus {baseline[0]} {baseline[1]}).")
    print("\n¹ Median HTTP payload per build at the worker relay, excluding headers and internal replication.")
    print("² Sum of matched local compile-action durations for cache hits, then median across trials. Parallel action time can exceed elapsed wall time.")


def plot(directory, output):
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    data = audit(directory)
    stages = (*STAGES, "node-outage")
    fig, ax = plt.subplots(figsize=(9, 4.8), layout="constrained")
    for index, (backend, color) in enumerate(zip(NAMES, ("#587183", "#cb7440", "#167672"))):
        values, positions = [], []
        for offset, stage in enumerate(stages):
            trials = [float(row["seconds"]) for (_, name, scenario), (row, _) in data.items()
                      if name == backend and scenario == stage]
            if trials:
                x = offset + 0.24 * (index - 1)
                positions.append(x)
                values.append(median(trials))
                ax.scatter([x]*len(trials), trials, color="black", s=12, zorder=3)
        if values:
            ax.bar(positions, values, width=.22, color=color, label=backend, zorder=2)
    ax.set_xticks(range(len(stages)), ["Cold", "Unchanged", "Source edit", "Header edit", "Node outage"])
    ax.set_ylabel("Clean-worker wall time (seconds)")
    ax.set_title("Building Google RE2 · medians and individual trials")
    ax.grid(axis="y", alpha=.18)
    ax.legend(frameon=False)
    fig.savefig(output, dpi=150)
    plt.close(fig)


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("directory",type=Path)
    parser.add_argument("--chart", type=Path, help="Optional plot (requires Matplotlib)")
    args=parser.parse_args()
    summarize(args.directory)
    if args.chart:
        plot(args.directory, args.chart)
