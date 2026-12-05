#!/usr/bin/env python3
"""Extract openWakeWord features matching OwwDetector.java and train hey_edison.onnx."""
import argparse
import os
import wave
from pathlib import Path

import numpy as np
import onnxruntime as ort
import torch
import torch.nn as nn
from torch.utils.data import DataLoader, TensorDataset

ROOT = Path(__file__).resolve().parents[2]
MODELS_DIR = ROOT / "launcher" / "third_party" / "wakeword" / "models"
WORK = Path(__file__).resolve().parent / ".work"
AUDIO_DIR = WORK / "audio"
VAL_FEATS_PATH = WORK / "hf" / "validation_set_features.npy"
OUT_ONNX = MODELS_DIR / "hey_edison.onnx"

CHUNK = 1280
MEL_CONTEXT = 480
MEL_BINS = 32
EMB_WINDOW = 76
EMB_STEP = 8
EMB_DIM = 96
FEATURES = 16


def load_wav_16k(path: Path) -> np.ndarray:
    with wave.open(str(path), "rb") as w:
        assert w.getframerate() == 16000 and w.getnchannels() == 1 and w.getsampwidth() == 2
        raw = w.readframes(w.getnframes())
    return np.frombuffer(raw, dtype=np.int16).astype(np.float32)


class OwwFeatureExtractor:
    """Matches launcher/src-oww/com/av/r1/home/OwwDetector.java."""

    def __init__(self, mel_path: Path, emb_path: Path):
        opts = ort.SessionOptions()
        opts.intra_op_num_threads = 2
        self.mel = ort.InferenceSession(str(mel_path), opts, providers=["CPUExecutionProvider"])
        self.emb = ort.InferenceSession(str(emb_path), opts, providers=["CPUExecutionProvider"])
        self.mel_in = self.mel.get_inputs()[0].name
        self.emb_in = self.emb.get_inputs()[0].name

        # 4s seed noise matching OwwDetector.seedFeatures()
        rng = np.random.default_rng(7)
        noise = rng.integers(-1000, 1000, size=16000 * 4, dtype=np.int32).astype(np.float32)
        spec = self._mel(noise)
        wins = [spec[s:s + EMB_WINDOW] for s in range(0, len(spec) - EMB_WINDOW + 1, EMB_STEP)]
        self.seed = self._emb_batch(np.stack(wins)[..., None])  # [K, 96]

    def _mel(self, samples: np.ndarray) -> np.ndarray:
        out = self.mel.run(None, {self.mel_in: samples[None, :].astype(np.float32)})[0]
        frames = out[0, 0]  # [frames, 32]
        return frames / 10.0 + 2.0

    def _emb_batch(self, windows: np.ndarray) -> np.ndarray:
        out = self.emb.run(None, {self.emb_in: windows.astype(np.float32)})[0]
        return out[:, 0, 0, :]  # [batch, 96]

    def extract_stream(self, pcm: np.ndarray) -> np.ndarray:
        """Run chunk-by-chunk exactly like OwwDetector.feed(), returning [T, 96] embeddings."""
        n_chunks = len(pcm) // CHUNK
        if n_chunks == 0:
            return np.zeros((0, EMB_DIM), dtype=np.float32)

        raw = np.zeros(CHUNK + MEL_CONTEXT, dtype=np.float32)
        mel_buf = [np.ones((EMB_WINDOW, MEL_BINS), dtype=np.float32)]
        mel_frames = np.ones((EMB_WINDOW, MEL_BINS), dtype=np.float32)

        windows = []
        for c in range(n_chunks):
            chunk = pcm[c * CHUNK:(c + 1) * CHUNK]
            raw[:MEL_CONTEXT] = raw[CHUNK:]
            raw[MEL_CONTEXT:] = chunk
            new_frames = self._mel(raw)
            mel_frames = np.concatenate([mel_frames, new_frames], axis=0)[-10 * 97:]
            windows.append(mel_frames[-EMB_WINDOW:])

        embs = self._emb_batch(np.stack(windows)[..., None])  # [n_chunks, 96]
        full = np.concatenate([self.seed, embs], axis=0)
        return full, len(self.seed)


def find_speech_bounds(pcm: np.ndarray) -> tuple[int, int]:
    peak = np.max(np.abs(pcm))
    if peak < 50.0:
        return 0, len(pcm)
    # 20ms RMS
    win = 320
    n = len(pcm) // win
    if n == 0:
        return 0, len(pcm)
    rms = np.sqrt(np.mean(pcm[:n * win].reshape(n, win) ** 2, axis=1))
    thresh = max(80.0, 0.08 * np.max(rms))
    active = np.where(rms >= thresh)[0]
    if len(active) == 0:
        return 0, len(pcm)
    return int(active[0] * win), int((active[-1] + 1) * win)


