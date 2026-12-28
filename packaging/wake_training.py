"""Offline, low-priority wrapper for the separately installed openWakeWord trainer."""
from __future__ import annotations

import argparse
import ctypes
import os
import shutil
import subprocess
import sys
from pathlib import Path
from typing import Any

PHRASES = {"aira": "AYRA", "hey_aira": "Hey AYRA"}
MIN_SAMPLES = 20_000


def _resolve_config_paths(config: dict[str, Any], config_dir: Path) -> dict[str, Any]:
    for key in ("piper_sample_generator_path", "false_positive_validation_data_path"):
        if key in config:
            config[key] = str((config_dir / config[key]).resolve())
    for key in ("rir_paths", "background_paths"):
        config[key] = [str((config_dir / item).resolve()) for item in config.get(key, [])]
    config["feature_data_files"] = {
        name: str((config_dir / path).resolve())
        for name, path in config.get("feature_data_files", {}).items()
    }
    return config


def make_phrase_config(template: dict[str, Any], phrase_id: str, phrase: str,
                       work_dir: Path, samples: int) -> dict[str, Any]:
    """Return a standalone config without mutating the caller's parsed template."""
    import copy

    config = _resolve_config_paths(copy.deepcopy(template), Path(template["_source_dir"]))
    config.pop("_source_dir", None)
    config["model_name"] = phrase_id
    config["target_phrase"] = [phrase]
    config["n_samples"] = samples
    config["n_samples_val"] = max(2_000, samples // 10)
    config["output_dir"] = str((work_dir / "generated").resolve())
    config["steps"] = int(config.get("steps", 50_000))
    return config


def validate_template(config: dict[str, Any]) -> None:
    required = ("piper_sample_generator_path", "rir_paths", "background_paths",
                "false_positive_validation_data_path", "feature_data_files")
    missing = [key for key in required if not config.get(key)]
    if missing:
        raise ValueError("Training template is missing required inputs: " + ", ".join(missing))
    generator = Path(config["piper_sample_generator_path"])
    if not (generator / "generate_samples.py").is_file():
        raise FileNotFoundError(f"Piper sample generator is not prepared: {generator}")
    for key in ("rir_paths", "background_paths"):
        for directory in config[key]:
            path = Path(directory)
            if not path.is_dir() or not any(item.is_file() for item in path.iterdir()):
                raise FileNotFoundError(f"Training audio folder is missing or empty: {path}")
    validation = Path(config["false_positive_validation_data_path"])
    if not validation.is_file():
        raise FileNotFoundError(f"False-positive validation feature set is missing: {validation}")
    for name, filename in config["feature_data_files"].items():
        if not Path(filename).is_file():
            raise FileNotFoundError(f"Negative feature set {name!r} is missing: {filename}")


def require_ac_power() -> None:
    if os.name != "nt":
        raise RuntimeError("Wake model training is supported only on the target Windows laptop.")

    class PowerStatus(ctypes.Structure):
        _fields_ = [("ACLineStatus", ctypes.c_ubyte), ("BatteryFlag", ctypes.c_ubyte),
                    ("BatteryLifePercent", ctypes.c_ubyte), ("SystemStatusFlag", ctypes.c_ubyte),
                    ("BatteryLifeTime", ctypes.c_ulong), ("BatteryFullLifeTime", ctypes.c_ulong)]

    status = PowerStatus()
    if not ctypes.windll.kernel32.GetSystemPowerStatus(ctypes.byref(status)) or status.ACLineStatus != 1:
        raise RuntimeError("Connect the laptop to AC power before starting the one-time training job.")


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--upstream-root", type=Path, required=True,
                        help="Pinned openWakeWord source checkout (v0.6.0) containing openwakeword/train.py")
    parser.add_argument("--config-template", type=Path, required=True,
                        help="Prepared upstream custom_model.yml with local RIR/background/features paths")
    parser.add_argument("--work-dir", type=Path, default=Path(".models/wake-training"))
    parser.add_argument("--samples", type=int, default=MIN_SAMPLES,
                        help="Synthetic positives per phrase; minimum is 20,000")
    parser.add_argument("--minimum-free-gb", type=float, default=8.0)
    parser.add_argument("--dry-run", action="store_true", help="Validate inputs and write phrase configs only")
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    if args.samples < MIN_SAMPLES:
        raise SystemExit(f"--samples must be at least {MIN_SAMPLES} per phrase.")
    upstream = args.upstream_root.resolve(strict=True)
    train_script = upstream / "openwakeword" / "train.py"
    if not train_script.is_file():
        raise SystemExit(f"Pinned openWakeWord trainer not found: {train_script}")
    try:
        revision = subprocess.run(
            ["git", "-C", str(upstream), "describe", "--tags", "--exact-match", "HEAD"],
            capture_output=True, text=True, check=True,
        ).stdout.strip()
    except (OSError, subprocess.CalledProcessError) as exc:
        raise SystemExit("Training source must be a Git checkout at the exact openWakeWord v0.6.0 tag.") from exc
    if revision != "v0.6.0":
        raise SystemExit(f"Expected openWakeWord v0.6.0, found {revision or 'an untagged revision'}.")
    template_path = args.config_template.resolve(strict=True)
    try:
        import yaml
    except ImportError as exc:
        raise SystemExit("Install the isolated wake-training requirements (PyYAML and upstream training dependencies).") from exc
    template = yaml.safe_load(template_path.read_text(encoding="utf-8"))
    if not isinstance(template, dict):
        raise SystemExit("Training template must be a YAML mapping.")
    template["_source_dir"] = str(template_path.parent)
    template = _resolve_config_paths(template, template_path.parent)
    template["_source_dir"] = str(template_path.parent)
    validate_template(template)
    work_dir = args.work_dir.resolve()
    work_dir.mkdir(parents=True, exist_ok=True)
    free_gb = shutil.disk_usage(work_dir).free / (1024 ** 3)
    if free_gb < args.minimum_free_gb:
        raise SystemExit(f"Only {free_gb:.1f} GiB free; need at least {args.minimum_free_gb:.1f} GiB. No training started.")

    configs: list[Path] = []
    for phrase_id, display in PHRASES.items():
        config = make_phrase_config(template, phrase_id, display, work_dir, args.samples)
        config_path = work_dir / f"{phrase_id}.yml"
        config_path.write_text(yaml.safe_dump(config, sort_keys=False), encoding="utf-8")
        configs.append(config_path)
        print(f"Prepared {display}: {args.samples:,} synthetic training examples; output {config['output_dir']}")
    if args.dry_run:
        print("Preflight complete. No samples were recorded and no training was run.")
        return 0

    require_ac_power()
    confirmation = input("Disconnect networking, remain on AC power, then type OFFLINE AND PLUGGED IN: ")
    if confirmation != "OFFLINE AND PLUGGED IN":
        raise SystemExit("Training cancelled; no samples or model files were changed.")
    environment = os.environ.copy()
    environment.update({"CUDA_VISIBLE_DEVICES": "", "OMP_NUM_THREADS": "2",
                        "MKL_NUM_THREADS": "2", "OPENBLAS_NUM_THREADS": "2"})
    priority = getattr(subprocess, "BELOW_NORMAL_PRIORITY_CLASS", 0)
    stages = (("--generate_clips",), ("--augment_clips", "--overwrite"), ("--train_model",))
    for config_path in configs:
        for stage in stages:
            command = [sys.executable, str(train_script), "--training_config", str(config_path), *stage]
            print("Running local training stage:", " ".join(command[-3:]), flush=True)
            result = subprocess.run(command, cwd=upstream, env=environment, creationflags=priority, check=False)
            if result.returncode:
                raise SystemExit(f"Training stopped with exit code {result.returncode}; outputs are retained for diagnosis.")
    print("Training runs finished. Models are experimental until held-out microphone evaluation passes; no manifest was created.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
