"""Capture real compiler inputs and outputs from pinned hiredis first-parent history."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile

TIP = "60e5075d4ac77424809f855ba3e398df7aacefe8"
UNITS = ("alloc.c", "async.c", "hiredis.c", "net.c", "read.c", "sds.c", "sockcompat.c")
sha = lambda data: hashlib.sha256(data).hexdigest()


def capture(repo, output):
    def git(*args):
        return subprocess.check_output(["git", "-C", repo, *args])

    output.mkdir(parents=True, exist_ok=True)
    objects = output / "objects"
    objects.mkdir()
    commits = git("rev-list", "--first-parent", "--max-count=48", TIP).decode().splitlines()[::-1]
    if len(commits) != 48:
        raise ValueError("Fetch at least 48 first-parent commits ending at the pinned release")
    compiler = subprocess.check_output(["gcc", "-v"], stderr=subprocess.STDOUT).decode()
    seen = {}
    trace = []
    for commit in commits:
        with tempfile.TemporaryDirectory() as folder:
            work = Path(folder)
            names = git("ls-tree", "--name-only", commit).decode().splitlines()
            for name in names:
                if name.endswith((".c", ".h")):
                    (work / name).write_bytes(git("show", commit + ":" + name))
            actions = []
            for unit in UNITS:
                source = subprocess.check_output(["gcc", "-O2", "-E", "-P", unit], cwd=work)
                key = sha(compiler.encode() + b"\0gcc -O2 -x cpp-output -c\0" + unit.encode() + b"\0" + source)
                if key not in seen:
                    subprocess.run(["gcc", "-O2", "-x", "cpp-output", "-c", "-", "-o", "unit.o"],
                                   input=source, cwd=work, check=True)
                    blob = (work / "unit.o").read_bytes()
                    digest = sha(blob)
                    (objects / digest).write_bytes(blob)
                    seen[key] = dict(unit=unit, key=key, digest=digest, size=len(blob))
                actions.append(seen[key])
            trace.append(dict(commit=commit, actions=actions))
    (output / "trace.json").write_text(json.dumps(dict(tip=TIP, compiler=compiler, commits=trace), indent=2) + "\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("repository", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    capture(args.repository, args.output)
