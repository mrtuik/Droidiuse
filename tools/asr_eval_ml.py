#!/usr/bin/env python3
"""Pick on-device speech-to-text models for Droid's 14 other languages (sherpa-onnx 2.0.2, offline, greedy search,
int8 where the release has it), on public data only. A sibling of Droid's tools/asr_eval.py (the English suite).

Per language: a fixed random subset of the FLEURS test split (300 recordings of at most 30 s, seed 0), and the same
subset with 10 dB babble from three other FLEURS recordings of that language (outside the subset, other sentences;
FLEURS has no speaker labels, so "other speakers" can't be guaranteed). Scored after Whisper's BasicTextNormalizer:
WER for space-delimited languages (Hindi with preserve_marks=True, since the plain normalizer turns Devanagari vowel
signs and viramas into spaces), CER without spaces for Chinese (Traditional characters mapped to Simplified first),
Japanese and Korean. Brackets are turned into spaces before normalizing (`--drop-brackets` keeps Whisper's removal of
bracketed words), because FLEURS speakers read the words in brackets aloud.

Speed: load time (cold and warm), real-time factor and RSS with 4 threads pinned to four P-cores, one model per fresh
process, each followed by Parakeet Unified EN on the same clips (the FLEURS recordings closest to 4.4 s), so the
Pixel 6a figure can be estimated by ratio.

Layout, inside ~/.cache/droid-asr-eval (sharing tools/asr_eval.py's venv; Unified EN is read from its models/):
    multilingual/models/<package>/        sherpa-onnx release packages, each extracted into its own directory
    multilingual/data/fleurs/<config>/    FLEURS test.tsv and audio/; data/<lang>.<cond>.json manifests; data/noisy/
    multilingual/results/                 <model>.<lang>.<cond>.json per run, speed/<model>.json

    (cd ~/.cache/droid-asr-eval && VIRTUAL_ENV=$PWD/venv uv pip install opencc)   # on top of asr_eval's venv
    PY="$HOME/.cache/droid-asr-eval/venv/bin/python -I"
    $PY tools/asr_eval_ml.py prepare --models v3 qwen3 whisper-small dolphin-small sensevoice
    $PY tools/asr_eval_ml.py all --jobs 20 --threads 1   # every model x its languages x {clean, noisy}
    $PY tools/asr_eval_ml.py speed                       # on an idle machine (onnxruntime spins)
    $PY tools/asr_eval_ml.py report > tables.md

Use one thread per job for `all` unless the machine is idle: onnxruntime's worker threads spin-wait, so 2-thread jobs
on an oversubscribed CPU ran at a fifth of their speed. `decode` skips a run whose .running lock exists, so runs can
be split across machines (copy results/*.json back). The 2026-11-29 runs left out, to save time: Whisper small's
babble runs for the nine European languages, Whisper small Hindi beyond the first 60 clips (`--limit 60`), and
Qwen3-ASR's babble runs for ko/hi/id beyond the first 150 (`--limit 150`); `report` marks shortened runs.
"""
import argparse
import functools
import json
import os
import random
import re
import subprocess
import sys
import tarfile
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))  # (-I leaves it out)
from asr_eval import evict, extract, fetch  # noqa: E402  the English suite's

ROOT = Path(os.environ.get("ASR_EVAL_DIR", "~/.cache/droid-asr-eval")).expanduser()
ML = ROOT / "multilingual"
MODELS_DIR, DATA, RESULTS = ML / "models", ML / "data", ML / "results"
RELEASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/"
FLEURS = "https://huggingface.co/datasets/google/fleurs/resolve/main/data/"
N_UTTS, SEED, SNR_DB, BABBLE_TALKERS, MAX_DUR = 300, 0, 10.0, 3, 30.0
SPEED_CLIPS, PIXEL_REF = 10, 4.4  # clips per language for speed; Unified EN on the Pixel: 1.3 s for 4.4 s