def add_reverb(x: np.ndarray, rng: np.random.Generator) -> np.ndarray:
    rt = rng.uniform(0.08, 0.22)
    ir_len = int(16000 * rt)
    t = np.arange(ir_len, dtype=np.float32) / 16000.0
    ir = rng.normal(0, 1, ir_len).astype(np.float32) * np.exp(-6.9 * t / rt)
    ir[0] = 1.0
    ir /= np.sqrt(np.sum(ir ** 2))
    y = np.convolve(x, ir)[:len(x)]
    return y.astype(np.float32)


def augment_positive(pcm: np.ndarray, rng: np.random.Generator, mode: int) -> tuple[np.ndarray, int]:
    """Place trimmed positive speech in a 2.8s buffer with acoustic augmentation.
    Returns (buffer_pcm, end_sample_index).
    """
    s0, s1 = find_speech_bounds(pcm)
    speech = pcm[max(0, s0 - 800):min(len(pcm), s1 + 800)].copy()
    if len(speech) < 1600:
        speech = pcm.copy()

    if mode == 1:  # quiet
        speech *= rng.uniform(0.08, 0.25)
    elif mode == 2:  # loud / slight gain
        speech *= rng.uniform(0.7, 1.25)
    elif mode == 3:  # noisy
        speech *= rng.uniform(0.3, 1.0)
        snr_db = rng.uniform(6.0, 20.0)
        sig_rms = np.sqrt(np.mean(speech ** 2)) + 1e-6
        noise_rms = sig_rms / (10 ** (snr_db / 20.0))
        speech = speech + rng.normal(0, noise_rms, len(speech)).astype(np.float32)
    elif mode == 4:  # reverb + mild noise
        speech = add_reverb(speech, rng) * rng.uniform(0.25, 0.9)

    buf_len = int(16000 * 3.8)
    bg_rms = 0.0 if mode == 0 else rng.uniform(10.0, 180.0)
    buf = np.zeros(buf_len, dtype=np.float32) if bg_rms == 0.0 else rng.normal(0, bg_rms, buf_len).astype(np.float32)

    lead = int(rng.uniform(1.4, 2.0) * 16000)
    if lead + len(speech) > buf_len - 3200:
        lead = max(16000, buf_len - 3200 - len(speech))
    end_idx = min(buf_len, lead + len(speech))
    n_copy = end_idx - lead
    buf[lead:end_idx] += speech[:n_copy]
    return np.clip(buf, -32768, 32767), end_idx


class OwwClassifier(nn.Module):
    def __init__(self, hidden: int = 128):
        super().__init__()
        self.net = nn.Sequential(
            nn.Flatten(),
            nn.Linear(FEATURES * EMB_DIM, hidden),
            nn.LayerNorm(hidden),
            nn.ReLU(),
            nn.Dropout(0.25),
            nn.Linear(hidden, hidden),
            nn.LayerNorm(hidden),
            nn.ReLU(),
            nn.Dropout(0.25),
            nn.Linear(hidden, 1),
            nn.Sigmoid(),
        )

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        return self.net(x)


