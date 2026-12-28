import hashlib
import importlib.util
import tempfile
import unittest
from pathlib import Path

if importlib.util.find_spec("numpy") is None:
    raise unittest.SkipTest("Optional voice/wake dependency 'numpy' is not installed.")

import numpy as np

from aira.voice.wakeword import SpeakerVerifier, load_wake_manifest

SPEC = importlib.util.spec_from_file_location(
    "aira_personal_wake_trainer",
    Path(__file__).parents[1] / "packaging" / "personal_wake_trainer.py",
)
trainer = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(trainer)


def test_augment_clip_produces_bounded_two_second_int16_audio():
    rng = np.random.default_rng(7)
    base = (np.sin(np.linspace(0, 80 * np.pi, 16_000)) * 12_000).astype(np.int16)
    noise = (rng.normal(0, 300, size=32_000)).astype(np.int16)
    out = trainer.augment_clip(base, rng=rng, noise_clips=[noise])
    assert out.shape == (32_000,)
    assert out.dtype == np.int16
    assert np.any(out != 0)


def test_select_operating_threshold_enforces_miss_and_fp_gates():
    neg = np.array([0.10] * 1000 + [0.55] * 4)  # 4 FP over 6.0 hours = 0.67/hr (>= 0.5 below 0.56)
    pos_good = np.array([0.92] * 196 + [0.82] * 4)
    threshold, misses, fps = trainer.select_operating_threshold(pos_good, neg, negative_hours=6.0)
    assert 0.55 < threshold <= 0.9
    assert misses == 0
    assert fps == 0

    # Must fail closed when miss rate >= 5% everywhere
    bad_pos = np.array([0.10] * 20 + [0.90] * 180)
    try:
        trainer.select_operating_threshold(bad_pos, neg, negative_hours=6.0)
    except RuntimeError as exc:
        assert "gate" in str(exc).casefold()
    else:
        raise AssertionError("Expected RuntimeError when miss gate cannot pass")


def test_build_speaker_verifier_and_write_manifest_passes_load_wake_manifest():
    rng = np.random.default_rng(42)
    owner_emb = {
        "aira": rng.normal(2.0, 0.2, size=(40, 16, 96)).astype(np.float32),
        "hey_aira": rng.normal(2.5, 0.2, size=(40, 16, 96)).astype(np.float32),
    }
    other_emb = {
        "aira": rng.normal(-2.0, 0.2, size=(40, 16, 96)).astype(np.float32),
        "hey_aira": rng.normal(-2.5, 0.2, size=(40, 16, 96)).astype(np.float32),
    }
    owner_mel = np.abs(rng.normal(1.0, 0.05, size=(40, 64))).astype(np.float32)
    other_mel = np.hstack([
        np.full((40, 32), 0.1, dtype=np.float32),
        np.full((40, 32), 2.0, dtype=np.float32),
    ])

    verifier_payload = trainer.build_speaker_verifier_payload(
        owner_emb,
        other_emb,
        owner_mel,
        other_mel,
    )
    with tempfile.TemporaryDirectory() as folder:
        bundle_dir = Path(folder)
        for key in ("aira", "hey_aira"):
            (bundle_dir / f"{key}.onnx").write_bytes(f"dummy-{key}".encode())
        verifier_file = bundle_dir / "speaker_verifier.json"
        verifier_file.write_text(trainer.json.dumps(verifier_payload), encoding="utf-8")

        verifier = SpeakerVerifier.from_file(verifier_file)
        owner_m, owner_s = owner_mel[0, :32], owner_mel[0, 32:]
        other_m, other_s = other_mel[0, :32], other_mel[0, 32:]
        assert verifier.verify("aira", owner_emb["aira"][0], np.vstack([owner_m - owner_s, owner_m + owner_s]))
        assert not verifier.verify("aira", other_emb["aira"][0], np.vstack([other_m - other_s, other_m + other_s]))

        manifest_path = trainer.write_verified_wake_bundle(
            bundle_dir=bundle_dir,
            model_files={"aira": bundle_dir / "aira.onnx", "hey_aira": bundle_dir / "hey_aira.onnx"},
            thresholds={"aira": 0.65, "hey_aira": 0.65},
            positive_trials={"aira": 200, "hey_aira": 200},
            misses={"aira": 1, "hey_aira": 2},
            negative_hours=6.5,
            false_activations=1,
            verifier_path=verifier_file,
        )
        loaded = load_wake_manifest(manifest_path)
        assert loaded["speaker_verifier"] == verifier_file.resolve()
        assert hashlib.sha256(verifier_file.read_bytes()).hexdigest()
