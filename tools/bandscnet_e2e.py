#!/usr/bin/env python3
"""End-to-end Band-SCNet check on real 48 kHz music, using the ONNX graph that
the Android app loads (band_scnet.onnx) through ONNX Runtime.

This is the host equivalent of one playback session: the same block loop, the
same positional 28-state feedback, and the same per-recording alignment as
extracted_bandscnet/spectral_wrapper.py. It validates the model contract the
Kotlin/MNN code implements; it cannot validate device runtimes.

Usage:
    python3 tools/bandscnet_e2e.py [--wav ...] [--compare ...]
"""
import argparse
import json
import statistics
import time
import wave
from pathlib import Path

import numpy as np

RATE, FFT, HOP, FRAMES = 48000, 2048, 512, 8
BLOCK, HISTORY = HOP * FRAMES, FFT - HOP
WINDOW = np.hamming(FFT).astype(np.float32)
ONNX = Path("/home/fran/Desktop/aple/weights-repo-mnn/band_scnet.onnx")
MUSIC_DIR = Path("/home/fran/Desktop/aple/extracted_bandscnet/music_test")


def analysis_block(pcm, history):
    audio = np.concatenate((history, pcm))
    frames = np.stack([audio[i * HOP:i * HOP + FFT] for i in range(FRAMES)])
    bins = np.fft.rfft(frames * WINDOW[None, :, None], axis=1)[:, :1024]
    packed = np.stack((bins[:, :, 0].real, bins[:, :, 0].imag,
                       bins[:, :, 1].real, bins[:, :, 1].imag), axis=1)
    # Model (ONNX/MNN) layout: [bin][frame][plane]
    return np.transpose(packed, (2, 0, 1))[None].astype(np.float32), audio[-HISTORY:].copy()


def synthesis_block(output, previous):
    # output arrives as [1, bin, frame, plane]; convert back to [frame, group, channel, bin]
    planes = np.transpose(np.asarray(output)[0], (1, 2, 0)).reshape(FRAMES, 4, 2, 2, 1024)
    current = np.pad(planes[:, :, :, 0] + 1j * planes[:, :, :, 1],
                     ((0, 0), (0, 0), (0, 0), (0, 1)))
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


class MnnSession:
    """MNN path of the app bridge: tensors bound by name, state feedback by name."""

    def __init__(self, path, threads=4):
        import MNN
        self.MNN = MNN
        self.interp = MNN.Interpreter(str(path))
        self.session = self.interp.createSession({"numThread": threads, "precision": "normal"})
        self.ins = self.interp.getSessionInputAll(self.session)
        self.outs = self.interp.getSessionOutputAll(self.session)
        if len(self.ins) != 29 or len(self.outs) != 29:
            raise SystemExit(f"expected 29/29 MNN tensors, got {len(self.ins)}/{len(self.outs)}")
        self.in_names = ["input_1"] + [f"input_{i}" for i in range(2, 30)]
        self.out_names = ["Identity"] + [f"Identity_{i}" for i in range(1, 29)]
        self.state_names_in = self.in_names[1:]
        self.state_names_out = self.out_names[1:]
        self.states = {}
        for name in self.state_names_in:
            shape = tuple(self.ins[name].getShape())
            self.states[name] = np.zeros(shape, dtype=np.float32)
        self.times = []

    def _host(self, shape):
        data = np.zeros(shape, dtype=np.float32)
        return data, self.MNN.Tensor(shape, self.MNN.Halide_Type_Float, data,
                                     self.MNN.Tensor_DimensionType_Caffe)

    def __call__(self, packed):
        tensor = self.ins["input_1"]
        shape = tuple(tensor.getShape())
        data = np.ascontiguousarray(packed, dtype=np.float32).reshape(shape)
        tensor.copyFrom(self.MNN.Tensor(shape, self.MNN.Halide_Type_Float, data,
                                        self.MNN.Tensor_DimensionType_Caffe))
        for name in self.state_names_in:
            state = self.states[name]
            self.ins[name].copyFrom(self.MNN.Tensor(state.shape, self.MNN.Halide_Type_Float,
                                                    state, self.MNN.Tensor_DimensionType_Caffe))
        t0 = time.perf_counter()
        self.interp.runSession(self.session)
        self.times.append((time.perf_counter() - t0) * 1000.0)
        # The Python binding copies into a fresh buffer, so read back via getData().
        def read(name):
            shape = tuple(self.outs[name].getShape())
            _, host = self._host(shape)
            self.outs[name].copyToHostTensor(host)
            return np.array(host.getData(), dtype=np.float32).reshape(shape)

        out_data = read("Identity")
        new_states = {}
        # Positional pairing: output position i feeds input position i, so
        # Identity_1 -> input_2 ... Identity_28 -> input_29.
        for i, name in enumerate(self.state_names_out):
            new_states[self.state_names_in[i]] = read(name)
        self.states = new_states
        return out_data


