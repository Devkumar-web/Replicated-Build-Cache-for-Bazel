"""Launch disposable cache services exclusively for the RE2 benchmark."""
from contextlib import ExitStack, contextmanager
import hashlib
from pathlib import Path
import subprocess
import sys
import time
from urllib.request import urlopen
from urllib.error import URLError

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(1, str(ROOT))
from demo import port

JAR = ROOT / "bin/gateway.jar"


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


@contextmanager
def backend(name, work, logdir, remote):
    if name == "local":
        yield "", None
        return
    with ExitStack() as stack:
        def start(label, command, probe):
            log = stack.enter_context((logdir / (label + ".log")).open("wb"))
            proc = subprocess.Popen(command, stdout=log, stderr=log)
            def stop():
                if proc.poll() is None:
                    proc.kill()
                proc.wait()
            stack.callback(stop)
            deadline = time.monotonic() + 60
            while time.monotonic() < deadline and proc.poll() is None:
                try:
                    with urlopen(probe, timeout=2):
                        return stop
                except (URLError, TimeoutError):
                    time.sleep(.1)
            raise RuntimeError(f"{label} failed to start; see {log.name}")

        if name == "bazel-remote":
            address = f"127.0.0.1:{port()}"
            url = "http://" + address
            start(name, [remote, "--dir=" + str(work/"storage"), "--max_size=1",
                         "--grpc_address=none", "--http_address=" + address], url + "/status")
        else:
            nodes = []
            for label in ("a", "b", "c", "gateway"):
                listen = port()
                url = f"http://127.0.0.1:{listen}"
                flag = "--cache.nodes=" + ",".join(nodes) if label == "gateway" else "--cache.storage-admin=true"
                stop_node = start(label, ["java", "-XX:ActiveProcessorCount=2", "-Xmx128m", "-jar", str(JAR),
                              "--server.address=127.0.0.1", f"--server.port={listen}",
                              f"--cache.root={work/label}", flag], url + "/metrics")
                if label == "a":
                    outage = stop_node
                nodes.append(label + "=" + url)
        yield url, outage if name == "java" else None


