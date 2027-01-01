#!/usr/bin/env python3
"""Podaje JSON z telefonu prawdziwemu load_metadata() z ACE-Step 1.5 (bez gradio i modeli)."""
import importlib.util, json, sys, types
from pathlib import Path

repo, preset = Path(sys.argv[1]), sys.argv[2]
calls = []
def module(name, **attrs):
    m = types.ModuleType(name); m.__dict__.update(attrs); m.__path__ = []; sys.modules[name] = m
pkg = "acestep.ui.gradio.events.generation"
for n in ("acestep", "acestep.ui", "acestep.ui.gradio", "acestep.ui.gradio.events", pkg): module(n)
module("gradio", Warning=lambda m: calls.append(m), Info=lambda m: None, update=lambda **k: k)
module("acestep.ui.gradio.i18n", t=lambda key, **k: f"{key} {k}")
module("acestep.gpu_config", get_global_gpu_config=lambda: types.SimpleNamespace(max_batch_size_with_lm=8, max_batch_size_without_lm=8))
module("acestep.inference", understand_music=None)
module(pkg + ".validation", clamp_duration_to_gpu_limit=lambda d, h: d)
spec = importlib.util.spec_from_file_location(pkg + ".metadata_loading", repo / "acestep/ui/gradio/events/generation/metadata_loading.py")
m = importlib.util.module_from_spec(spec); spec.loader.exec_module(m)

out = m.load_metadata(preset, types.SimpleNamespace(llm_initialized=True))
src = json.loads(Path(preset).read_text(encoding="utf-8"))
assert not calls, calls
assert out[-1] is True, "load_metadata odrzuciło plik"
expected = [src[k] for k in ("task_type", "caption", "lyrics", "vocal_language", "bpm", "keyscale", "timesignature", "duration", "batch_size", "inference_steps", "guidance_scale", "seed")]
assert list(out[:12]) == expected, (out[:12], expected)
assert src["audio_codes"] in out and out.count(False) >= 1
print("OK: wersja komputerowa wczytała plik z telefonu:", out[:12])