class Session:
    """29-input Band-SCNet session with positional recurrent state feedback."""

    def __init__(self, path, threads=4):
        import onnxruntime as ort
        so = ort.SessionOptions()
        so.intra_op_num_threads = threads
        so.inter_op_num_threads = 1
        so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
        self.sess = ort.InferenceSession(str(path), so, providers=["CPUExecutionProvider"])
        names = list(self.sess.get_inputs())
        outs = list(self.sess.get_outputs())
        if len(names) != 29 or len(outs) != 29:
            raise SystemExit(f"expected 29/29 tensors, got {len(names)}/{len(outs)}")
        self.in_names = [v.name for v in names]
        self.out_names = [v.name for v in outs]
        shapes = [tuple(v.shape) for v in names]
        self.states = [np.zeros(s, dtype=np.float32) for s in shapes[1:]]
        self.times = []

    def __call__(self, packed):
        feed = {self.in_names[0]: packed}
        for i, state in enumerate(self.states):
            feed[self.in_names[i + 1]] = state
        t0 = time.perf_counter()
        res = self.sess.run(self.out_names, feed)
        self.times.append((time.perf_counter() - t0) * 1000.0)
        self.states = [np.ascontiguousarray(r) for r in res[1:]]
        return res[0]


def read_wav(path):
    with wave.open(str(path), "rb") as w:
        if w.getsampwidth() != 2:
            raise SystemExit(f"{path}: expected 16-bit PCM")
        channels = w.getnchannels()
        data = np.frombuffer(w.readframes(w.getnframes()), dtype="<i2").astype(np.float32) / 32768.0
    data = data.reshape(-1, channels)
    if channels == 1:
        data = np.repeat(data, 2, axis=1)
    return data


def read_float_wav(path):
    """Minimal reader for 32-bit float WAV (format tag 3); `wave` rejects it."""
    data = Path(path).read_bytes()
    if data[0:4] != b"RIFF" or data[8:12] != b"WAVE":
        return None
    pos = 12
    channels = None
    while pos + 8 <= len(data):
        chunk_id = data[pos:pos + 4]
        size = int.from_bytes(data[pos + 4:pos + 8], "little")
        body = data[pos + 8:pos + 8 + size]
        if chunk_id == b"fmt ":
            fmt = int.from_bytes(body[0:2], "little")
            if fmt != 3:
                return None
            channels = int.from_bytes(body[2:4], "little")
        elif chunk_id == b"data" and channels:
            return np.frombuffer(body, dtype="<f4").reshape(-1, channels)
        pos += 8 + size + (size & 1)
    return None


