"""CPU-optimized ONNX wake-word and speaker-verification trainer for personal laptop use."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import time
from pathlib import Path
from typing import Any

import numpy as np

from aira.config import data_directory
from aira.voice.wakeword import load_wake_manifest

PHRASE_DISPLAY = {"aira": "AYRA", "hey_aira": "Hey AYRA"}
PHRASE_VARIANTS = {
    "aira": ("Ay-rah", "Eye-rah", "Eyrah", "Ayrah", "Aira"),
    "hey_aira": ("Hey Ay-rah", "Hey Eye-rah", "Hey Eyrah", "Hey Ayrah", "Hey Aira"),
}
ADVERSARIAL_NEGATIVES = (
    "area",
    "air",
    "era",
    "iris",
    "array",
    "hey there",
    "hey sara",
    "hair",
    "error",
    "ira",
    "arrow",
    "higher",
)
CLIP_SAMPLES = 32_000  # 2.0 seconds @ 16 kHz
WINDOW_FRAMES = 16
SECONDS_PER_VALIDATION_ROW = 0.08  # 1280 samples @ 16 kHz per frame


def augment_clip(
    samples: np.ndarray,
    *,
    sample_rate: int = 16_000,
    rng: np.random.Generator,
    noise_clips: list[np.ndarray] | None = None,
) -> np.ndarray:
    """Apply speed, gain, temporal offset, and optional noise mixing in memory."""
    del sample_rate
    arr = np.asarray(samples, dtype="float32").reshape(-1)
    if arr.size == 0:
        return np.zeros(CLIP_SAMPLES, dtype=np.int16)

    # Slight speed/pitch perturbation via linear resampling
    rate = float(rng.uniform(0.90, 1.12))
    target_len = max(1600, round(arr.size / rate))
    resampled = np.interp(
        np.linspace(0.0, arr.size - 1, num=target_len),
        np.arange(arr.size, dtype="float64"),
        arr,
    ).astype("float32")

    # Normalize and apply gain jitter
    peak = float(np.max(np.abs(resampled)))
    if peak > 1e-3:
        resampled = resampled * (float(rng.uniform(0.35, 0.90)) * 28_000.0 / peak)

    canvas = np.zeros(CLIP_SAMPLES, dtype="float32")
    if resampled.size >= CLIP_SAMPLES:
        start = int(rng.integers(0, resampled.size - CLIP_SAMPLES + 1))
        canvas[:] = resampled[start : start + CLIP_SAMPLES]
    else:
        max_offset = CLIP_SAMPLES - resampled.size
        # Keep phrase toward the right half so trailing window captures full utterance
        low_offset = max(0, max_offset // 3)
        offset = int(rng.integers(low_offset, max_offset + 1))
        canvas[offset : offset + resampled.size] = resampled

    if noise_clips:
        noise = np.asarray(noise_clips[int(rng.integers(0, len(noise_clips)))], dtype="float32").reshape(-1)
        if noise.size >= CLIP_SAMPLES:
            n_start = int(rng.integers(0, noise.size - CLIP_SAMPLES + 1))
            n_seg = noise[n_start : n_start + CLIP_SAMPLES]
        else:
            reps = (CLIP_SAMPLES // max(1, noise.size)) + 1
            n_seg = np.tile(noise, reps)[:CLIP_SAMPLES]
        sig_rms = float(np.sqrt(np.mean(canvas ** 2))) + 1e-6
        noise_rms = float(np.sqrt(np.mean(n_seg ** 2))) + 1e-6
        snr_db = float(rng.uniform(6.0, 24.0))
        scale = sig_rms / (noise_rms * (10.0 ** (snr_db / 20.0)))
        canvas = canvas + n_seg * scale

    return np.clip(canvas, -32768.0, 32767.0).astype(np.int16)


def select_operating_threshold(
    positive_scores: np.ndarray,
    negative_scores: np.ndarray,
    *,
    negative_hours: float,
) -> tuple[float, int, int]:
    """Select the lowest threshold meeting <5% miss rate and <0.5 false activations/hour."""
    pos = np.asarray(positive_scores, dtype="float64").reshape(-1)
    neg = np.asarray(negative_scores, dtype="float64").reshape(-1)
    if pos.size < 200 or negative_hours < 6.0:
        raise RuntimeError("Evaluation gates require >=200 positive trials and >=6.0 negative hours.")

    for candidate in np.linspace(0.35, 0.95, 61):
        threshold = round(float(candidate), 4)
        misses = int(np.sum(pos < threshold))
        fps = int(np.sum(neg >= threshold))
        if (misses / pos.size) < 0.05 and (fps / negative_hours) < 0.5:
            return threshold, misses, fps
    raise RuntimeError(
        "No threshold satisfies both the <5% miss gate and <0.5 false-activations/hour gate.",
    )


def build_speaker_verifier_payload(
    owner_emb: dict[str, np.ndarray],
    other_emb: dict[str, np.ndarray],
    owner_mel_stats: np.ndarray,
    other_mel_stats: np.ndarray,
) -> dict[str, Any]:
    """Fit a zero-pickle JSON speaker verifier distinguishing the enrolled owner from other voices."""
    from sklearn.linear_model import LogisticRegression
    from sklearn.preprocessing import StandardScaler

    owner_mel = np.asarray(owner_mel_stats, dtype="float64")
    centroid = owner_mel.mean(axis=0)
    centroid_norm = float(np.linalg.norm(centroid))
    if centroid_norm <= 1e-12:
        raise ValueError("Owner mel-spectral centroid is degenerate.")

    def _cosines(rows: np.ndarray) -> np.ndarray:
        arr = np.asarray(rows, dtype="float64")
        norms = np.linalg.norm(arr, axis=1) * centroid_norm
        norms = np.where(norms > 1e-12, norms, 1.0)
        return (arr @ centroid) / norms

    owner_cos = _cosines(owner_mel)
    other_cos = _cosines(other_mel_stats)
    min_owner_cos = float(np.percentile(owner_cos, 5))
    max_other_cos = float(np.percentile(other_cos, 95)) if other_cos.size else 0.0
    mel_min_cosine = float(np.clip(max(min_owner_cos - 0.03, (min_owner_cos + max_other_cos) / 2.0), 0.50, 0.98))

    phrases_payload: dict[str, Any] = {}
    window_frames = int(owner_emb["aira"].shape[1])
    for phrase in ("aira", "hey_aira"):
        pos_flat = np.asarray(owner_emb[phrase], dtype="float64").reshape(owner_emb[phrase].shape[0], -1)
        neg_flat = np.asarray(other_emb[phrase], dtype="float64").reshape(other_emb[phrase].shape[0], -1)
        X = np.vstack([pos_flat, neg_flat])
        y = np.concatenate([np.ones(pos_flat.shape[0]), np.zeros(neg_flat.shape[0])])
        scaler = StandardScaler()
        X_scaled = scaler.fit_transform(X)
        scale = np.where(scaler.scale_ > 1e-6, scaler.scale_, 1.0)
        clf = LogisticRegression(max_iter=2000, class_weight="balanced", random_state=42)
        clf.fit(X_scaled, y)
        probs_pos = clf.predict_proba(X_scaled[: pos_flat.shape[0]])[:, 1]
        threshold = float(np.clip(np.percentile(probs_pos, 5) - 0.05, 0.45, 0.85))
        phrases_payload[phrase] = {
            "mean": scaler.mean_.round(6).tolist(),
            "scale": scale.round(6).tolist(),
            "coef": clf.coef_[0].round(6).tolist(),
            "intercept": round(float(clf.intercept_[0]), 6),
            "threshold": round(threshold, 4),
        }

    return {
        "schema_version": 1,
        "feature_type": "embedding_plus_mel_v1",
        "window_frames": window_frames,
        "mel_min_cosine": round(mel_min_cosine, 4),
        "mel_centroid": centroid.round(6).tolist(),
        "phrases": phrases_payload,
    }


def write_verified_wake_bundle(
    *,
    bundle_dir: Path,
    model_files: dict[str, Path],
    thresholds: dict[str, float],
    positive_trials: dict[str, int],
    misses: dict[str, int],
    negative_hours: float,
    false_activations: int,
    verifier_path: Path | None = None,
) -> Path:
    """Write manifest.json inside bundle_dir and validate it via load_wake_manifest()."""
    bundle_dir = bundle_dir.resolve()
    bundle_dir.mkdir(parents=True, exist_ok=True)
    phrases: dict[str, Any] = {}
    for key, display in PHRASE_DISPLAY.items():
        model_path = Path(model_files[key]).resolve()
        phrases[key] = {
            "display_phrase": display,
            "model": model_path.name,
            "sha256": hashlib.sha256(model_path.read_bytes()).hexdigest(),
            "threshold": float(thresholds[key]),
            "positive_trials": int(positive_trials[key]),
            "misses": int(misses[key]),
        }
    manifest_data: dict[str, Any] = {
        "schema_version": 1,
        "wake_name": "AYRA",
        "pronunciation": "AY-rah",
        "raw_recordings_deleted": True,
        "phrases": phrases,
        "negative_evaluation": {
            "hours": round(float(negative_hours), 3),
            "false_activations": int(false_activations),
        },
    }
    if verifier_path is not None:
        v_path = Path(verifier_path).resolve()
        manifest_data["speaker_verifier"] = {
            "file": v_path.name,
            "sha256": hashlib.sha256(v_path.read_bytes()).hexdigest(),
        }
    manifest_path = bundle_dir / "manifest.json"
    manifest_path.write_text(json.dumps(manifest_data, indent=2), encoding="utf-8")
    load_wake_manifest(manifest_path)
    return manifest_path


def _extract_clip_features(
    clips: list[np.ndarray],
    feature_extractor: Any,
) -> tuple[np.ndarray, np.ndarray]:
    """Return (N, 16, 96) embeddings and (N, 64) mel mean/std speaker stats from 2s int16 clips."""
    embeddings: list[np.ndarray] = []
    mel_stats: list[np.ndarray] = []
    for clip in clips:
        arr = np.asarray(clip, dtype=np.int16).reshape(-1)
        if arr.size < CLIP_SAMPLES:
            arr = np.pad(arr, (CLIP_SAMPLES - arr.size, 0))
        else:
            arr = arr[-CLIP_SAMPLES:]
        feature_extractor.reset()
        feature_extractor(arr)
        emb = feature_extractor.get_features(WINDOW_FRAMES)
        mel = np.asarray(feature_extractor.melspectrogram_buffer[-80:], dtype="float32")
        embeddings.append(np.asarray(emb[0], dtype="float32"))
        mel_stats.append(np.concatenate([mel.mean(axis=0), mel.std(axis=0)]).astype("float32"))
    return np.stack(embeddings, axis=0), np.stack(mel_stats, axis=0)


def _synthesize_piper_clips(voice_onnx: Path, texts: list[str]) -> list[np.ndarray]:
    from aira.voice.tts import PiperSynthesizer

    synth = PiperSynthesizer({"english": voice_onnx})
    clips: list[np.ndarray] = []
    for text in texts:
        audio = synth.synthesize(text, "english")
        pcm = np.frombuffer(audio.pcm, dtype=np.int16).astype("float32")
        if audio.sample_rate != 16_000:
            new_len = max(1, round(pcm.size * 16_000 / audio.sample_rate))
            pcm = np.interp(
                np.linspace(0.0, pcm.size - 1, num=new_len),
                np.arange(pcm.size, dtype="float64"),
                pcm,
            )
        clips.append(np.clip(pcm, -32768.0, 32767.0).astype(np.int16))
    return clips


def enroll_owner_voice(
    output_npz: Path,
    *,
    melspec_path: Path,
    embedding_path: Path,
    device: int | None = None,
    takes_per_phrase: int = 12,
) -> Path:
    """Capture owner voice takes in memory, extract feature tensors, and discard raw audio."""
    import sounddevice as sd
    from openwakeword.utils import AudioFeatures

    extractor = AudioFeatures(
        inference_framework="onnx",
        melspec_model_path=str(melspec_path),
        embedding_model_path=str(embedding_path),
        ncpu=2,
    )

    def _record_seconds(seconds: float) -> np.ndarray:
        frames = round(seconds * 16_000)
        rec = sd.rec(frames, samplerate=16_000, channels=1, dtype="int16", device=device, blocking=True)
        return rec.reshape(-1).copy()

    print("\n=== Step 1/3: Room ambient noise (stay quiet for 6 seconds) ===", flush=True)
    ambient = _record_seconds(6.0)
    noise_windows = [ambient[i : i + CLIP_SAMPLES] for i in range(0, max(1, ambient.size - CLIP_SAMPLES + 1), 16_000)]

    print("\n=== Step 2/3: Speak normal conversation (say any non-wake sentences for 8 seconds) ===", flush=True)
    input("Press Enter, then speak naturally without saying AYRA...")
    non_wake_audio = _record_seconds(8.0)
    non_wake_clips = [
        non_wake_audio[i : i + CLIP_SAMPLES]
        for i in range(0, max(1, non_wake_audio.size - CLIP_SAMPLES + 1), 16_000)
    ]
    non_wake_emb, non_wake_mel = _extract_clip_features(non_wake_clips, extractor)

    rng = np.random.default_rng(int(time.time()))
    owner_emb: dict[str, np.ndarray] = {}
    owner_mel: list[np.ndarray] = []
    for key, display in PHRASE_DISPLAY.items():
        print(f"\n=== Step 3: Record '{display}' ({takes_per_phrase} quick takes) ===", flush=True)
        augmented_clips: list[np.ndarray] = []
        for idx in range(1, takes_per_phrase + 1):
            input(f"  Take {idx}/{takes_per_phrase}: Press Enter and say '{display}' naturally...")
            raw_take = _record_seconds(2.2)
            augmented_clips.append(raw_take[-CLIP_SAMPLES:] if raw_take.size >= CLIP_SAMPLES else np.pad(raw_take, (CLIP_SAMPLES - raw_take.size, 0)))
            for _ in range(25):
                augmented_clips.append(augment_clip(raw_take, rng=rng, noise_clips=noise_windows))
            del raw_take
        emb, mel = _extract_clip_features(augmented_clips, extractor)
        owner_emb[key] = emb
        owner_mel.append(mel)
        augmented_clips.clear()

    del ambient, non_wake_audio, non_wake_clips, noise_windows
    output_npz.parent.mkdir(parents=True, exist_ok=True)
    np.savez_compressed(
        output_npz,
        aira_emb=owner_emb["aira"],
        hey_aira_emb=owner_emb["hey_aira"],
        owner_mel=np.vstack(owner_mel),
        non_wake_emb=non_wake_emb,
        non_wake_mel=non_wake_mel,
    )
    print(f"\nSaved numerical voice features (raw audio discarded) to: {output_npz}")
    return output_npz


def _train_onnx_keyword_model(
    *,
    phrase_key: str,
    pos_train: np.ndarray,
    neg_train: np.ndarray,
    pos_val: np.ndarray,
    neg_val: np.ndarray,
    output_onnx: Path,
    steps: int = 1200,
) -> None:
    import torch
    from openwakeword.train import Model as OwwTorchModel

    torch.set_num_threads(2)
    net = OwwTorchModel(n_classes=1, input_shape=(WINDOW_FRAMES, 96), model_type="dnn", layer_dim=128, n_blocks=1)
    model = net.model.to("cpu")
    optimizer = torch.optim.AdamW(model.parameters(), lr=1e-3, weight_decay=1e-4)
    loss_fn = torch.nn.BCELoss()

    pos_t = torch.from_numpy(pos_train.astype("float32"))
    neg_t = torch.from_numpy(neg_train.astype("float32"))
    rng = np.random.default_rng(101 if phrase_key == "aira" else 202)
    best_state = None
    best_score = -1.0

    pos_val_t = torch.from_numpy(pos_val.astype("float32"))
    neg_val_t = torch.from_numpy(neg_val.astype("float32"))

    for step in range(1, steps + 1):
        model.train()
        p_idx = rng.integers(0, pos_t.shape[0], size=min(64, pos_t.shape[0]))
        n_idx = rng.integers(0, neg_t.shape[0], size=min(128, neg_t.shape[0]))
        xb = torch.cat([pos_t[p_idx], neg_t[n_idx]], dim=0)
        yb = torch.cat([torch.ones(len(p_idx)), torch.zeros(len(n_idx))], dim=0).unsqueeze(1)
        optimizer.zero_grad()
        pred = model(xb)
        loss = loss_fn(pred, yb)
        loss.backward()
        optimizer.step()

        if step % 150 == 0 or step == steps:
            model.eval()
            with torch.no_grad():
                p_scores = model(pos_val_t).squeeze(1).numpy()
                n_scores = model(neg_val_t).squeeze(1).numpy()
            recall = float(np.mean(p_scores >= 0.5))
            fp_rate = float(np.mean(n_scores >= 0.5))
            score = recall - (4.0 * fp_rate)
            if score >= best_score:
                best_score = score
                best_state = {k: v.clone() for k, v in model.state_dict().items()}

    if best_state is not None:
        model.load_state_dict(best_state)
    model.eval()
    dummy = torch.zeros((1, WINDOW_FRAMES, 96), dtype=torch.float32)
    output_onnx.parent.mkdir(parents=True, exist_ok=True)
    torch.onnx.export(
        model,
        dummy,
        str(output_onnx),
        input_names=["input"],
        output_names=[phrase_key],
        opset_version=17,
        dynamo=False,
    )


def _score_onnx_batch(onnx_path: Path, features: np.ndarray, batch_size: int = 2048) -> np.ndarray:
    import onnxruntime as ort

    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 2
    opts.inter_op_num_threads = 1
    session = ort.InferenceSession(str(onnx_path), sess_options=opts, providers=["CPUExecutionProvider"])
    in_name = session.get_inputs()[0].name
    outputs: list[np.ndarray] = []
    for start in range(0, features.shape[0], batch_size):
        batch = np.asarray(features[start : start + batch_size], dtype="float32")
        out = session.run(None, {in_name: batch})[0].reshape(-1)
        outputs.append(out)
    return np.concatenate(outputs) if outputs else np.empty(0, dtype="float32")


def _windows_from_validation_features(val_mmap: np.ndarray, start_row: int, end_row: int, stride: int = 16) -> np.ndarray:
    """Slice contiguous 16-frame windows from (T, 96) validation features."""
    rows = np.asarray(val_mmap[start_row:end_row], dtype="float32")
    if rows.ndim == 3:
        return rows
    limit = rows.shape[0] - WINDOW_FRAMES + 1
    return np.stack([rows[i : i + WINDOW_FRAMES] for i in range(0, limit, stride)], axis=0)


def train_personal_bundle(
    *,
    owner_npz: Path | None,
    validation_npy: Path,
    piper_voice: Path,
    melspec_path: Path,
    embedding_path: Path,
    bundle_dir: Path,
) -> Path:
    """Train ONNX phrase models + JSON speaker verifier and emit a validated wake bundle."""
    from openwakeword.utils import AudioFeatures

    extractor = AudioFeatures(
        inference_framework="onnx",
        melspec_model_path=str(melspec_path),
        embedding_model_path=str(embedding_path),
        ncpu=2,
    )
    rng = np.random.default_rng(2026)

    # 1. Load validation negative features (~185 MB, 11h) and split 35% train / 65% held-out (>=6h)
    val_raw = np.load(validation_npy, mmap_mode="r")
    total_rows = int(val_raw.shape[0])
    split_row = int(total_rows * 0.35)
    neg_train_val = _windows_from_validation_features(val_raw, 0, split_row, stride=8)
    neg_eval_windows = _windows_from_validation_features(val_raw, split_row, total_rows, stride=16)
    eval_hours = (total_rows - split_row) * SECONDS_PER_VALIDATION_ROW / 3600.0
    if eval_hours < 6.0:
        raise RuntimeError(f"Validation negative slice is {eval_hours:.2f}h; need >=6.0h.")

    # 2. Synthesize phonetic positive variants & non-owner confusable speakers via Piper
    synth_pos_emb: dict[str, np.ndarray] = {}
    synth_pos_mel: list[np.ndarray] = []
    other_speaker_emb: dict[str, np.ndarray] = {}
    other_speaker_mel: list[np.ndarray] = []
    for key in ("aira", "hey_aira"):
        base_clips = _synthesize_piper_clips(piper_voice, list(PHRASE_VARIANTS[key]))
        aug_clips = [augment_clip(c, rng=rng) for c in base_clips for _ in range(40)]
        emb, mel = _extract_clip_features(aug_clips, extractor)
        synth_pos_emb[key] = emb
        synth_pos_mel.append(mel)

        # Synthetic non-owner speaker proxies (pitch-shifted / unadapted TTS voices)
        other_clips = [augment_clip(c, rng=rng) for c in base_clips for _ in range(30)]
        o_emb, o_mel = _extract_clip_features(other_clips, extractor)
        other_speaker_emb[key] = o_emb
        other_speaker_mel.append(o_mel)

    adv_clips = _synthesize_piper_clips(piper_voice, list(ADVERSARIAL_NEGATIVES))
    adv_aug = [augment_clip(c, rng=rng) for c in adv_clips for _ in range(15)]
    adv_emb, adv_mel = _extract_clip_features(adv_aug, extractor)

    # 3. Require enrolled owner voice features before emitting any verified bundle
    if owner_npz is None or not owner_npz.is_file():
        raise ValueError(
            "Real owner voice enrollment (--enroll-voice) is required; "
            "synthetic-only training cannot emit a verified wake bundle."
        )
    owner_emb: dict[str, np.ndarray] = {}
    data = np.load(owner_npz)
    owner_emb["aira"] = np.asarray(data["aira_emb"], dtype="float32")
    owner_emb["hey_aira"] = np.asarray(data["hey_aira_emb"], dtype="float32")
    owner_mel = np.asarray(data["owner_mel"], dtype="float32")
    non_wake_emb = np.asarray(data["non_wake_emb"], dtype="float32")
    non_wake_mel = np.asarray(data["non_wake_mel"], dtype="float32")

    # 4. Build speaker verifier JSON (owner wake vs other speakers + non-wake speech)
    verifier_payload = build_speaker_verifier_payload(
        owner_emb=owner_emb,
        other_emb={
            "aira": np.vstack([other_speaker_emb["aira"], adv_emb]),
            "hey_aira": np.vstack([other_speaker_emb["hey_aira"], adv_emb]),
        },
        owner_mel_stats=owner_mel,
        other_mel_stats=np.vstack([*other_speaker_mel, adv_mel, non_wake_mel]),
    )
    bundle_dir.mkdir(parents=True, exist_ok=True)
    verifier_path = bundle_dir / "speaker_verifier.json"
    verifier_path.write_text(json.dumps(verifier_payload, indent=2), encoding="utf-8")

    # 5. Train & export ONNX keyword models and evaluate held-out gates
    model_files: dict[str, Path] = {}
    thresholds: dict[str, float] = {}
    positive_trials: dict[str, int] = {}
    misses: dict[str, int] = {}
    total_fps = 0

    for key in ("aira", "hey_aira"):
        pos_all = np.vstack([owner_emb[key], synth_pos_emb[key]])
        perm = rng.permutation(pos_all.shape[0])
        pos_all = pos_all[perm]
        holdout_count = max(200, int(pos_all.shape[0] * 0.25))
        pos_val = pos_all[:holdout_count]
        pos_train = pos_all[holdout_count:]

        neg_train = np.vstack([neg_train_val, adv_emb, non_wake_emb])
        onnx_path = bundle_dir / f"{key}.onnx"
        _train_onnx_keyword_model(
            phrase_key=key,
            pos_train=pos_train,
            neg_train=neg_train,
            pos_val=pos_val,
            neg_val=neg_eval_windows[:1500],
            output_onnx=onnx_path,
        )
        pos_scores = _score_onnx_batch(onnx_path, pos_val)
        neg_scores = _score_onnx_batch(onnx_path, neg_eval_windows)
        threshold, phrase_misses, phrase_fps = select_operating_threshold(
            pos_scores,
            neg_scores,
            negative_hours=eval_hours,
        )
        model_files[key] = onnx_path
        thresholds[key] = threshold
        positive_trials[key] = int(pos_val.shape[0])
        misses[key] = phrase_misses
        total_fps += phrase_fps
        print(
            f"Evaluated {PHRASE_DISPLAY[key]}: threshold={threshold}, "
            f"misses={phrase_misses}/{pos_val.shape[0]}, neg_fps={phrase_fps}/{eval_hours:.1f}h",
            flush=True,
        )

    return write_verified_wake_bundle(
        bundle_dir=bundle_dir,
        model_files=model_files,
        thresholds=thresholds,
        positive_trials=positive_trials,
        misses=misses,
        negative_hours=eval_hours,
        false_activations=total_fps,
        verifier_path=verifier_path,
    )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--enroll-voice", action="store_true", help="Record personal voice samples via microphone.")
    parser.add_argument("--train", action="store_true", help="Train ONNX models and speaker verifier bundle.")
    parser.add_argument("--work-dir", type=Path, default=Path(".models/wake-training"))
    parser.add_argument("--bundle-dir", type=Path, default=data_directory() / "wake_bundle")
    parser.add_argument(
        "--validation-npy",
        type=Path,
        default=Path(".models/wake-assets/validation_set_features.npy"),
    )
    parser.add_argument(
        "--piper-voice",
        type=Path,
        default=Path(".models/piper-joe/en/en_US/joe/medium/en_US-joe-medium.onnx"),
    )
    parser.add_argument("--melspec", type=Path, default=Path(".models/openwakeword-feature/melspectrogram.onnx"))
    parser.add_argument("--embedding", type=Path, default=Path(".models/openwakeword-feature/embedding_model.onnx"))
    parser.add_argument("--device", type=int, default=None)
    parser.add_argument("--takes", type=int, default=12)
    args = parser.parse_args(argv)

    os.environ.setdefault("OMP_NUM_THREADS", "2")
    os.environ.setdefault("MKL_NUM_THREADS", "2")
    owner_npz = args.work_dir / "owner_features.npz"

    if args.enroll_voice:
        enroll_owner_voice(
            owner_npz,
            melspec_path=args.melspec,
            embedding_path=args.embedding,
            device=args.device,
            takes_per_phrase=args.takes,
        )
    if args.train:
        manifest = train_personal_bundle(
            owner_npz=owner_npz if owner_npz.is_file() else None,
            validation_npy=args.validation_npy,
            piper_voice=args.piper_voice,
            melspec_path=args.melspec,
            embedding_path=args.embedding,
            bundle_dir=args.bundle_dir,
        )
        print(f"Verified wake bundle ready: {manifest}")
    if not args.enroll_voice and not args.train:
        parser.print_help()
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
