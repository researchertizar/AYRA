import importlib.util
from pathlib import Path

SPEC = importlib.util.spec_from_file_location(
    "aira_wake_training", Path(__file__).parents[1] / "packaging" / "wake_training.py")
wake_training = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(wake_training)


def test_wake_training_builds_distinct_english_phrase_configs(tmp_path):
    template = {
        "_source_dir": str(tmp_path),
        "target_phrase": ["replace me"],
        "piper_sample_generator_path": "piper-generator",
        "rir_paths": ["rirs"],
        "background_paths": ["background"],
        "false_positive_validation_data_path": "negative.npy",
        "feature_data_files": {"noise": "noise.npy"},
        "n_samples": 10_000,
    }

    ayra = wake_training.make_phrase_config(template, "aira", "AYRA", tmp_path / "work", 20_000)
    hey_ayra = wake_training.make_phrase_config(template, "hey_aira", "Hey AYRA", tmp_path / "work", 25_000)

    assert ayra["target_phrase"] == ["AYRA"]
    assert ayra["n_samples"] == 20_000
    assert ayra["n_samples_val"] == 2_000
    assert hey_ayra["target_phrase"] == ["Hey AYRA"]
    assert hey_ayra["n_samples"] == 25_000
    assert template["target_phrase"] == ["replace me"]
    assert "_source_dir" not in ayra


def test_wake_training_rejects_missing_validation_assets(tmp_path):
    template = {
        "piper_sample_generator_path": str(tmp_path / "missing-generator"),
        "rir_paths": [str(tmp_path / "rirs")],
        "background_paths": [str(tmp_path / "background")],
        "false_positive_validation_data_path": str(tmp_path / "missing.npy"),
        "feature_data_files": {"noise": str(tmp_path / "missing-noise.npy")},
    }
    try:
        wake_training.validate_template(template)
    except FileNotFoundError as exc:
        assert "Piper sample generator" in str(exc)
    else:
        raise AssertionError("incomplete offline training inputs must fail before training")
