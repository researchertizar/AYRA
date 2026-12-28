import importlib.util
import json
import tempfile
from pathlib import Path

SPEC = importlib.util.spec_from_file_location(
    "aira_eval_local_commands",
    Path(__file__).parents[1] / "packaging" / "eval_local_commands.py",
)
eval_mod = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(eval_mod)


def test_default_corpus_meets_size_and_coverage():
    assert len(eval_mod.DEFAULT_CASES) >= 50
    categories = {case["category"] for case in eval_mod.DEFAULT_CASES}
    assert {"deterministic", "filesystem", "documents", "windows", "llm_plan", "llm_chat", "security"} <= categories


def test_evaluate_corpus_passes_with_mock_llm_and_computes_metrics():
    class _MockPlanner:
        def complete(self, payload):
            content = payload.get("content", "")
            low = content.casefold()
            if "current user request:" in low:
                req = low.split("current user request:", 1)[1]
                if "biology" in req:
                    return json.dumps({"tool": "filesystem.search", "arguments": {"query": "biology"}, "reply": ""})
                return json.dumps({"tool": None, "arguments": {}, "reply": "I can help with local files and apps."})
            target = low.rsplit("user:", 1)[-1]
            if "photosynthesis" in target:
                return json.dumps({"reply": "Photosynthesis converts light energy into glucose in plants."})
            if "what is aira" in target:
                return json.dumps({"reply": "AIRA is a local-first Windows desktop personal assistant."})
            if "study notes" in target:
                return json.dumps({"reply": "Group notes by topic folder and review them weekly."})
            if "privacy" in target:
                return json.dumps({"reply": "Local-first storage keeps your data on your device without cloud uploads."})
            if "gguf" in target:
                return json.dumps({"reply": "A GGUF file stores quantized language model weights for llama.cpp."})
            return json.dumps({"reply": "Use YYYY-MM-DD date folders for daily files."})

    with tempfile.TemporaryDirectory() as folder:
        report = eval_mod.run_offline_evaluation(Path(folder), local_provider=_MockPlanner())

    assert report["total"] >= 50
    assert report["accuracy"] >= 0.90
    assert report["passed_gate"] is True
    assert report["deterministic_p95_ms"] >= 0.0
