"""Package the final project from its release file list, preserving executable modes."""
import argparse
import hashlib
from pathlib import Path
from tempfile import NamedTemporaryFile
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

ROOT = Path(__file__).resolve().parent


def package(output):
    names = (ROOT / "release-files.txt").read_text().splitlines()
    if sorted(set(names)) != names:
        raise ValueError("Release paths must be sorted and unique")
    with NamedTemporaryFile(dir=output.parent, delete=False) as temp:
        pending = Path(temp.name)
    try:
        with ZipFile(pending, "w") as archive:
            for name in names:
                path = ROOT / name
                if path.resolve() != path or not path.is_relative_to(ROOT):
                    raise ValueError(name)
                info = ZipInfo("replicated-build-cache/" + name, (2026, 12, 14, 0, 0, 0))
                info.create_system = 3
                executable = path.suffix == ".sh" or path.name == "mvnw"
                info.external_attr = (0o100755 if executable else 0o100644) << 16
                info.compress_type = ZIP_DEFLATED
                archive.writestr(info, path.read_bytes())
        with ZipFile(pending) as archive:
            if archive.testzip() is not None:
                raise ValueError("ZIP checksum check failed")
        pending.replace(output)
    finally:
        pending.unlink(missing_ok=True)
    with output.open("rb") as stream:
        print(hashlib.file_digest(stream, "sha256").hexdigest(), output.name)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("output", type=Path)
    package(parser.parse_args().output.resolve())