# code -> (FLEURS config, Qwen3-ASR language name, metric)
LANGS = {
    "es": ("es_419", "Spanish", "wer"), "fr": ("fr_fr", "French", "wer"), "de": ("de_de", "German", "wer"),
    "pt": ("pt_br", "Portuguese", "wer"), "it": ("it_it", "Italian", "wer"), "ru": ("ru_ru", "Russian", "wer"),
    "uk": ("uk_ua", None, "wer"), "pl": ("pl_pl", "Polish", "wer"), "nl": ("nl_nl", "Dutch", "wer"),
    "zh": ("cmn_hans_cn", "Chinese", "cer"), "ja": ("ja_jp", "Japanese", "cer"), "ko": ("ko_kr", "Korean", "cer"),
    "hi": ("hi_in", "Hindi", "wer"), "id": ("id_id", "Indonesian", "wer"),
}
EU9 = ["es", "fr", "de", "pt", "it", "ru", "uk", "pl", "nl"]
ASIA5 = ["zh", "ja", "ko", "hi", "id"]
ALL = EU9 + ASIA5

MODELS = {}


def model(name, pkg, kind, langs, **kw):
    MODELS[name] = dict(pkg=pkg, kind=kind, langs=langs, **kw)


# The plausible candidates (the owner's brief: one model per phone, as few models as possible)
model("v3", "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8", "nemo_transducer", EU9)
model("qwen3", "sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25", "qwen3", [l for l in ALL if LANGS[l][1]])  # not uk
model("whisper-small", "sherpa-onnx-whisper-small", "whisper", ALL, size="small")
model("dolphin-small", "sherpa-onnx-dolphin-small-ctc-multi-lang-int8-2025-04-02", "dolphin", ASIA5)
# added after Qwen3 transcribed the babble talkers too: the zh/ja/ko specialist, for a second Asian model
# (the 2025-09-09 package is a Cantonese fine-tune, WSYue-ASR, that writes Japanese and Korean as Chinese)
model("sensevoice", "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17", "sense_voice", ["zh", "ja", "ko"])
# added for a lighter Hindi/Indonesian model than Qwen3: Meta's 1600-language CTC (no punctuation or casing). It was
# 6 points worse in both (hi 28.2% / id 22.3% WER against 21.9 / 16.3), and in zh/ja/ko far behind SenseVoice
model("omni300", "sherpa-onnx-omnilingual-asr-1600-languages-300M-ctc-v2-int8-2026-02-05", "omnilingual", ASIA5)
# English reference for speed ratios (Droid's model), from the English suite's models directory
UNIFIED = ROOT / "models" / "sherpa-onnx-nemo-parakeet-unified-en-0.6b-int8-non-streaming"


def ensure_dirs():
    for d in (MODELS_DIR, DATA, RESULTS, RESULTS / "speed"):
        d.mkdir(parents=True, exist_ok=True)


# ---------------------------------------------------------------------------------------------- models

def prepare_models(names):
    for name in names:
        pkg = MODELS[name]["pkg"]
        if not (MODELS_DIR / pkg).exists():
            extract(fetch(RELEASE + pkg + ".tar.bz2", MODELS_DIR / f"{pkg}.tar.bz2"), MODELS_DIR / pkg)


def find(d, *patterns):
    """First file under d matching one of the patterns, in order (int8 patterns go first)."""
    for p in patterns:
        hits = sorted(h for h in Path(d).rglob(p) if "test_wavs" not in h.parts)
        if hits:
            return str(hits[0])
    raise FileNotFoundError(f"{d}: {patterns}")


def model_files(name):
    """The files a recognizer loads: what a phone downloads (sizes, page-cache eviction)."""
    if name == "unified":
        d, kind = UNIFIED, "nemo_transducer"
    else:
        d, kind = MODELS_DIR / MODELS[name]["pkg"], MODELS[name]["kind"]
    pats = {"nemo_transducer": ["encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"],
            "whisper": ["*-encoder.int8.onnx", "*-decoder.int8.onnx", "*-tokens.txt"],
            "qwen3": ["conv_frontend.onnx", "encoder.int8.onnx", "decoder.int8.onnx", "merges.txt", "vocab.json",
                      "tokenizer_config.json"],
            "dolphin": ["model.int8.onnx", "tokens.txt"], "sense_voice": ["model.int8.onnx", "tokens.txt"],
            "omnilingual": ["model.int8.onnx", "tokens.txt"]}[kind]
    return [find(d, p) for p in pats]