def separate(pcm, session):
    history = np.zeros((HISTORY, 2), dtype=np.float32)
    previous = np.zeros((3, 4, 2, 1025), dtype=np.complex64)
    padded_length = ((len(pcm) + HISTORY + BLOCK - 1) // BLOCK) * BLOCK + BLOCK
    padded = np.pad(pcm, ((0, padded_length - len(pcm)), (0, 0)))
    chunks = []
    for start in range(0, len(padded), BLOCK):
        packed, history = analysis_block(padded[start:start + BLOCK], history)
        block, previous = synthesis_block(session(packed), previous)
        chunks.append(block)
    groups = np.concatenate(chunks)[HISTORY:HISTORY + len(pcm)]
    return groups


def metrics(mixture, groups, trim=48000):
    vocals = groups[:, 0]
    accomp = groups[:, 1:].sum(axis=1)
    recon = vocals + accomp
    sl = slice(trim, len(mixture) - trim)
    a = mixture[sl].ravel().astype(np.float64)
    b = recon[sl].ravel().astype(np.float64)
    gain = float(np.dot(a, b) / max(np.dot(b, b), 1e-12))
    err = a - gain * b
    return {
        "vocals_rms": float(np.sqrt(np.mean(vocals ** 2))),
        "vocals_peak": float(np.max(np.abs(vocals))),
        "accomp_rms": float(np.sqrt(np.mean(accomp ** 2))),
        "accomp_peak": float(np.max(np.abs(accomp))),
        "finite": bool(np.isfinite(groups).all()),
        "group_rms": [float(np.sqrt(np.mean(groups[:, g] ** 2))) for g in range(4)],
        "correlation": float(np.corrcoef(a, b)[0, 1]),
        "snr_db": float(10 * np.log10(np.sum(a ** 2) / max(np.sum(err ** 2), 1e-30))),
        "gain": gain,
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--wav", default=str(MUSIC_DIR / "reference.wav"))
    ap.add_argument("--compare", default=str(MUSIC_DIR))
    ap.add_argument("--onnx", default=str(ONNX))
    ap.add_argument("--threads", type=int, default=4)
    ap.add_argument("--engine", choices=["ort", "mnn"], default="ort")
    ap.add_argument("--mnn", default="/home/fran/Desktop/aple/weights-repo-mnn/band_scnet.mnn")
    ap.add_argument("--json", default=None)
    args = ap.parse_args()

    pcm = read_wav(Path(args.wav))
    if args.engine == "mnn":
        session = MnnSession(Path(args.mnn), args.threads)
    else:
        session = Session(Path(args.onnx), args.threads)
    t0 = time.perf_counter()
    groups = separate(pcm, session)
    elapsed = time.perf_counter() - t0

    m = metrics(pcm, groups)
    audio_seconds = len(pcm) / RATE
    times = session.times
    print(f"separated {audio_seconds:.1f} s of 48 kHz stereo in {elapsed:.2f} s "
          f"({audio_seconds / elapsed:.1f}x real time, host {args.engine.upper()} CPU {args.threads} threads)")
    print(f"inference per block: median {statistics.median(times):.2f} ms, "
          f"min {min(times):.2f} ms  (blocks {len(times)})")
    print(f"finite={m['finite']}  vocals rms {m['vocals_rms']:.4f} peak {m['vocals_peak']:.4f}")
    print(f"accompaniment rms {m['accomp_rms']:.4f} peak {m['accomp_peak']:.4f}")
    print(f"group rms {['%.4f' % v for v in m['group_rms']]}")
    print(f"reconstruction: correlation {m['correlation']:.8f}, SNR {m['snr_db']:.2f} dB, gain {m['gain']:.6f}")

    ref_vocals = read_float_wav(Path(args.compare) / "vocals_float.wav")
    if ref_vocals is not None and len(ref_vocals) == len(pcm):
        got = groups[:, 0]
        corr = float(np.corrcoef(got.ravel(), ref_vocals.ravel())[0, 1])
        scale = float(np.sqrt(np.mean(ref_vocals ** 2)) / max(np.sqrt(np.mean(got ** 2)), 1e-12))
        err = float(np.max(np.abs(got * scale - ref_vocals)))
        print(f"vs saved TFLite/LiteRT vocals: correlation {corr:.8f}, "
              f"rms ratio {scale:.6f}, max|diff| after gain {err:.2e}")
        m["reference_correlation"] = corr
        m["reference_rms_ratio"] = scale
        m["reference_max_diff"] = err

    expected = Path(args.compare) / "metrics.json"
    if expected.exists():
        ref = json.loads(expected.read_text())
        print(f"saved metrics.json: reconstruction correlation {ref['reconstruction']['correlation']:.8f}, "
              f"SNR {ref['reconstruction']['snr_db']:.2f} dB, "
              f"accomp peak {ref['accompaniment']['peak']:.4f}")

    if args.json:
        Path(args.json).write_text(json.dumps(m, indent=1))
        print(f"written {args.json}")


if __name__ == "__main__":
    main()