def build_features(ext: OwwFeatureExtractor, pos_wavs: list[Path], neg_wavs: list[Path], cache_path: Path):
    if cache_path.exists():
        print(f"Loading cached features from {cache_path}...")
        d = np.load(cache_path)
        return d["pos_x"], d["neg_adv_x"]

    rng = np.random.default_rng(123)
    pos_windows = []
    premature_neg_windows = []

    print(f"Extracting features for {len(pos_wavs)} positive WAVs (5x augmented)...")
    for idx, p in enumerate(pos_wavs):
        pcm = load_wav_16k(p)
        for mode in range(5):
            buf, end_idx = augment_positive(pcm, rng, mode)
            embs, seed_len = ext.extract_stream(buf)
            end_chunk = seed_len + (end_idx + CHUNK - 1) // CHUNK
            # Target windows right as "Hey Edison" finishes
            for offset in (-1, 0, 1):
                t = end_chunk + offset
                if FEATURES <= t <= len(embs):
                    pos_windows.append(embs[t - FEATURES:t])
            # Premature windows (e.g. just "Hey") as negatives so it waits for "Edison"
            if end_chunk - 6 >= FEATURES:
                t_early = end_chunk - 6
                premature_neg_windows.append(embs[t_early - FEATURES:t_early])
        if (idx + 1) % 100 == 0:
            print(f"  processed {idx + 1}/{len(pos_wavs)} positive WAVs")

    print(f"Extracting features for {len(neg_wavs)} adversarial negative WAVs...")
    neg_windows = list(premature_neg_windows)
    for idx, p in enumerate(neg_wavs):
        pcm = load_wav_16k(p)
        lead = 32000  # 2.0s silence/bg to flush seed features, matching OwwHarness
        for noisy in (False, True):
            buf = np.zeros(lead + len(pcm) + 16000, dtype=np.float32)
            buf[lead:lead + len(pcm)] = pcm * (rng.uniform(0.2, 1.0) if noisy else 1.0)
            if noisy:
                buf += rng.normal(0, rng.uniform(50, 400), len(buf)).astype(np.float32)
            embs, seed_len = ext.extract_stream(np.clip(buf, -32768, 32767))
            start_t = max(FEATURES, seed_len + (lead // CHUNK) - 2)
            for t in range(start_t, len(embs) + 1):
                neg_windows.append(embs[t - FEATURES:t])
        if (idx + 1) % 100 == 0:
            print(f"  processed {idx + 1}/{len(neg_wavs)} negative WAVs")

    pos_x = np.stack(pos_windows).astype(np.float32)
    neg_adv_x = np.stack(neg_windows).astype(np.float32)
    np.savez_compressed(cache_path, pos_x=pos_x, neg_adv_x=neg_adv_x)
    print(f"Saved feature cache: pos={pos_x.shape}, neg_adv={neg_adv_x.shape}")
    return pos_x, neg_adv_x


def train_stage(model, pos_x, adv_neg_x, gen_neg_x, epochs, lr, batch_size, device):
    opt = torch.optim.AdamW(model.parameters(), lr=lr, weight_decay=1e-4)
    sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, T_max=epochs)

    n_pos = len(pos_x)
    n_adv = len(adv_neg_x)
    n_gen = len(gen_neg_x)
    rng = np.random.default_rng(7)

    model.train()
    for ep in range(1, epochs + 1):
        # Always include ALL adversarial negatives + sampled general negatives
        k_gen = min(n_gen, n_pos * 4)
        gen_idx = rng.choice(n_gen, size=k_gen, replace=False)
        x = np.concatenate([pos_x, adv_neg_x, gen_neg_x[gen_idx]], axis=0)
        y = np.concatenate([
            np.ones(n_pos, dtype=np.float32),
            np.zeros(n_adv + k_gen, dtype=np.float32),
        ])
        w = np.concatenate([
            np.ones(n_pos, dtype=np.float32),
            np.full(n_adv, 2.5, dtype=np.float32),
            np.full(k_gen, 1.5, dtype=np.float32),
        ])

        ds = TensorDataset(torch.from_numpy(x), torch.from_numpy(y), torch.from_numpy(w))
        dl = DataLoader(ds, batch_size=batch_size, shuffle=True)

        total_loss = 0.0
        for bx, by, bw in dl:
            bx, by, bw = bx.to(device), by.to(device).unsqueeze(1), bw.to(device).unsqueeze(1)
            opt.zero_grad()
            pred = model(bx)
            loss = (nn.functional.binary_cross_entropy(pred, by, reduction="none") * bw).mean()
            loss.backward()
            opt.step()
            total_loss += loss.item() * len(bx)
        sched.step()
        if ep == 1 or ep % 5 == 0 or ep == epochs:
            print(f"  epoch {ep:2d}/{epochs} loss={total_loss / len(x):.4f}")


@torch.no_grad()
def predict_batched(model, x: np.ndarray, device, batch_size: int = 2048) -> np.ndarray:
    model.eval()
    out = []
    for i in range(0, len(x), batch_size):
        bx = torch.from_numpy(x[i:i + batch_size]).to(device)
        out.append(model(bx).cpu().numpy().ravel())
    return np.concatenate(out) if out else np.zeros(0, dtype=np.float32)


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--epochs", type=int, default=20)
    ap.add_argument("--rebuild-cache", action="store_true")
    args = ap.parse_args()

    pos_wavs = sorted((AUDIO_DIR / "pos").glob("*.wav"))
    neg_wavs = sorted((AUDIO_DIR / "neg").glob("*.wav"))
    assert pos_wavs and neg_wavs, "Run generate_audio.py first!"

    cache_path = WORK / "features_cache.npz"
    if args.rebuild_cache and cache_path.exists():
        cache_path.unlink()

    ext = OwwFeatureExtractor(MODELS_DIR / "melspectrogram.onnx", MODELS_DIR / "embedding_model.onnx")
    pos_x, neg_adv_x = build_features(ext, pos_wavs, neg_wavs, cache_path)

    # Hold out 10% of positives & adversarial negatives for validation
    rng = np.random.default_rng(99)
    p_perm = rng.permutation(len(pos_x))
    n_val_pos = max(50, len(pos_x) // 10)
    val_pos_x, tr_pos_x = pos_x[p_perm[:n_val_pos]], pos_x[p_perm[n_val_pos:]]

    a_perm = rng.permutation(len(neg_adv_x))
    n_val_adv = max(100, len(neg_adv_x) // 10)
    val_adv_x, tr_adv_x = neg_adv_x[a_perm[:n_val_adv]], neg_adv_x[a_perm[n_val_adv:]]

    # Load precomputed general negative features (ACAV100M/validation_set_features.npy)
    print(f"Loading general negative features from {VAL_FEATS_PATH}...")
    val_feats = np.load(VAL_FEATS_PATH, mmap_mode="r")
    # Slice into non-overlapping [16, 96] windows (step 4 = 320ms)
    split = int(len(val_feats) * 0.75)
    tr_gen_idx = np.arange(0, split - FEATURES, 4)
    val_gen_idx = np.arange(split, len(val_feats) - FEATURES, 4)

    # Materialize up to 120,000 general training windows + all validation windows
    if len(tr_gen_idx) > 120000:
        tr_gen_idx = rng.choice(tr_gen_idx, size=120000, replace=False)
    tr_gen_x = np.stack([val_feats[i:i + FEATURES] for i in tr_gen_idx]).astype(np.float32)
    val_gen_x = np.stack([val_feats[i:i + FEATURES] for i in val_gen_idx]).astype(np.float32)
    print(f"Train: pos={len(tr_pos_x)}, adv_neg={len(tr_adv_x)}, gen_neg={len(tr_gen_x)}")
    print(f"Val:   pos={len(val_pos_x)}, adv_neg={len(val_adv_x)}, gen_neg={len(val_gen_x)}")

    device = torch.device("mps" if torch.backends.mps.is_available() else "cpu")
    print(f"Training on device: {device}")
    model = OwwClassifier(hidden=128).to(device)

    print("Stage 1 training...")
    train_stage(model, tr_pos_x, tr_adv_x, tr_gen_x, epochs=args.epochs, lr=1e-3, batch_size=256, device=device)

    # Hard negative mining
    print("Mining hard negatives...")
    adv_scores = predict_batched(model, tr_adv_x, device)
    gen_scores = predict_batched(model, tr_gen_x, device)
    hard_adv = tr_adv_x[adv_scores > 0.15]
    hard_gen = tr_gen_x[gen_scores > 0.15]
    print(f"Found {len(hard_adv)} hard adv_neg and {len(hard_gen)} hard gen_neg windows (score > 0.15)")
    boosted_adv = np.concatenate([tr_adv_x, hard_adv, hard_adv, hard_adv], axis=0) if len(hard_adv) else tr_adv_x
    boosted_gen = np.concatenate([tr_gen_x, hard_gen, hard_gen, hard_gen], axis=0) if len(hard_gen) else tr_gen_x
    print("Stage 2 fine-tuning with hard negatives...")
    train_stage(model, tr_pos_x, boosted_adv, boosted_gen, epochs=max(10, args.epochs // 2), lr=3e-4, batch_size=256, device=device)

    # Evaluate
    p_scores = predict_batched(model, val_pos_x, device)
    a_scores = predict_batched(model, val_adv_x, device)
    g_scores = predict_batched(model, val_gen_x, device)
    val_hours = (len(val_gen_x) * 4 * 0.08) / 3600.0
    print("\n--- Validation Results ---")
    for th in (0.3, 0.5, 0.7):
        pos_rec = np.mean(p_scores >= th) * 100
        adv_fp = np.mean(a_scores >= th) * 100
        gen_fp_hr = np.sum(g_scores >= th) / max(val_hours, 1e-6)
        print(f"  threshold={th:.1f}: pos_recall={pos_rec:.2f}%, adv_neg_fp={adv_fp:.2f}%, gen_fp_per_hr={gen_fp_hr:.2f} (over {val_hours:.2f}h)")

    # Export to ONNX
    model_cpu = model.cpu().eval()
    dummy = torch.randn(1, FEATURES, EMB_DIM, dtype=torch.float32)
    torch.onnx.export(
        model_cpu,
        dummy,
        str(OUT_ONNX),
        input_names=["x"],
        output_names=["score"],
        opset_version=17,
        dynamo=False,
    )
    print(f"\nExported {OUT_ONNX} ({OUT_ONNX.stat().st_size / 1024:.1f} KB)")

    # Verify ONNX output matches PyTorch
    sess = ort.InferenceSession(str(OUT_ONNX), providers=["CPUExecutionProvider"])
    test_in = val_pos_x[:5]
    pt_out = model_cpu(torch.from_numpy(test_in)).detach().numpy()
    ort_out = np.concatenate([sess.run(None, {"x": test_in[i:i + 1]})[0] for i in range(5)], axis=0)
    max_diff = np.max(np.abs(pt_out - ort_out))
    print(f"ONNX vs PyTorch max diff: {max_diff:.2e}")


if __name__ == "__main__":
    main()
