#!/usr/bin/env python3
"""Generate positive ("Hey Edison") and adversarial negative WAVs (16 kHz mono PCM16).

Uses Piper TTS (multi-speaker LibriTTS-R + single-speaker US/UK voices) and
macOS `say` voices for broad speaker, accent, and rate diversity.
"""
import argparse
import os
import subprocess
import tempfile
import wave
from pathlib import Path

import numpy as np
from piper import PiperVoice, SynthesisConfig
from scipy.signal import resample_poly

WORK = Path(__file__).resolve().parent / ".work"
PIPER_DIR = WORK / "hf" / "piper"
AUDIO_DIR = WORK / "audio"

POSITIVE_TEXTS = [
    "Hey Edison",
    "Hey, Edison",
    "Hey Edison!",
    "Hey Edison.",
]

ADVERSARIAL_TEXTS = [
    "Edison",
    "Thomas Edison",
    "Con Edison",
    "Edison bulb",
    "Hey Addison",
    "Hey Madison",
    "Hey Allison",
    "Hey Harrison",
    "Hey Emerson",
    "Hey Anderson",
    "Hey Benjamin",
    "Hey Denison",
    "Hey Nelson",
    "Hey Jason",
    "Hey Mason",
    "Hey Jackson",
    "Hey Jarvis",
    "Hey Siri",
    "Hey Alexa",
    "Hey Google",
    "Hey Muse",
    "Hey medicine",
    "Hey edition",
    "Hey",
    "Hey there",
    "Hey you",
    "Hey what's up",
    "What's the weather like in Chicago today",
    "Hello there, how are you doing this evening",
    "Set a timer for five minutes please",
    "Are we still on for dinner tonight",
    "Harvest jars and jams for the market",
    "Turn on the lights in the living room",
]

MAC_VOICES = [
    "Samantha", "Daniel", "Karen", "Moira", "Tessa", "Fred",
    "Rishi", "Aman", "Tara", "Ralph", "Kathy", "Junior",
    "Eddy (English (US))", "Eddy (English (UK))",
    "Flo (English (US))", "Reed (English (US))",
    "Rocko (English (US))", "Sandy (English (US))",
    "Shelley (English (US))",
]


