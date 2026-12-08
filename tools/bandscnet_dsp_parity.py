#!/usr/bin/env python3
"""Compare the native Band-SCNet DSP (tools/bandscnet_dsp_host.cpp) with the
NumPy reference (tools/bandscnet_ref.py).

Builds the host harness, runs it, and diffs the fixtures. Exits non-zero when a
discrepancy is above the tolerance, so it can gate a change.
"""
import argparse
import subprocess
import sys
import tempfile
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parent.parent
FFT, FRAMES, BINS, BLOCK = 2048, 8, 1024, 4096


def build(workdir: Path) -> Path:
    cc = ["gcc", "-O2", "-I", str(ROOT / "extern/kissfft")]
    subprocess.run(cc + ["-c", str(ROOT / "extern/kissfft/kiss_fft.c"), "-o", str(workdir / "kiss_fft.o")], check=True)
    subprocess.run(cc + ["-c", str(ROOT / "extern/kissfft/kiss_fftr.c"), "-o", str(workdir / "kiss_fftr.o")], check=True)
    exe = workdir / "bandscnet_dsp_host"
    subprocess.run([
        "g++", "-O2", "-std=c++17",
        "-I", str(ROOT / "app/src/main/cpp"), "-I", str(ROOT / "extern/kissfft"),
        str(ROOT / "app/src/main/cpp/bandscnet_dsp.cpp"),
        str(ROOT / "tools/bandscnet_dsp_host.cpp"),
        str(workdir / "kiss_fft.o"), str(workdir / "kiss_fftr.o"),
        "-o", str(exe),
    ], check=True)
    return exe


def compare(workdir: Path, name: str, ref_name: str, tolerance: float) -> float:
    ref = np.fromfile(workdir / ref_name, dtype=np.float32)
    got = np.fromfile(workdir / name, dtype=np.float32)
    if ref.shape != got.shape:
        raise SystemExit(f"{name}: shape {got.shape} != reference {ref.shape}")
    diff = float(np.max(np.abs(ref - got))) if ref.size else 0.0
    scale = float(np.max(np.abs(ref))) if ref.size else 0.0
    status = "OK" if diff <= tolerance else "FAIL"
    print(f"  {name:<20} max|diff| {diff:.3e}  (peak {scale:.3f})  {status}")
    return diff if status == "FAIL" else 0.0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--keep", action="store_true", help="keep the temporary fixture directory")
    args = ap.parse_args()

    tmp_ctx = tempfile.TemporaryDirectory(prefix="bandscnet_dsp_")
    workdir = Path(tmp_ctx.name)
    try:
        print("generating NumPy reference fixtures...")
        subprocess.run([sys.executable, str(ROOT / "tools/bandscnet_ref.py"), "--out", str(workdir)], check=True)
        print("building native DSP harness...")
        exe = build(workdir)
        subprocess.run([str(exe), str(workdir)], check=True)

        print("comparing:")
        failures = 0.0
        for name, ref in (("out_analysis1.bin", "ref_analysis1.bin"),
                          ("out_analysis2.bin", "ref_analysis2.bin")):
            # Spectral values reach ~1e4 for full-scale audio; use a relative check.
            ref_data = np.fromfile(workdir / ref, dtype=np.float32)
            got = np.fromfile(workdir / name, dtype=np.float32)
            denom = float(np.max(np.abs(ref_data))) or 1.0
            failures += compare(workdir, name, ref, 1e-5 * denom)
        failures += compare(workdir, "out_block1.bin", "ref_block1.bin", 2e-5)
        failures += compare(workdir, "out_block2.bin", "ref_block2.bin", 2e-5)
        failures += compare(workdir, "out_accomp1.bin", "ref_accomp1.bin", 2e-5)
        failures += compare(workdir, "out_accomp2.bin", "ref_accomp2.bin", 2e-5)

        if failures > 0:
            print("PARITY FAILED")
            return 1
        print("PARITY OK")
        return 0
    finally:
        if args.keep:
            print(f"fixtures kept in {workdir}")
            tmp_ctx._finalizer.detach()  # noqa: SLF001
        tmp_ctx.cleanup()


if __name__ == "__main__":
    sys.exit(main())