def recognizer(name, lang, threads, long_output=True):
    import sherpa_onnx as so
    R = so.OfflineRecognizer
    if name == "unified":
        d = UNIFIED
        return R.from_transducer(encoder=find(d, "encoder.int8.onnx"), decoder=find(d, "decoder.int8.onnx"),
                                 joiner=find(d, "joiner.int8.onnx"), tokens=find(d, "tokens.txt"),
                                 num_threads=threads, model_type="nemo_transducer")
    m = MODELS[name]
    d, kind = MODELS_DIR / m["pkg"], m["kind"]
    tok = lambda: find(d, "tokens.txt")
    if kind == "nemo_transducer":
        return R.from_transducer(encoder=find(d, "encoder.int8.onnx"), decoder=find(d, "decoder.int8.onnx"),
                                 joiner=find(d, "joiner.int8.onnx"), tokens=tok(), num_threads=threads,
                                 model_type=kind)
    if kind == "whisper":
        s = m["size"]
        return R.from_whisper(encoder=find(d, f"{s}-encoder.int8.onnx"), decoder=find(d, f"{s}-decoder.int8.onnx"),
                              tokens=find(d, f"{s}-tokens.txt"), language="zh" if lang == "zh" else lang,
                              task="transcribe", num_threads=threads)
    if kind == "qwen3":
        kw = dict(max_total_len=1024, max_new_tokens=512) if long_output else {}
        return R.from_qwen3_asr(conv_frontend=find(d, "conv_frontend.onnx"), encoder=find(d, "encoder.int8.onnx"),
                                decoder=find(d, "decoder.int8.onnx"),
                                tokenizer=str(Path(find(d, "vocab.json")).parent), num_threads=threads, **kw)
    if kind == "dolphin":
        return R.from_dolphin_ctc(model=find(d, "model.int8.onnx"), tokens=tok(), num_threads=threads)
    if kind == "omnilingual":
        return R.from_omnilingual_asr_ctc(model=find(d, "model.int8.onnx"), tokens=tok(), num_threads=threads)
    if kind == "sense_voice":
        return R.from_sense_voice(model=find(d, "model.int8.onnx"), tokens=tok(), num_threads=threads,
                                  language=lang, use_itn=True)
    raise ValueError(kind)


def stream(rec, name, lang):
    s = rec.create_stream()
    if name in MODELS and MODELS[name]["kind"] == "qwen3":
        s.set_option("language", LANGS[lang][1])  # "language <Name><asr_text>" prompt, as Qwen3-ASR's own API
    if name in MODELS and MODELS[name]["kind"] == "whisper":
        # sherpa-onnx 2.0.2 stops Whisper at 6 tokens per second of audio by default, which truncates Hindi, Korean
        # and others (Whisper spends several byte tokens per character there); 30 still stops a repetition loop
        s.set_option("max_tokens_per_second", "30")
    return s


# ------------------------------------------------------------------------------------------------ data

def fleurs_rows(lang):
    """All FLEURS test recordings of a language: id (file stem), sentence id, raw transcription, duration."""
    cfg = LANGS[lang][0]
    rows = []
    for line in (DATA / "fleurs" / cfg / "test.tsv").read_text(encoding="utf-8").splitlines():
        f = line.split("\t")
        rows.append({"id": Path(f[1]).stem, "sid": f[0], "ref": f[2], "dur": int(f[5]) / 16000,
                     "wav": f"fleurs/{cfg}/audio/test/{f[1]}"})
    return rows


