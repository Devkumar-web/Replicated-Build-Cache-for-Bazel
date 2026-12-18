"""Disposable replicated build cache. Optional Bazel and Docker checks use real clients."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
from pathlib import Path
import shutil
import sqlite3
import statistics
import socket
import subprocess
import tempfile
import threading
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

project = Path(__file__).resolve().parent
jar = project / "bin/gateway.jar"
events = []

def record(message, **values):
    print(message, values, flush=True)
    events.append(dict(event=message, **values))
    (out/"events.json").write_text(json.dumps(events, indent=2) + "\n")

def sha(data):
    return hashlib.sha256(data).hexdigest()

def port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]

def call(url, data=None, expect=200):
    request = Request(url, data=data, method="GET" if data is None else "PUT",
                      headers={"Content-Type": "application/octet-stream"})
    try:
        with urlopen(request, timeout=15) as response:
            status, body = response.status, response.read()
    except HTTPError as error:
        status, body = error.code, error.read()
    assert status == expect, (status, expect, url, body[:150])
    return body

def until(fn, timeout=55):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        if fn():
            return
        time.sleep(.1)
    raise AssertionError(f"Timed out waiting for {fn}")

def varint(n):
    result = bytearray()
    while n >= 128:
        result.append(128 | (n & 127))
        n >>= 7
    result.append(n)
    return bytes(result)

def field(tag, data):
    return varint(tag * 8 + 2) + varint(len(data)) + data

def action(*blobs):
    result = b""
    for i, blob in enumerate(blobs):
        digest = field(1, sha(blob).encode()) + b"\x10" + varint(len(blob))
        result += field(2, field(1, f"o{i}".encode()) + field(2, digest))
    return result

class Cluster:
    def __init__(self, work):
        self.work = work
        self.ports = {n: port() for n in "abcg"}
        self.procs = {}
        self.base = self.url("g")
        self.cache = "--remote_cache=" + self.base
        self.nodes = ",".join(f"{n}={self.url(n)}" for n in "abc")
        self.src = work/"src"
        shutil.copytree(project/"examples/invoice", self.src)

    def url(self, n):
        return f"http://127.0.0.1:{self.ports[n]}"

    def start(self, n):
        flags = ([f"--cache.nodes={self.nodes}", "--cache.replica-budget=2000000",
                  "--cache.scan-ms=400", "--cache.orphan-grace-ms=3500",
                  "--cache.repair-bytes-per-second=256000"] if n == "g" else ["--cache.storage-admin=true"])
        with (out/f"{n}.log").open("ab") as log:
            self.procs[n] = subprocess.Popen(["java", "-XX:ActiveProcessorCount=2", "-Xmx120m", "-jar", str(jar),
                f"--cache.root={self.work/n}", "--server.address=127.0.0.1", f"--server.port={self.ports[n]}", *flags], stdout=log, stderr=log)

    def ready(self, n):
        def check():
            assert self.procs[n].poll() is None, f"See {n}.log"
            try:
                call(self.url(n)+"/metrics")
                return True
            except (URLError, ConnectionError):
                return False
        until(check)

    def stop(self, n):
        p = self.procs.pop(n)
        p.kill()
        p.wait(timeout=10)

    def metrics(self, n="g"):
        return {line.split()[0]:float(line.split()[1]) for line in call(self.url(n)+"/metrics").decode().splitlines()}

    def build(self, label):
        flags = [str(args.bazel.resolve()), "--batch", "--ignore_all_rc_files",
                 "--output_user_root="+str(self.work/"bazelroot"), "--output_base="+str(self.work/label),
                 "--host_jvm_args=-XX:ActiveProcessorCount=2", "build", "--jobs=2", "--spawn_strategy=local",
                 "--disk_cache=", self.cache, "--execution_log_json_file="+str(out/(label+".json"))]
        if args.distdir:
            flags.append("--distdir="+str(args.distdir.resolve()))
        with (out/(label+".log")).open("w") as log:
            subprocess.run(flags+["//:invoice"], cwd=self.src, stdout=log, stderr=log, check=True)
        assert subprocess.check_output([self.src/"bazel-bin/invoice"]).strip() == b"total=42"

    def run(self):
        for n in "abcg":
            self.start(n)
        for n in "abcg":
            self.ready(n)
        shared, cold, hot = [bytes([i])*250000 for i in (1,2,3)]
        cas = self.base+"/cas/"
        ac = self.base+"/ac/"
        for data in (shared, cold, hot):
            call(cas+sha(data), data, 204)
        coldkey, hotkey = sha(b"cold action"), sha(b"hot action")
        call(ac+coldkey, action(shared,cold), 204)
        call(ac+hotkey, action(shared,hot), 204)
        if args.bazel:
            self.build("prime")
        with sqlite3.connect(self.work/"g"/"actions.sqlite") as db:
            rows = db.execute("SELECT DISTINCT r.hash FROM replicas r JOIN refs f ON r.hash=f.hash WHERE r.first='a' OR r.second='a'")
            original = {h:(self.work/"a/cas"/h).read_bytes() for h, in rows}
        assert original
        def latency():
            start = time.monotonic()
            assert call(cas+sha(shared)) == shared
            return 1000 * (time.monotonic()-start)
        baseline = [latency() for _ in range(12)]
        self.stop("a")
        shutil.move(self.work/"a",self.work/"retired-volume")
        self.start("a")
        self.ready("a")
        start = time.monotonic()
        def restored():
            return all(p.exists() and p.read_bytes() == data for key,data in original.items()
                       for p in [self.work/"a/cas"/key])
        with ThreadPoolExecutor(1) as pool:
            build = pool.submit(self.build, "repair-build") if args.bazel else None
            samples = []
            while not restored():
                assert time.monotonic() - start < 55
                samples.append(latency())
                time.sleep(.03)
            assert samples
            elapsed = time.monotonic()-start
            if build:
                build.result()
        record("Replacement volume repaired", blobs=len(original), bytes=sum(map(len,original.values())), seconds=round(elapsed,3), healthy_read_median_ms=round(statistics.median(baseline),2),
               repair_read_median_ms=round(statistics.median(samples),2), repair_samples=len(samples))
        path = next(self.work/n/"cas"/sha(shared) for n in "abc" if (self.work/n/"cas"/sha(shared)).exists())
        prior = self.metrics()["cache_repairs_total"]
        path.write_bytes(b"!"*len(shared))
        assert call(cas+sha(shared)) == shared
        until(lambda: self.metrics()["cache_repairs_total"] > prior and path.read_bytes() == shared)
        record("Same-size corruption repaired and checksum verified", hash=sha(shared))
        (out/"before-restart.prom").write_bytes(call(self.base+"/metrics"))
        # Restart the gateway while preserving the metadata volume.
        self.stop("g")
        self.start("g")
        self.ready("g")
        assert call(ac+hotkey) == action(shared,hot)
        record("Gateway restart preserved action and replicas")
        # Make the cold action older than all other eligible actions except possible Bazel entries.
        active = threading.Event()
        def reader():
            count = 0
            while not active.is_set():
                assert call(ac+hotkey) == action(shared,hot)
                assert call(cas+sha(shared)) == shared
                count += 1
            return count
        with ThreadPoolExecutor(2) as pool:
            reads = pool.submit(reader)
            build = pool.submit(self.build, "pressure-build") if args.bazel else None
            try:
                time.sleep(.2)
                incoming = b"pressure"*50000
                call(cas+sha(incoming), incoming, 204)
                call(ac+sha(b"new action"), action(incoming), 204)
                if build: build.result()
            finally:
                active.set()
            count = reads.result()
        assert count > 0
        call(ac+coldkey, expect=404)
        assert call(ac+hotkey) == action(shared,hot)
        assert not any((self.work/n/"cas"/sha(cold)).exists() for n in "abc")
        assert sum((self.work/n/"cas"/sha(shared)).exists() for n in "abc") == 2
        actual = sum(self.metrics(n)["cache_local_blob_bytes"] for n in "abc")
        reserved = self.metrics()["cache_reserved_replica_bytes"]
        assert actual == reserved <= 2000000, (actual, reserved)
        record("LRU evicted cold action while shared output stayed readable", concurrent_reads=count, physical_bytes=actual)
        if args.bazel:
            # Occupy essentially the entire budget to evict even the original build's outputs.
            filler = b"Z"*999999
            call(cas+sha(filler), filler, 204)
            call(ac+sha(b"full-budget action"), action(filler), 204)
            self.build("rebuild")
            assert "3 local" in (out/"rebuild.log").read_text()
            record("Fresh Bazel build passed after eviction", output="total=42")
        call(cas+sha(b"x"*1000001), b"x"*1000001, 507)
        # Force a one-copy write: select an artifact whose second designated node is down.
        for i in range(1000):
            orphan = str(i).encode()
            pair = sorted("abc",key=lambda n:sha((sha(orphan)+":"+n).encode()),reverse=True)[:2]
            if pair[1]=="a": break
        self.stop("a")
        call(cas+sha(orphan),orphan,503)
        partial = self.work/pair[0]/"cas"/sha(orphan)
        assert partial.exists()
        self.start("a")
        self.ready("a")
        until(lambda:not partial.exists())
        call(cas+sha(orphan),expect=404)
        record("Partial upload reclaimed after grace interval")
        if args.disk_full:
            self.disk_full()
        for n in "abcg":
            (out/(n+".prom")).write_bytes(call(self.url(n)+"/metrics"))

    def disk_full(self):
        # A fresh private tmpfs isolates ENOSPC from the host and all other services.
        portnum = port()
        cmd = ["docker","run","-d","--rm","--tmpfs","/data:rw,size=4m","-p",f"127.0.0.1:{portnum}:17891",
               "-v",str(jar)+":/app.jar:ro","eclipse-temurin:21-jre-jammy","java","-XX:ActiveProcessorCount=2",
               "-Xmx96m","-jar","/app.jar","--cache.root=/data","--server.address=0.0.0.0"]
        cid = subprocess.check_output(cmd,text=True).strip()
        try:
            base = f"http://127.0.0.1:{portnum}"
            def ready():
                try: return bool(call(base+"/metrics"))
                except (URLError,ConnectionError): return False
            until(ready)
            small = b"existing"
            call(base+"/cas/"+sha(small),small,204)
            large = b"x"*(6*1024*1024)
            call(base+"/cas/"+sha(large),large,507)
            call(base+"/cas/"+sha(large),expect=404)
            assert call(base+"/cas/"+sha(small)) == small
            record("Real ENOSPC returned 507; prior object remained intact")
        finally:
            subprocess.run(["docker","rm","-f",cid],check=True,stdout=subprocess.DEVNULL)

if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--jar", type=Path, default=jar, help="gateway JAR for the live demo")
    parser.add_argument("--evidence", type=Path, default=Path("runs") / f"demo-{time.time_ns()}", help="new output directory")
    parser.add_argument("--bazel", type=Path, help="Bazel 6.5 executable")
    parser.add_argument("--distdir", type=Path, help="prefetched Bazel rule archives")
    parser.add_argument("--disk-full", action="store_true", help="requires Docker; use a disposable 4 MiB tmpfs")
    args = parser.parse_args()
    jar = args.jar.resolve(strict=True)
    out = args.evidence.resolve()
    out.mkdir(parents=True)
    print(f"Starting one gateway and three storage nodes. Results: {out}", flush=True)
    with tempfile.TemporaryDirectory() as temp:
        cluster = Cluster(Path(temp))
        try:
            cluster.run()
        finally:
            for node in list(cluster.procs):
                cluster.stop(node)
    from presentation import render
    print(f"Demo passed. Open the presentation in your browser: {render(out)}")
