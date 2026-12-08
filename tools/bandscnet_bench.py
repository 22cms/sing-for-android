#!/usr/bin/env python3
"""Band-SCNet model-only benchmark on the host.

One inference = one 4096-frame block: 29 inputs, 29 outputs, no DSP and no
resampling, which is the same boundary used by the app's `runBandscnet`.
Reproduces the protocol of extracted_bandscnet/scripts/bench_fair.py
(25 warm-up iterations, 200 measured iterations) so the numbers can be
compared with ORT_OPTIMIZATION.md.

Usage:
    python3 tools/bandscnet_bench.py [--iters 200] [--threads 1,4]
"""
import argparse
import json
import statistics
import time

import numpy as np

ONNX = "/home/fran/Desktop/aple/extracted_bandscnet/artifacts/bandscnet_ort_optimized.onnx"
MNN = "/home/fran/Desktop/aple/weights-repo-mnn/band_scnet.mnn"
TFLITE = "/home/fran/Desktop/aple/extracted_bandscnet/artifacts/litert_model.tflite"


def stats(ts):
    ts = sorted(ts)
    n = len(ts)
    return {
        "median_ms": round(statistics.median(ts), 3),
        "p10_ms": round(ts[int(0.10 * n)], 3),
        "p90_ms": round(ts[int(0.90 * n)], 3),
        "min_ms": round(ts[0], 3),
    }


def timed(fn, warmup, iters):
    for _ in range(warmup):
        fn()
    ts = []
    for _ in range(iters):
        t = time.perf_counter()
        fn()
        ts.append((time.perf_counter() - t) * 1000.0)
    return stats(ts)


def random_feed(shapes, seed=0):
    """Identical values per tensor name for every runtime (dict order differs)."""
    rng = np.random.default_rng(seed)
    out = {}
    for name in sorted(shapes):
        shape = [d if isinstance(d, int) and d > 0 else 1 for d in shapes[name]]
        out[name] = (rng.standard_normal(shape) * 0.1).astype(np.float32)
    return out


def feeds(session):
    return random_feed({vi.name: vi.shape for vi in session.get_inputs()})


def bench_ort(path, threads, warmup, iters):
    import onnxruntime as ort

    so = ort.SessionOptions()
    so.intra_op_num_threads = threads
    so.inter_op_num_threads = 1
    so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    sess = ort.InferenceSession(path, so, providers=["CPUExecutionProvider"])
    feed = feeds(sess)
    names = [o.name for o in sess.get_outputs()]
    if len(feed) != 29 or len(names) != 29:
        raise SystemExit(f"unexpected I/O: {len(feed)} in / {len(names)} out")
    ref = {}

    def run():
        ref.clear()
        ref.update(zip(names, sess.run(names, feed)))

    st = timed(run, warmup, iters)
    st["provider"] = ",".join(sess.get_providers())
    return st, ref


def _mnn_open(path, threads):
    import MNN

    interp = MNN.Interpreter(path)
    # MNN's Python binding rejects a "backend" key here; the default is CPU.
    session = interp.createSession({"numThread": int(threads), "precision": "normal"})
    ins = interp.getSessionInputAll(session)
    outs = interp.getSessionOutputAll(session)
    if len(ins) != 29 or len(outs) != 29:
        raise SystemExit(f"unexpected MNN I/O: {len(ins)} in / {len(outs)} out")
    return MNN, interp, session, ins, outs


def _mnn_fill(MNN, ins, feed):
    for name, tensor in ins.items():
        shape = tuple(tensor.getShape())
        tensor.copyFrom(MNN.Tensor(shape, MNN.Halide_Type_Float, feed[name].reshape(shape),
                                   MNN.Tensor_DimensionType_Caffe))