def save_wav_16k(path: Path, samples: np.ndarray, src_rate: int) -> None:
    if src_rate != 16000:
        from math import gcd
        g = gcd(src_rate, 16000)
        samples = resample_poly(samples.astype(np.float32), 16000 // g, src_rate // g)
    pcm = np.clip(samples, -32768, 32767).astype(np.int16)
    with wave.open(str(path), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(16000)
        w.writeframes(pcm.tobytes())


def synth_piper(voice: PiperVoice, text: str, speaker_id: int | None, length_scale: float) -> tuple[np.ndarray, int]:
    cfg = SynthesisConfig(speaker_id=speaker_id, length_scale=length_scale)
    chunks = [chunk.audio_int16_array for chunk in voice.synthesize(text, syn_config=cfg)]
    if not chunks:
        return np.zeros(0, dtype=np.int16), voice.config.sample_rate
    return np.concatenate(chunks), voice.config.sample_rate


def synth_mac_say(voice: str, rate: int, text: str, out_wav: Path, tmp_dir: Path) -> bool:
    aiff = tmp_dir / "say.aiff"
    r1 = subprocess.run(["say", "-v", voice, "-r", str(rate), "-o", str(aiff), text],
                        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    if r1.returncode != 0 or not aiff.exists():
        return False
    r2 = subprocess.run(["afconvert", "-f", "WAVE", "-d", "LEI16@16000", "-c", "1", str(aiff), str(out_wav)],
                        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    aiff.unlink(missing_ok=True)
    return r2.returncode == 0 and out_wav.exists()


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--libritts-speakers", type=int, default=120, help="Number of LibriTTS-R speakers to sample")
    args = ap.parse_args()

    pos_dir = AUDIO_DIR / "pos"
    neg_dir = AUDIO_DIR / "neg"
    pos_dir.mkdir(parents=True, exist_ok=True)
    neg_dir.mkdir(parents=True, exist_ok=True)

    # 1. Piper LibriTTS-R (multi-speaker)
    libritts_onnx = PIPER_DIR / "en/en_US/libritts_r/medium/en_US-libritts_r-medium.onnx"
    if libritts_onnx.exists():
        print(f"Loading Piper LibriTTS-R ({libritts_onnx.name})...")
        voice = PiperVoice.load(str(libritts_onnx))
        num_spk = voice.config.num_speakers
        rng = np.random.default_rng(42)
        speakers = rng.choice(num_spk, size=min(args.libritts_speakers, num_spk), replace=False)

        count = 0
        for spk in speakers:
            for ls in (0.88, 1.0, 1.15):
                txt = POSITIVE_TEXTS[count % len(POSITIVE_TEXTS)]
                out = pos_dir / f"piper_libri_s{spk}_ls{ls:.2f}.wav"
                if not out.exists():
                    audio, sr = synth_piper(voice, txt, int(spk), ls)
                    if len(audio) > 1600:
                        save_wav_16k(out, audio, sr)
                count += 1

        # Adversarial negatives across a subset of LibriTTS speakers
        neg_speakers = speakers[:40]
        for i, txt in enumerate(ADVERSARIAL_TEXTS):
            for spk in neg_speakers[i % 4::4]:  # ~10 speakers per negative phrase
                out = neg_dir / f"piper_libri_neg{i}_s{spk}.wav"
                if not out.exists():
                    audio, sr = synth_piper(voice, txt, int(spk), 1.0)
                    if len(audio) > 1600:
                        save_wav_16k(out, audio, sr)

    # 2. Single-speaker Piper voices
    single_voices = [
        ("lessac", PIPER_DIR / "en/en_US/lessac/medium/en_US-lessac-medium.onnx"),
        ("ryan", PIPER_DIR / "en/en_US/ryan/medium/en_US-ryan-medium.onnx"),
        ("alan", PIPER_DIR / "en/en_GB/alan/medium/en_GB-alan-medium.onnx"),
    ]
    for name, onnx_path in single_voices:
        if not onnx_path.exists():
            continue
        print(f"Loading Piper {name}...")
        voice = PiperVoice.load(str(onnx_path))
        for idx, txt in enumerate(POSITIVE_TEXTS):
            for ls in (0.82, 0.92, 1.0, 1.10, 1.22):
                out = pos_dir / f"piper_{name}_t{idx}_ls{ls:.2f}.wav"
                if not out.exists():
                    audio, sr = synth_piper(voice, txt, None, ls)
                    if len(audio) > 1600:
                        save_wav_16k(out, audio, sr)
        for i, txt in enumerate(ADVERSARIAL_TEXTS):
            out = neg_dir / f"piper_{name}_neg{i}.wav"
            if not out.exists():
                audio, sr = synth_piper(voice, txt, None, 1.0)
                if len(audio) > 1600:
                    save_wav_16k(out, audio, sr)

    # 3. macOS `say` voices
    print("Synthesizing macOS `say` voices...")
    with tempfile.TemporaryDirectory() as td:
        tmp_dir = Path(td)
        for v in MAC_VOICES:
            safe_v = "".join(c if c.isalnum() else "_" for c in v)
            for rate in (155, 180, 215):
                out = pos_dir / f"say_{safe_v}_r{rate}.wav"
                if not out.exists():
                    synth_mac_say(v, rate, "hey edison", out, tmp_dir)
            # Adversarial negatives for a subset of voices
            if v in ("Samantha", "Daniel", "Karen", "Moira", "Tessa", "Rishi", "Fred"):
                for i, txt in enumerate(ADVERSARIAL_TEXTS):
                    out = neg_dir / f"say_{safe_v}_neg{i}.wav"
                    if not out.exists():
                        synth_mac_say(v, 175, txt, out, tmp_dir)

    print(f"Done! Positives: {len(list(pos_dir.glob('*.wav')))}, Negatives: {len(list(neg_dir.glob('*.wav')))}")


if __name__ == "__main__":
    main()
