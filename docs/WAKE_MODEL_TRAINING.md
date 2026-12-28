# AYRA wake model training (optional, one time)

The application ships the openWakeWord inference engine and its feature models, but it does not ship phrase models. Keep training software, data, and raw clips outside the application install. Training is a manual, local process; it is not run on AIRA startup.

## Requirements before starting

- Windows, Python in a separate training environment, and the openWakeWord **v0.6.0** source checkout. The wrapper rejects any other Git tag.
- The upstream custom-training dependencies, including CPU PyTorch, PyYAML, SciPy, scikit-learn, torchmetrics, torchinfo, and the upstream Piper sample generator. Keep these out of AIRA's runtime environment.
- A local English Piper sample-generation voice, room impulse response audio, representative background clips, an offline negative feature set, and false-positive validation features. The config template must reference local files only. Download and verify these assets before disconnecting networking.
- At least 8 GiB free disk (the wrapper checks the selected work volume), and AC power. Twenty thousand training positives per phrase is the enforced minimum; generation and feature preparation can take many hours and use several gigabytes.
- Keep consenting personal microphone recordings in a separate, local-only folder. Do not mix held-out evaluation samples into training. Delete raw recordings and temporary generated WAV files after evaluation; retain only ONNX weights, checksums, thresholds, and aggregate metrics.

The upstream guide recommends at least 20,000 synthetic positives per phrase, often substantially more, and provides a custom phrase training pipeline. See [the v0.6.0 custom model config](https://github.com/dscripka/openWakeWord/blob/v0.6.0/examples/custom_model.yml) and [synthetic data guidance](https://github.com/dscripka/openWakeWord/blob/v0.6.0/docs/synthetic_data_generation.md). openWakeWord's upstream training script also produces TFLite after ONNX export, so the isolated training environment needs its documented conversion dependencies; none are needed by the AIRA runtime.

## Run

Prepare an upstream custom model YAML from the v0.6.0 example. Point every RIR, background, generator, negative feature and false-positive validation input to files already on the laptop. Then use a dedicated environment, for example:

```powershell
py -3.12 -m venv .venv-wake-training
.venv-wake-training\Scripts\python.exe -m pip install -r path\to\your\pinned-training-requirements.txt
.venv-wake-training\Scripts\python.exe packaging\wake_training.py `
  --upstream-root path\to\openWakeWord-v0.6.0 `
  --config-template path\to\local-custom-model.yml `
  --work-dir .models\wake-training `
  --dry-run
```

Review both generated phrase configs, their resolved input paths, and free disk. Once everything is ready, disconnect networking, plug in the laptop, then run the same command without `--dry-run`. It asks for an explicit offline/AC confirmation and runs generation, augmentation, and training sequentially at below-normal process priority with CPU thread caps. It trains “AYRA” and “Hey AYRA” independently. The utility does not create a trusted wake manifest or claim success from synthetic validation alone.

After training, run the separate target-laptop evaluation: at least 200 held-out positive attempts per phrase within about 1 metre and six hours of representative negative audio. Tune each threshold from measured results. A bundle is accepted by AIRA only when the checksum, under-5% miss gate, under-0.5 false activations/hour gate, and raw-recording cleanup declaration are all present. Keep the model files and manifest outside the installer.

## Current status

The wrapper and preflight tests are in source. Training has **not** been run: this checkout does not yet include the isolated training environment, complete local audio/feature assets, two custom phrase models, or on-device held-out recordings. Wake standby therefore remains unavailable until the process above is completed and its evidence passes. Do not check the wake release gate before that happens.