def bench_mnn(path, threads, warmup, iters):
    MNN, interp, session, ins, outs = _mnn_open(path, threads)
    feed = random_feed({name: tuple(t.getShape()) for name, t in ins.items()})
    _mnn_fill(MNN, ins, feed)

    def run():
        interp.runSession(session)

    st = timed(run, warmup, iters)

    # A fresh session produces the parity reference: repeated runSession calls can
    # reuse the session input buffers as scratch, so a fresh session is the only
    # way to read back the output of the exact feed above.
    MNN2, interp2, session2, ins2, outs2 = _mnn_open(path, threads)
    _mnn_fill(MNN2, ins2, feed)
    interp2.runSession(session2)
    ref = {}
    for name, tensor in outs2.items():
        shape = tuple(tensor.getShape())
        host = MNN2.Tensor(shape, MNN2.Halide_Type_Float, np.zeros(shape, np.float32),
                          MNN2.Tensor_DimensionType_Caffe)
        tensor.copyToHostTensor(host)
        ref[name] = np.array(host.getData(), dtype=np.float32).reshape(shape)
    st["provider"] = "MNN CPU"
    return st, ref


def bench_tflite(path, threads, warmup, iters):
    from ai_edge_litert.interpreter import Interpreter

    it = Interpreter(model_path=path, num_threads=threads)
    it.allocate_tensors()
    details = it.get_input_details()
    rng = np.random.default_rng(0)
    for d in details:
        it.set_tensor(d["index"], (rng.standard_normal(d["shape"]) * 0.1).astype(np.float32))
    st = timed(it.invoke, warmup, iters)
    st["provider"] = "TFLite XNNPACK"
    # TFLite output positions match the ONNX/MNN names after the identity mapping.
    names = ["Identity"] + [f"Identity_{i}" for i in range(1, 29)]
    ref = {n: it.get_tensor(d["index"]) for n, d in zip(names, it.get_output_details())}
    return st, ref


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--iters", type=int, default=200)
    ap.add_argument("--warmup", type=int, default=25)
    ap.add_argument("--threads", default="1,4")
    ap.add_argument("--json", default=None)
    args = ap.parse_args()
    thread_list = [int(t) for t in args.threads.split(",")]

    results = []
    ort_ref = {}
    for t in thread_list:
        st, ref = bench_ort(ONNX, t, args.warmup, args.iters)
        ort_ref[t] = ref
        results.append({"label": f"ORT CPU t{t}", **st})
        print(f"ORT CPU t{t:<2}        median {st['median_ms']:7.3f}  p10 {st['p10_ms']:7.3f} "
              f"p90 {st['p90_ms']:7.3f}  min {st['min_ms']:7.3f}")

    for t in thread_list:
        try:
            st, ref = bench_mnn(MNN, t, args.warmup, args.iters)
        except Exception as exc:  # noqa: BLE001
            print(f"MNN CPU t{t:<2}        UNAVAILABLE: {str(exc).splitlines()[0]}")
            continue
        results.append({"label": f"MNN CPU t{t}", **st})
        print(f"MNN CPU t{t:<2}        median {st['median_ms']:7.3f}  p10 {st['p10_ms']:7.3f} "
              f"p90 {st['p90_ms']:7.3f}  min {st['min_ms']:7.3f}")
        base = ort_ref[thread_list[0]]
        # The two runtimes permute their outputs differently, so compare by name.
        diffs = {n: float(np.max(np.abs(v - base[n]))) for n, v in ref.items() if n in base}
        worst = max(diffs, key=diffs.get)
        print(f"                       parity vs ORT: worst {worst} max|diff| {diffs[worst]:.3e}")

    try:
        st, _ = bench_tflite(TFLITE, thread_list[0], args.warmup, args.iters)
        results.append({"label": f"TFLite XNNPACK t{thread_list[0]}", **st})
        print(f"TFLite XNNPACK t{thread_list[0]:<2}  median {st['median_ms']:7.3f}  p10 {st['p10_ms']:7.3f} "
              f"p90 {st['p90_ms']:7.3f}  min {st['min_ms']:7.3f}")
    except Exception as exc:  # noqa: BLE001
        print(f"TFLite XNNPACK     UNAVAILABLE: {str(exc).splitlines()[0]}")

    if args.json:
        with open(args.json, "w") as fh:
            json.dump(results, fh, indent=1)
        print(f"written {args.json}")


if __name__ == "__main__":
    main()
