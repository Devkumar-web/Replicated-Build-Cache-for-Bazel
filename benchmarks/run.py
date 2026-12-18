"""Build Google's RE2 library and execute its upstream installation test."""
import argparse
from contextlib import contextmanager, nullcontext
import csv
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import tempfile
import time

from cluster import ROOT, backend
from transport import meter

FIELDS = "trial backend scenario seconds hits compile_hits compile_actions actions upload_bytes download_bytes executable_sha256".split()
from cluster import digest


def actions(path):
    text = path.read_text()
    decoder = json.JSONDecoder()
    index = 0
    records = []
    while index < len(text):
        if text[index].isspace():
            index += 1
            continue
        spawn, index = decoder.raw_decode(text,index)
        if spawn["mnemonic"] in {"CppCompile","CppLink","CppArchive"}:
            records.append(dict(name=spawn["progressMessage"], kind=spawn["mnemonic"], runner=spawn["runner"],
                                seconds=float(spawn.get("walltime","0s")[:-1])))
    return records


@contextmanager
def external_cache(endpoint, hook):
    stopped = False

    def stop():
        nonlocal stopped
        stopped = True
        subprocess.run([hook, "stop"], check=True, timeout=90)

    try:
        yield endpoint, stop if hook else None
    finally:
        if stopped:
            subprocess.run([hook, "restore"], check=True, timeout=90)