def prepare_data(langs):
    import numpy as np
    import soundfile as sf
    for lang in langs:
        cfg = LANGS[lang][0]
        base = DATA / "fleurs" / cfg
        fetch(f"{FLEURS}{cfg}/test.tsv", base / "test.tsv")
        if not (base / "audio").exists():
            extract(fetch(f"{FLEURS}{cfg}/audio/test.tar.gz", base / "test.tar.gz"), base / "audio")
        rows = [r for r in fleurs_rows(lang) if (DATA / r["wav"]).exists()]
        usable = sorted((r for r in rows if r["dur"] <= MAX_DUR), key=lambda r: r["id"])
        clean = random.Random(SEED).sample(usable, N_UTTS)
        chosen = {r["id"] for r in clean}
        pool = sorted((r for r in rows if r["id"] not in chosen), key=lambda r: r["id"])
        rng = np.random.default_rng(SEED)
        out_dir = DATA / "noisy" / lang
        out_dir.mkdir(parents=True, exist_ok=True)
        noisy = []
        for u in clean:
            out = out_dir / f"{u['id']}.flac"
            if not out.exists():
                speech, sr = sf.read(DATA / u["wav"], dtype="float32")
                assert sr == 16000, sr
                picks = []
                for i in rng.permutation(len(pool)):
                    v = pool[i]
                    if v["sid"] != u["sid"] and v["sid"] not in {p["sid"] for p in picks}:
                        picks.append(v)
                    if len(picks) == BABBLE_TALKERS:
                        break
                babble = np.zeros_like(speech)
                for v in picks:
                    x, _ = sf.read(DATA / v["wav"], dtype="float32")
                    x = np.tile(x, len(speech) // len(x) + 2)
                    start = rng.integers(0, len(x) - len(speech))
                    x = x[start:start + len(speech)]
                    babble += x / (np.sqrt(np.mean(x ** 2)) + 1e-9)
                p_s, p_b = np.mean(speech ** 2), np.mean(babble ** 2)
                mix = speech + babble * np.sqrt(p_s / p_b / 10 ** (SNR_DB / 10))
                mix *= min(1.0, 0.99 / np.max(np.abs(mix)))
                sf.write(out, mix, sr, subtype="PCM_16")
            noisy.append(dict(u, wav=str(out.relative_to(DATA))))
        (DATA / f"{lang}.clean.json").write_text(json.dumps(clean, indent=0, ensure_ascii=False))
        (DATA / f"{lang}.noisy.json").write_text(json.dumps(noisy, indent=0, ensure_ascii=False))
        print(lang, len(clean), "utterances,", round(sum(u["dur"] for u in clean) / 60, 1), "min", flush=True)


# ---------------------------------------------------------------------------------------------- decode

def tag(a):
    return f"{a.model}.{a.lang}.{a.cond}" + (f".n{a.limit}" if a.limit else "")


def decode(a):
    out = RESULTS / f"{tag(a)}.json"
    utts = json.loads((DATA / f"{a.lang}.{a.cond}.json").read_text())[: a.limit or None]
    if out.exists() and not a.force:
        return out
    lock = out.with_suffix(".running")
    if lock.exists() and not a.force:  # another runner (or machine) has it
        return out
    lock.touch()
    try:
        return _decode(a, out, utts)
    finally:
        lock.unlink(missing_ok=True)


def _decode(a, out, utts):
    import sherpa_onnx
    import soundfile as sf
    t0 = time.perf_counter()
    rec = recognizer(a.model, a.lang, a.threads)
    load = time.perf_counter() - t0
    rows = []
    for u in utts:
        x, sr = sf.read(DATA / u["wav"], dtype="float32")
        s = stream(rec, a.model, a.lang)
        s.accept_waveform(sr, x)
        t = time.perf_counter()
        try:
            rec.decode_stream(s)
            hyp = s.result.text
        except Exception as e:  # keep going; an empty hypothesis counts as all deletions
            hyp = ""
            print(f"{tag(a)} {u['id']}: {e}", file=sys.stderr, flush=True)
        rows.append({"id": u["id"], "hyp": hyp, "secs": round(time.perf_counter() - t, 4), "dur": len(x) / sr})
    audio_s, decode_s = sum(r["dur"] for r in rows), sum(r["secs"] for r in rows)
    res = {"config": vars(a) | {"tag": tag(a), "sherpa_onnx": sherpa_onnx.__version__}, "load_s": load,
           "audio_s": audio_s, "decode_s": decode_s, "rtf": decode_s / audio_s, "utts": rows}
    res.update(score(a.lang, a.cond, rows))
    out.write_text(json.dumps(res, indent=1, ensure_ascii=False))
    print(f"{tag(a)}: {LANGS[a.lang][2].upper()} {res['err']:.2f} RTF {res['rtf']:.3f}", flush=True)
    return out


# ----------------------------------------------------------------------------------------------- score

@functools.lru_cache
def normalizer(lang):
    from whisper_normalizer.basic import BasicTextNormalizer
    return BasicTextNormalizer(preserve_marks=(lang == "hi"))


@functools.lru_cache
def t2s():
    import opencc
    return opencc.OpenCC("t2s")


QWEN_EOT = "<|endoftext|>"


def units(lang, text, drop_brackets=False, cut_eot=False):
    """Words (or characters for zh/ja/ko) after Whisper's BasicTextNormalizer."""
    if cut_eot:  # what sherpa-onnx after PR #4295 returns: decoding stops at <|endoftext|>
        text = text.split(QWEN_EOT)[0]
    if lang == "zh":
        text = t2s().convert(text)
    if not drop_brackets:  # FLEURS speakers read bracketed words; keep them on both sides
        text = re.sub(r"[()\[\]（）［］【】<>]", " ", text)
    s = normalizer(lang)(text)
    return list(s.replace(" ", "")) if LANGS[lang][2] == "cer" else s.split()


@functools.lru_cache
def manifest(lang, cond):
    return {u["id"]: u for u in json.loads((DATA / f"{lang}.{cond}.json").read_text())}


def utt_errors(lang, ref, hyp, **kw):
    from rapidfuzz.distance import Levenshtein
    r, h = units(lang, ref, **kw), units(lang, hyp, **kw)
    return Levenshtein.distance(r, h), len(r)


def score(lang, cond, rows, no_digits=False, **kw):
    """Error rate over rows; no_digits: only utterances whose reference has no digits (models that spell numbers
    out, as Qwen3-ASR and often Parakeet do, lose on every number FLEURS writes in digits)."""
    utts = manifest(lang, cond)
    if no_digits:
        rows = [r for r in rows if not re.search(r"\d", utts[r["id"]]["ref"])]
    err = n = 0
    for r in rows:
        e, k = utt_errors(lang, utts[r["id"]]["ref"], r["hyp"], **kw)
        err, n = err + e, n + k
    res = {"err": 100 * err / n, "errors": err, "ref_units": n}
    if any(QWEN_EOT in r["hyp"] for r in rows):
        e2 = sum(utt_errors(lang, utts[r["id"]]["ref"], r["hyp"], cut_eot=True, **kw)[0] for r in rows)
        res |= {"err_cut": 100 * e2 / n, "n_eot": sum(QWEN_EOT in r["hyp"] for r in rows)}
    return res


# ------------------------------------------------------------------------------------------------ suite

COST = {"qwen3": 12, "whisper-small": 10}  # rough relative cost, to start the slow runs first


def run_all(a):
    def one(r):
        cmd = [sys.executable, "-I", __file__, "decode", "--threads", str(a.threads), "--model", r[0],
               "--lang", r[1], "--cond", r[2]]
        p = subprocess.run(cmd, capture_output=True, text=True)
        sys.stdout.write(p.stdout + (p.stderr[-2000:] if p.returncode else ""))
        sys.stdout.flush()
    names = a.only or list(MODELS)
    runs = [(m, l, c) for m in names for l in MODELS[m]["langs"] for c in a.conds
            if (not a.langs or l in a.langs) and (MODELS_DIR / MODELS[m]["pkg"]).exists()]
    runs = [r for r in runs if not (RESULTS / f"{'.'.join(r)}.json").exists()
            and not (RESULTS / f"{'.'.join(r)}.running").exists()]
    runs.sort(key=lambda r: -COST.get(r[0], 2))
    print(len(runs), "runs to do", flush=True)
    with ThreadPoolExecutor(a.jobs) as pool:
        list(pool.map(one, runs))


# ------------------------------------------------------------------------------------------------ speed

def speed_clips(lang, k=SPEED_CLIPS):
    """The k FLEURS test recordings of a language closest to 4.4 s (the Pixel reference request)."""
    rows = [r for r in fleurs_rows(lang) if (DATA / r["wav"]).exists()]
    return sorted(rows, key=lambda r: (abs(r["dur"] - PIXEL_REF), r["id"]))[:k]


def rss_mb(field):
    for line in Path("/proc/self/status").read_text().splitlines():
        if line.startswith(field + ":"):
            return int(line.split()[1]) / 1024


def speed_one(a):
    """One model in this (fresh) process: cold/warm load, RSS loaded and peak, decode time per clip."""
    import gc
    import numpy as np
    import soundfile as sf
    import sherpa_onnx  # noqa: F401  (baseline RSS includes the library)
    os.sched_setaffinity(0, a.cpus)
    langs = a.langs or (ALL if a.model == "unified" else MODELS[a.model]["langs"])
    audio = {l: [(r["id"], sf.read(DATA / r["wav"], dtype="float32")[0]) for r in speed_clips(l)] for l in langs}
    np.zeros(1)
    base_rss = rss_mb("VmRSS")
    files = model_files(a.model)
    size = sum(os.path.getsize(p) for p in files)
    evict([os.path.realpath(p) for p in files])
    t = time.perf_counter(); rec = recognizer(a.model, langs[0], 4, long_output=False); cold = time.perf_counter() - t
    loaded_rss = rss_mb("VmRSS")
    del rec; gc.collect()
    warm = []
    for _ in range(2):
        t = time.perf_counter(); rec = recognizer(a.model, langs[0], 4, long_output=False)
        warm.append(time.perf_counter() - t)
        del rec; gc.collect()
    per_lang = {}
    rec = None
    for l in langs:
        if rec is None or (a.model != "unified" and MODELS[a.model]["kind"] in ("whisper", "sense_voice")):
            rec = None; gc.collect()
            rec = recognizer(a.model, l, 4, long_output=False)  # language fixed at load for these
        for _, x in audio[l][:2]:  # warm-up
            s = stream(rec, a.model, l); s.accept_waveform(16000, x); rec.decode_stream(s)
        clips = []
        for cid, x in audio[l]:
            s = stream(rec, a.model, l); s.accept_waveform(16000, x)
            t = time.perf_counter(); rec.decode_stream(s); dt = time.perf_counter() - t
            clips.append({"id": cid, "dur": len(x) / 16000, "secs": dt, "hyp": s.result.text})
        per_lang[l] = clips
    res = {"model": a.model, "cpus": sorted(a.cpus), "files_mb": size / 1e6, "load_cold_s": cold,
           "load_warm_s": min(warm), "rss_base_mb": base_rss, "rss_loaded_mb": loaded_rss,
           "rss_peak_mb": rss_mb("VmHWM"), "langs": per_lang, "loadavg": os.getloadavg()}
    out = RESULTS / "speed" / f"{a.model}{a.suffix}.json"
    out.write_text(json.dumps(res, indent=1, ensure_ascii=False))
    print(a.model, f"cold {cold:.2f}s warm {min(warm):.2f}s loaded +{loaded_rss - base_rss:.0f} MB "
          f"peak +{res['rss_peak_mb'] - base_rss:.0f} MB", flush=True)


def speed(a):
    """Each model in a fresh process, then Unified EN on the same languages' clips (paired against load drift)."""
    cpus = ",".join(map(str, sorted(a.cpus)))
    for m in a.models:
        if not (MODELS_DIR / MODELS[m]["pkg"]).exists():
            continue
        langs = MODELS[m]["langs"]
        for name, suffix in ((m, ""), ("unified", f".vs.{m}")):
            if (RESULTS / "speed" / f"{name}{suffix}.json").exists() and not a.force:
                continue
            subprocess.run([sys.executable, "-I", __file__, "speed-one", "--model", name, "--cpus", cpus,
                            "--suffix", suffix, "--langs", *langs], check=True)


# ----------------------------------------------------------------------------------------------- report

def load_results():
    res = {}
    for p in sorted(RESULTS.glob("*.json")):
        r = json.loads(p.read_text())
        c = r["config"]
        key = (c["model"], c["lang"], c["cond"])
        if c.get("limit") and key in res:  # a full run wins over a shortened one
            continue
        res[key] = r
    return res


def delta(lang, cond, rows_a, rows_b, n=2000, **kw):
    """err(b) - err(a) in points, with a 95% paired bootstrap interval over utterances."""
    utts = manifest(lang, cond)
    a = {r["id"]: utt_errors(lang, utts[r["id"]]["ref"], r["hyp"], **kw) for r in rows_a}
    b = {r["id"]: utt_errors(lang, utts[r["id"]]["ref"], r["hyp"], **kw) for r in rows_b}
    ids = sorted(set(a) & set(b))
    rng, diffs = random.Random(SEED), []
    for _ in range(n):
        pick = [rng.choice(ids) for _ in ids]
        diffs.append(100 * sum(b[i][0] - a[i][0] for i in pick) / sum(a[i][1] for i in pick))
    diffs.sort()
    d = 100 * sum(b[i][0] - a[i][0] for i in ids) / sum(a[i][1] for i in ids)
    return d, diffs[int(0.025 * n)], diffs[int(0.975 * n)]


def report(a):
    res = load_results()
    kw = {"drop_brackets": a.drop_brackets}
    def cell(m, l, c, nd=False):
        r = res.get((m, l, c))
        if not r:
            return "–"
        s = score(l, c, r["utts"], no_digits=nd, **kw)
        txt = f"{s['err']:.1f}"
        if "err_cut" in s:
            txt += f" ({s['err_cut']:.1f})"
        if r["config"].get("limit"):
            txt += f" [first {r['config']['limit']}]"
        return txt
    for group, langs in (("European", EU9), ("Asian", ASIA5)):
        models = [m for m in MODELS if any((m, l, "clean") in res for l in langs)]
        print(f"\n### {group}: error %, clean / babble (WER; CER for zh, ja, ko)\n")
        print("| model | " + " | ".join(langs) + " |\n|---|" + "---|" * len(langs))
        for m in models:
            print(f"| {m} | " + " | ".join(f"{cell(m, l, 'clean')} / {cell(m, l, 'noisy')}" for l in langs) + " |")
        print("\nThe same, only utterances whose reference has no digits ("
              + ", ".join(f"{l} {sum(not re.search(r'[0-9]', u['ref']) for u in manifest(l, 'clean').values())}"
                          for l in langs) + " of 300):\n")
        print("| model | " + " | ".join(langs) + " |\n|---|" + "---|" * len(langs))
        for m in models:
            print(f"| {m} | " + " | ".join(f"{cell(m, l, 'clean', True)} / {cell(m, l, 'noisy', True)}"
                                          for l in langs) + " |")
    print("\n### Best per language (clean), runner-up and the paired 95% interval of the gap\n")
    for l in ALL:
        cands = sorted((score(l, "clean", r["utts"], **kw)["err"], m) for (m, ll, c), r in res.items()
                       if ll == l and c == "clean" and not r["config"].get("limit"))
        if len(cands) >= 2:
            (e1, m1), (e2, m2) = cands[:2]
            d = delta(l, "clean", res[(m1, l, "clean")]["utts"], res[(m2, l, "clean")]["utts"], **kw)
            print(f"- {l}: {m1} {e1:.2f}, {m2} {e2:.2f}, gap {d[0]:+.2f} [{d[1]:+.2f}, {d[2]:+.2f}]")
    print("\n### Mean RTF of the accuracy runs (parallel jobs, 2 threads each; `speed` gives the clean numbers)\n")
    rtf = {}
    for (m, l, c), r in res.items():
        rtf.setdefault(m, []).append(r["rtf"])
    for m in rtf:
        print(f"- {m}: {sum(rtf[m]) / len(rtf[m]):.3f}")
    speed_report()


def speed_report():
    sp = RESULTS / "speed"
    rows = []
    for p in sorted(sp.glob("*.json")):
        if ".vs." in p.name:
            continue
        r = json.loads(p.read_text())
        u = sp / f"unified.vs.{r['model']}.json"
        if not u.exists():
            continue
        u = json.loads(u.read_text())
        t_m = sum(c["secs"] for cl in r["langs"].values() for c in cl)
        t_u = sum(c["secs"] for l in r["langs"] for c in u["langs"][l])
        dur = sum(c["dur"] for cl in r["langs"].values() for c in cl)
        n = sum(len(cl) for cl in r["langs"].values())
        ratio = t_m / t_u
        per_lang = {l: sum(c["secs"] for c in cl) / sum(c["secs"] for c in u["langs"][l]) for l, cl in r["langs"].items()}
        rows.append((r["model"], r["files_mb"], r["load_cold_s"], r["load_warm_s"], r["rss_loaded_mb"] - r["rss_base_mb"],
                     r["rss_peak_mb"] - r["rss_base_mb"], t_m / dur, t_u / dur, ratio, dur / n, min(per_lang.values()),
                     max(per_lang.values()), r["loadavg"][0]))
    if not rows:
        return
    print("\n### Speed: 4 threads pinned to P-cores, the FLEURS clips closest to 4.4 s; Unified EN on the same clips\n")
    print("| model | files MB | load cold / warm s | RSS loaded / peak MB | RTF | Unified RTF | × Unified (range over "
          "languages) | est. Pixel 6a s for 4.4 s | load avg |\n|---|---|---|---|---|---|---|---|---|")
    for (m, size, cold, warm, rl, rp, rtf, urtf, ratio, mdur, lo, hi, la) in rows:
        print(f"| {m} | {size:.0f} | {cold:.2f} / {warm:.2f} | {rl:.0f} / {rp:.0f} | {rtf:.3f} | {urtf:.3f} | "
              f"{ratio:.2f} ({lo:.2f}–{hi:.2f}) | {1.3 * ratio:.1f} | {la:.1f} |")


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    q = sub.add_parser("prepare")
    q.add_argument("--langs", nargs="*", default=ALL)
    q.add_argument("--models", nargs="*", default=[])
    d = sub.add_parser("decode")
    d.add_argument("--model", required=True, choices=list(MODELS))
    d.add_argument("--lang", required=True, choices=ALL)
    d.add_argument("--cond", required=True, choices=["clean", "noisy"])
    d.add_argument("--threads", type=int, default=2)
    d.add_argument("--limit", type=int, default=0)
    d.add_argument("--force", action="store_true")
    r = sub.add_parser("all")
    r.add_argument("--jobs", type=int, default=10)
    r.add_argument("--threads", type=int, default=2)
    r.add_argument("--only", nargs="*")
    r.add_argument("--langs", nargs="*")
    r.add_argument("--conds", nargs="*", default=["clean", "noisy"])
    s = sub.add_parser("speed")
    s.add_argument("--models", nargs="*", default=list(MODELS))
    s.add_argument("--cpus", type=lambda x: {int(c) for c in x.split(",")}, default={0, 2, 4, 6})
    s.add_argument("--force", action="store_true")
    s1 = sub.add_parser("speed-one")
    s1.add_argument("--model", required=True)
    s1.add_argument("--cpus", type=lambda x: {int(c) for c in x.split(",")}, default={0, 2, 4, 6})
    s1.add_argument("--langs", nargs="*")
    s1.add_argument("--suffix", default="")
    rp = sub.add_parser("report")
    rp.add_argument("--drop-brackets", action="store_true")
    a = p.parse_args()
    ensure_dirs()
    if a.cmd == "prepare":
        prepare_data(a.langs)
        prepare_models(a.models)
    elif a.cmd == "decode":
        decode(a)
    elif a.cmd == "all":
        run_all(a)
    elif a.cmd == "speed":
        speed(a)
    elif a.cmd == "speed-one":
        speed_one(a)
    else:
        report(a)


if __name__ == "__main__":
    main()
