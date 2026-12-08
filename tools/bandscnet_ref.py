#!/usr/bin/env python3
"""Reference data for the native Band-SCNet DSP parity check.

Writes, into --out:
  in.f32           3 blocks of interleaved stereo float32 (4096*2 samples each)
  ref_analysis.bin analysis tensor of block 0, model layout [bin][frame][plane]
  ref_analysis2.bin analysis tensor of block 2 (after history carry-over)
  fake_out.bin     deterministic fake model output, model layout [bin][frame][16]
  fake_out2.bin    second fake model output for the previous-frame cache check
  ref_vocal1.bin   reference vocals for block 1 (from fake_out, zero history)
  ref_accomp1.bin  reference accompaniment for block 1
  ref_vocal2.bin   reference vocals for block 2 (previous = fake_out[-3:])
  ref_accomp2.bin  reference accompaniment for block 2

Uses the same DSP as extracted_bandscnet/spectral_wrapper.py.
"""
import argparse
from pathlib import Path

import numpy as np

RATE, FFT, HOP, FRAMES = 48000, 2048, 512, 8
BLOCK, HISTORY = HOP * FRAMES, FFT - HOP
WINDOW = np.hamming(FFT).astype(np.float32)


def analysis_block(pcm, history):
    audio = np.concatenate((history, pcm))
    frames = np.stack([audio[i * HOP:i * HOP + FFT] for i in range(FRAMES)])
    bins = np.fft.rfft(frames * WINDOW[None, :, None], axis=1)[:, :1024]
    packed = np.stack((bins[:, :, 0].real, bins[:, :, 0].imag,
                       bins[:, :, 1].real, bins[:, :, 1].imag), axis=1)
    return packed[None].astype(np.float32), audio[-HISTORY:].copy()


def unpack_output(output):
    planes = np.asarray(output)[0].reshape(FRAMES, 4, 2, 2, 1024)
    spectra = planes[:, :, :, 0] + 1j * planes[:, :, :, 1]
    return np.pad(spectra, ((0, 0), (0, 0), (0, 0), (0, 1)))


def synthesis_block(output, previous):
    current = unpack_output(output)
    spectra = np.concatenate((previous, current), axis=0)
    frames = np.fft.irfft(spectra, n=FFT, axis=-1)
    length = (len(frames) - 1) * HOP + FFT
    audio = np.zeros((length, 4, 2), dtype=np.float64)
    denominator = np.zeros(length, dtype=np.float64)
    for i, frame in enumerate(frames):
        start = i * HOP
        audio[start:start + FFT] += frame.transpose(2, 0, 1) * WINDOW[:, None, None]
        denominator[start:start + FFT] += WINDOW.astype(np.float64) ** 2
    region = slice(HISTORY, HISTORY + BLOCK)
    block = (audio[region] / denominator[region, None, None]).astype(np.float32)
    return block, current[-3:].copy()


def to_model_layout(nhwc):
    """[1,8,P,1024] -> flat [bin][frame][plane]."""
    return np.transpose(nhwc[0], (2, 0, 1)).copy()


def from_model_layout(flat, planes):
    return np.transpose(flat.reshape(1024, FRAMES, planes), (1, 2, 0))[None]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--blocks", type=int, default=3)
    args = ap.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    rng = np.random.default_rng(1234)

    # Music-like test signal: chord tones plus a vocal-ish glide and noise.
    n = BLOCK * args.blocks
    t = np.arange(n) / RATE
    left = (0.30 * np.sin(2 * np.pi * 220.0 * t) + 0.20 * np.sin(2 * np.pi * 330.0 * t + 0.4)
            + 0.10 * np.sin(2 * np.pi * (700.0 + 40.0 * np.sin(2 * np.pi * 0.5 * t)) * t)
            + 0.02 * rng.standard_normal(n))
    right = (0.28 * np.sin(2 * np.pi * 220.0 * t + 0.7) + 0.18 * np.sin(2 * np.pi * 440.0 * t)
             + 0.08 * np.sin(2 * np.pi * 1100.0 * t + 0.9) + 0.02 * rng.standard_normal(n))
    pcm = np.stack((left, right), axis=1).astype(np.float32)
    pcm.astype(np.float32).tofile(args.out / "in.f32")

    history = np.zeros((HISTORY, 2), dtype=np.float32)
    for b in range(args.blocks):
        packed, history = analysis_block(pcm[b * BLOCK:(b + 1) * BLOCK], history)
        to_model_layout(packed).astype(np.float32).tofile(
            args.out / f"ref_analysis{b + 1}.bin")

    out1 = (rng.standard_normal((1, FRAMES, 16, 1024)) * 0.05).astype(np.float32)
    out2 = (rng.standard_normal((1, FRAMES, 16, 1024)) * 0.05).astype(np.float32)
    to_model_layout(out1).astype(np.float32).tofile(args.out / "fake_out.bin")
    to_model_layout(out2).astype(np.float32).tofile(args.out / "fake_out2.bin")

    block1, prev = synthesis_block(out1, np.zeros((3, 4, 2, 1025), dtype=np.complex64))
    block1[:, 0].astype(np.float32).tofile(args.out / "ref_block1.bin")
    block1[:, 1:].sum(axis=1).astype(np.float32).tofile(args.out / "ref_accomp1.bin")
    block2, _ = synthesis_block(out2, prev)
    block2[:, 0].astype(np.float32).tofile(args.out / "ref_block2.bin")
    block2[:, 1:].sum(axis=1).astype(np.float32).tofile(args.out / "ref_accomp2.bin")

    vocal_rms = float(np.sqrt(np.mean(block1[:, 0] ** 2)))
    accomp_rms = float(np.sqrt(np.mean(block1[:, 1:].sum(axis=1) ** 2)))
    print(f"reference written to {args.out}: "
          f"block1 vocals rms {vocal_rms:.4f}, accompaniment rms {accomp_rms:.4f}")


if __name__ == "__main__":
    main()
