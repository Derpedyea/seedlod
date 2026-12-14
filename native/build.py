"""Rebuild the freestanding SIMD resources with Zig 0.14.1."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

here = Path(__file__).resolve().parent
resources = here.parent / "src/main/resources/dev/winter/seedlod/natives"
compiler = os.environ.get("ZIG", "zig")
with tempfile.TemporaryDirectory() as work:
    for system, target, suffix, flags in [
        ("macos", "macos", "dylib", []),
        ("linux", "linux-musl", "so", []),
        ("windows", "windows-msvc", "dll", ["/noentry", "/timestamp:0"]),
    ]:
        for arch in ("aarch64", "x86_64"):
            name = f"perlin-{system}-{arch}.{suffix}"
            subprocess.run([compiler, "cc", "-target", f"{arch}-{target}", "-O3", "-s",
                            "-ffreestanding", "-fno-stack-protector", "-fno-sanitize=all",
                            "-fno-fast-math", "-ffp-contract=off", "-nostdlib", "-c" if flags else "-shared",
                            str(here / "perlin.c"), "-o", "perlin.obj" if flags else name], cwd=work, check=True)
            if flags:
                subprocess.run([compiler, "lld-link", "/dll", *flags, "perlin.obj", f"/out:{name}"], cwd=work, check=True)
    resources.mkdir(parents=True, exist_ok=True)
    for path in Path(work).glob("perlin-*"):
        if path.suffix in (".dylib", ".so", ".dll"):
            shutil.copyfile(path, resources / path.name)