def machine_details(tools):
    cpu = next((line.partition(":")[2].strip() for line in Path("/proc/cpuinfo").read_text().splitlines()
                if line.startswith("model name")), "unknown")
    cgroup = Path("/sys/fs/cgroup/cpu.max")
    return dict(cpu=cpu, cpu_quota=cgroup.read_text().strip() if cgroup.exists() else None,
                java=subprocess.check_output(["java", "-version"], stderr=subprocess.STDOUT, text=True).strip(),
                worker_bazel_sha256=digest(tools/"bazel"),
                bundled_gateway_sha256=digest(ROOT/"bin/gateway.jar"),
                bazel_remote_sha256=digest(tools/"bazel-remote") if (tools/"bazel-remote").exists() else None)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("output",type=Path)
    p.add_argument("--tools",type=Path,required=True)
    p.add_argument("--trials",type=int,default=2)
    p.add_argument("--backend", choices=["all","local","java","bazel-remote"],default="all")
    p.add_argument("--endpoint",help="Dedicated empty remote cache, reached from this worker")
    p.add_argument("--outage-hook", type=Path, help="Executable that stops/restores one node of a dedicated external Java cluster")
    args=p.parse_args()
    if args.outage_hook and (not args.endpoint or args.backend != "java"):
        p.error("An outage hook requires --endpoint and --backend java")
    if args.trials<1 or (args.endpoint and (args.backend not in ("java","bazel-remote") or args.trials!=1)):
        p.error("External endpoint requires one trial and a named remote backend; use a new empty cache each time")
    tools=args.tools.resolve()
    out=args.output.resolve()
    out.mkdir(parents=True)
    bazel=tools/"bazel"
    assert digest(bazel)=="a40ac69263440761199fcb8da47ad4e3f328cbe79ffbf4ecc14e5ba252857307"
    config = dict(platform=platform.platform(), topology="external endpoint" if args.endpoint else "single host, loopback",
                  compiler=subprocess.check_output(["gcc","-dumpfullversion"],text=True).strip(), bazel="6.5.0",
                  re2="5723bb8950318135ed9cf4fc76bed988a087f536", trials=args.trials, backend=args.backend,
                  jobs=2, external_outage=bool(args.outage_hook))
    config.update(machine_details(tools))
    (out/"environment.json").write_text(json.dumps(config, indent=2) + "\n")
    names=["java","bazel-remote","local"] if args.backend=="all" else [args.backend]
    with tempfile.TemporaryDirectory() as tmp,(out/"results.csv").open("w",newline="") as csvfile:
        root=Path(tmp)
        src=root/"re2"
        shutil.copytree(ROOT/"benchmarks/re2",src)
        subprocess.run([bazel, "--batch", "--ignore_all_rc_files", f"--output_user_root={root/'install'}", "version"], cwd=src, check=True, stdout=subprocess.DEVNULL)
        writer=csv.DictWriter(csvfile,fieldnames=FIELDS)
        writer.writeheader()
        for trial in range(args.trials):
            offset=trial%len(names)
            for name in names[offset:]+names[:offset]:
                label=f"{trial+1}-{name}"
                logs=out/label
                logs.mkdir()
                data=root/label
                data.mkdir()
                context=(external_cache(args.endpoint, args.outage_hook.resolve() if args.outage_hook else None)
                         if args.endpoint else backend(name,data,logs,tools/"bazel-remote"))
                with context as (endpoint,stop):
                    relay=meter(endpoint) if endpoint else nullcontext(("",dict(upload=0,download=0),[]))
                    with relay as (url,counts,callbacks):
                        stages=["cold","unchanged","one-source","shared-header"] + (["node-outage"] if stop else [])
                        for stage in stages:
                            edited=None
                            if stage=="one-source":
                                edited=src/"re2/stringpiece.cc"
                            elif stage=="shared-header":
                                edited=src/"re2/stringpiece.h"
                            if edited:
                                original=edited.read_bytes()
                                old, new = ((b"if (size_ <= 0 || pos >= size_)", b"if (pos >= size_)")
                                            if stage == "one-source" else
                                            (b"return data_ + size_;", b"return size_ ? data_ + size_ : data_;"))
                                assert original.count(old) == 1
                                edited.write_bytes(original.replace(old,new))
                            if stage=="node-outage":
                                callbacks.append(stop)
                            base=root/"worker"
                            raw=root/"spawns.json"
                            cmd=[bazel,"--batch","--ignore_all_rc_files",f"--output_user_root={root/'install'}",f"--output_base={base}",
                                "--host_jvm_args=-XX:ActiveProcessorCount=2","build","--jobs=2","--spawn_strategy=local","--disk_cache=",
                                f"--distdir={tools/'dist'}",f"--remote_cache={url}","--remote_upload_local_results="+("true" if stage=="cold" else "false"),
                                f"--execution_log_json_file={raw}","//:cache_probe"]
                            before=counts.copy()
                            with (logs/(stage+".log")).open("wb") as log:
                                start=time.monotonic()
                                subprocess.run(cmd,cwd=src,env={**os.environ,"CC":shutil.which("gcc")},stdout=log,stderr=log,check=True)
                                elapsed=time.monotonic()-start
                            binary=src/"bazel-bin/cache_probe"
                            assert subprocess.check_output([binary]).strip()==b"PASS"
                            rows=actions(raw)
                            (logs/(stage+".actions.json")).write_text(json.dumps(rows,indent=2))
                            hits=[r for r in rows if r["runner"]=="remote cache hit"]
                            comp=[r for r in rows if r["kind"]=="CppCompile"]
                            assert len(comp)>=20 and not callbacks
                            if name=="local" or stage=="cold": assert not hits
                            elif stage in ("unchanged","node-outage"): assert len(hits)==len(rows)
                            else: assert any(r["runner"]=="local" for r in comp)
                            writer.writerow(dict(trial=trial+1,backend=name,scenario=stage,seconds=round(elapsed,4),hits=len(hits),
                                compile_hits=sum(r["kind"]=="CppCompile" for r in hits),compile_actions=len(comp),actions=len(rows),
                                upload_bytes=counts["upload"]-before["upload"],download_bytes=counts["download"]-before["download"],
                                executable_sha256=digest(binary)))
                            csvfile.flush()
                            print(label,stage,round(elapsed,2),len(hits),"/",len(rows),flush=True)
                            if edited: edited.write_bytes(original)
                            shutil.rmtree(base)
                shutil.rmtree(data)


if __name__=="__main__":
    main()
