#!/usr/bin/env python3
"""
PROJECT F.R.I.D.A.Y. v2 - BRAIN SLM TRAINING PIPELINE (KAGGLE T4 GPU)
=====================================================================
Lean, focused Brain-only pipeline (TTS deferred; STT & KWS now handled by
sherpa-onnx Streaming Zipformer INT8 via fetch_sherpa_models.py):

1. Generates 80,000 English voice-assistant dialog samples (Train 95% / Val 5%)
2. Mixes real user corrections from brain_corrections.jsonl (15x oversampling)
3. Trains ByteLevel BPE Tokenizer (vocab_size=4096)
4. Trains 18M Llama-based Brain SLM with targeted assistant-only loss masking
5. Converts to GGUF & quantizes to friday_brain_q4_k_m.gguf (~11 MB)
6. Verifies 10 automated intent-JSON prompts via llama-completion / llama-cli
7. Bundles friday_brain_q4_k_m.gguf + sherpa_models/ into assistant_assets.zip
"""

import os
import sys
import json
import time
import random
import zipfile
import subprocess

print("=" * 70)
print("  PROJECT F.R.I.D.A.Y. v2 - 18M BRAIN SLM + ASSET PACKAGING")
print("=" * 70)

WORK_DIR = "/kaggle/working" if os.path.exists("/kaggle/working") else os.path.abspath("./kaggle_work")
DATA_DIR = os.path.join(WORK_DIR, "data")
OUTPUT_DIR = os.path.join(WORK_DIR, "output")
HF_DIR = os.path.join(OUTPUT_DIR, "friday_brain_hf")
GGUF_DIR = os.path.join(OUTPUT_DIR, "friday_brain_gguf")
LLAMA_CPP_DIR = "/tmp/llama.cpp"

for d in [WORK_DIR, DATA_DIR, OUTPUT_DIR, HF_DIR, GGUF_DIR]:
    os.makedirs(d, exist_ok=True)

print("\n[Step 0] Installing Python dependencies...")
subprocess.run([
    sys.executable, "-m", "pip", "install", "-q",
    "transformers>=4.38.0", "tokenizers>=0.15.0", "accelerate>=0.27.0",
    "sentencepiece", "tqdm"
], check=False)

import numpy as np  # noqa: E402
import torch  # noqa: E402
import torch.nn as nn  # noqa: E402
from torch.utils.data import Dataset, DataLoader  # noqa: E402

device_count = torch.cuda.device_count()
cpu_count = os.cpu_count() or 4
print(f"PyTorch: {torch.__version__} | CUDA: {torch.cuda.is_available()} | GPUs: {device_count} | CPUs: {cpu_count}")
torch.set_num_threads(cpu_count)

# ==============================================================================
# STEP 1: DATASET GENERATION (80,000 EXAMPLES)
# ==============================================================================
ONES = ["zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine"]
TEENS = ["ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen"]
TENS = ["", "", "twenty", "thirty", "forty", "fifty"]


def number_to_spoken(n: int) -> str:
    if 0 <= n < 10:
        return ONES[n]
    if 10 <= n < 20:
        return TEENS[n - 10]
    if 20 <= n < 60:
        t, r = TENS[n // 10], n % 10
        return t if r == 0 else f"{t} {ONES[r]}"
    return str(n)


def clean_transcript(text: str) -> str:
    for ch in ",.?!:":
        text = text.replace(ch, " ")
    return " ".join(text.split()).lower()


APPS = ["YouTube", "Brave", "WhatsApp", "Settings", "Camera", "Clock", "Gallery", "Music", "Files", "Calculator", "Chrome", "Maps", "Spotify"]
SEARCH_APPS = ["YouTube", "Brave", "Play Store", "Files"]
SEARCH_QUERIES = ["lofi beats", "relaxing music", "latest tech news", "python tutorial", "offline voice assistant", "system design"]
FILE_QUERIES = ["physics notes pdf", "resume docx", "tax receipt 2024 pdf", "meeting notes txt", "budget sheet xlsx"]
TIMER_LABELS = ["pasta", "tea", "eggs", "study", "nap", "baking", "workout"]
REMINDER_TASKS = ["study physics", "call mom", "take medicine", "submit project report", "drink water", "buy groceries"]
NEGATIVES = [
    "what is the capital of france", "how tall is mount everest", "what is 25 times 4",
    "calculate the square root of 144", "write a python script to reverse a list",
    "why is the sky blue", "explain relativity theory", "tell me a joke about robots",
    "can you do my math homework", "what is your favorite movie", "random gibberish sentence",
    "who wrote hamlet", "what is the meaning of life", "how many planets in solar system",
    "tell me about quantum computing", "what is two plus two", "who was the first president",
    "what is the fastest animal", "write an essay on global warming", "how do airplanes fly"
]


def gen_sample() -> list:
    kind = random.choice(["timer", "alarm", "snooze", "reminder", "app", "search", "file", "toggle", "media"])
    exs = []
    if kind == "timer":
        m = random.choice([1, 2, 5, 10, 15, 20, 30])
        lbl = random.choice(TIMER_LABELS) if random.random() < 0.5 else ""
        m_s = number_to_spoken(m) if random.random() < 0.5 else str(m)
        trans = random.choice([
            f"set a timer for {m_s} minutes",
            f"set timer for {m_s} minutes",
            f"timer for {m_s} minutes",
            f"set a {m_s} minute timer",
        ]) if not lbl else f"set a {m_s} minute timer for {lbl}"
        rep = f"Timer set for {m} minutes." if not lbl else f"Timer set for {m} minutes for {lbl}."
        p = {"intent": "SET_TIMER", "status": "COMPLETE", "seconds": m * 60, "reply": rep}
        if lbl:
            p["label"] = lbl
        exs.append({"prior": {}, "user": clean_transcript(trans), "out": p})
        if random.random() < 0.3:
            exs.append({"prior": {}, "user": "set a timer", "out": {"intent": "SET_TIMER", "status": "INCOMPLETE", "missing": ["seconds"], "reply": "For how long?"}})
            exs.append({"prior": {"intent": "SET_TIMER", "missing": ["seconds"]}, "user": f"{m_s} minutes", "out": {"intent": "SET_TIMER", "status": "COMPLETE", "seconds": m * 60, "label": "timer", "reply": f"Timer set for {m} minutes."}})
    elif kind == "alarm":
        h = random.randint(1, 12)
        mn = random.choice([0, 15, 30, 45])
        ampm = random.choice(["AM", "PM"])
        h_24 = (0 if h == 12 else h) if ampm == "AM" else (12 if h == 12 else h + 12)
        t_sp = f"{h} {mn:02d} {ampm.lower()}" if mn != 0 else f"{h} {ampm.lower()}"
        trans = random.choice([f"set alarm for {t_sp}", f"set an alarm for {t_sp}", f"wake me up at {t_sp}", f"alarm for {t_sp}"])
        exs.append({"prior": {}, "user": clean_transcript(trans), "out": {"intent": "SET_ALARM", "status": "COMPLETE", "hour": h_24, "minute": mn, "reply": f"Alarm set for {h}:{mn:02d} {ampm}."}})
    elif kind == "snooze":
        c = random.randint(1, 5)
        iv = random.choice([5, 10, 15])
        exs.append({"prior": {}, "user": "set the snooze", "out": {"intent": "SET_SNOOZE", "status": "INCOMPLETE", "missing": ["count", "interval_minutes"], "reply": "How many times should it snooze, and how many minutes apart?"}})
        exs.append({"prior": {"intent": "SET_SNOOZE", "missing": ["count", "interval_minutes"]}, "user": clean_transcript(f"{c} times {iv} minutes apart"), "out": {"intent": "SET_SNOOZE", "status": "COMPLETE", "count": c, "interval_minutes": iv, "reply": f"Snooze set to {c} times, {iv} minutes apart."}})
    elif kind == "reminder":
        task = random.choice(REMINDER_TASKS)
        exs.append({"prior": {}, "user": clean_transcript(f"remind me to {task} at 7 pm"), "out": {"intent": "SET_REMINDER", "status": "COMPLETE", "task": task, "time": "19:00", "reply": f"Reminder set to {task} at 7 PM."}})
    elif kind == "app":
        app = random.choice(APPS)
        trans = random.choice([f"open {app}", f"open the {app}", f"launch {app}", f"start {app}"])
        exs.append({"prior": {}, "user": clean_transcript(trans), "out": {"intent": "OPEN_APP", "status": "COMPLETE", "app": app, "reply": f"Opening {app}."}})
    elif kind == "search":
        app, q = random.choice(SEARCH_APPS), random.choice(SEARCH_QUERIES)
        trans = random.choice([f"search {app} for {q}", f"search for {q} on {app}", f"look up {q} on {app}", f"find {q} on {app}"])
        exs.append({"prior": {}, "user": clean_transcript(trans), "out": {"intent": "APP_SEARCH", "status": "COMPLETE", "app": app, "query": q, "reply": f"Searching {app} for {q}."}})
    elif kind == "file":
        q = random.choice(FILE_QUERIES)
        trans = random.choice([f"open file {q}", f"open {q}", f"find file {q}", f"find my {q}"])
        exs.append({"prior": {}, "user": clean_transcript(trans), "out": {"intent": "OPEN_FILE", "status": "COMPLETE", "query": q, "reply": f"Looking for {q}."}})
    elif kind == "toggle":
        s = random.choice(["wifi", "bluetooth", "mobile_data", "flashlight", "dnd"])
        st = random.choice(["on", "off"])
        disp = "Wi-Fi" if s == "wifi" else ("Bluetooth" if s == "bluetooth" else s)
        s_alias = random.choice([s, f"the {s}"])
        if st == "on":
            trans = random.choice([f"turn on {s_alias}", f"turn {s_alias} on", f"enable {s_alias}", f"switch on {s_alias}", f"{s} on"])
        else:
            trans = random.choice([f"turn off {s_alias}", f"turn {s_alias} off", f"disable {s_alias}", f"switch off {s_alias}", f"{s} off"])
        exs.append({"prior": {}, "user": clean_transcript(trans), "out": {"intent": "SYSTEM_TOGGLE", "status": "COMPLETE", "setting": s, "state": st, "reply": f"Turning {st} {disp}."}})
    elif kind == "media":
        act = random.choice(["play", "pause", "toggle", "next", "previous", "volume_up", "volume_down", "mute"])
        trans = random.choice([f"{act} music", f"{act} the music", f"{act} song"])
        exs.append({"prior": {}, "user": clean_transcript(trans), "out": {"intent": "MEDIA_CONTROL", "status": "COMPLETE", "action": act, "reply": f"Action {act} completed."}})
    return exs


random.seed(42)
np.random.seed(42)
TOTAL_SAMPLES = 80000
NEG_COUNT = 12000
all_samples = []
while len(all_samples) < TOTAL_SAMPLES - NEG_COUNT:
    all_samples.extend(gen_sample())
all_samples = all_samples[:TOTAL_SAMPLES - NEG_COUNT]
all_samples.extend([
    {"prior": {}, "user": clean_transcript(random.choice(NEGATIVES)), "out": {"intent": "OUT_OF_CONTEXT", "status": "COMPLETE", "reply": "That is out of my scope."}}
    for _ in range(NEG_COUNT)
])
random.shuffle(all_samples)

split = int(TOTAL_SAMPLES * 0.95)
train_file = os.path.join(DATA_DIR, "train.jsonl")
val_file = os.path.join(DATA_DIR, "val.jsonl")


def write_jsonl(samples, path):
    with open(path, "w", encoding="utf-8") as f:
        for s in samples:
            p_s = json.dumps(s["prior"], separators=(",", ":"))
            o_s = json.dumps(s["out"], separators=(",", ":"))
            f.write(f"<|state|>{p_s}<|user|>{s['user']}<|assistant|>{o_s}<|end|>\n")


write_jsonl(all_samples[:split], train_file)
write_jsonl(all_samples[split:], val_file)
print(f"Dataset ready: {split} train / {TOTAL_SAMPLES - split} val")

# ==============================================================================
# STEP 2: TOKENIZER (4096 VOCAB BYTELEVEL BPE)
# ==============================================================================
from tokenizers import Tokenizer
from tokenizers.models import BPE
from tokenizers.trainers import BpeTrainer
from tokenizers.pre_tokenizers import ByteLevel
from tokenizers.decoders import ByteLevel as ByteLevelDecoder
from transformers import PreTrainedTokenizerFast, LlamaConfig, LlamaForCausalLM, get_cosine_schedule_with_warmup

SPECIAL_TOKENS = ["<|pad|>", "<|unk|>", "<|state|>", "<|user|>", "<|assistant|>", "<|end|>"]
tok = Tokenizer(BPE(unk_token="<|unk|>"))
tok.pre_tokenizer = ByteLevel(add_prefix_space=False)
tok.decoder = ByteLevelDecoder()
tok.train(files=[train_file], trainer=BpeTrainer(vocab_size=4096, min_frequency=2, special_tokens=SPECIAL_TOKENS, initial_alphabet=ByteLevel.alphabet()))

fast_tok = PreTrainedTokenizerFast(
    tokenizer_object=tok,
    bos_token="<|state|>",
    eos_token="<|end|>",
    unk_token="<|unk|>",
    pad_token="<|pad|>",
    additional_special_tokens=["<|user|>", "<|assistant|>"],
)
fast_tok.save_pretrained(HF_DIR)

# ==============================================================================
# STEP 3: 18M BRAIN SLM TRAINING WITH FEEDBACK OVERSAMPLING
# ==============================================================================
class FridayDataset(Dataset):
    def __init__(self, path, tokenizer, max_len=256, feedback_path=None, feedback_oversample=15):
        self.examples = []
        self.asst_id = tokenizer.convert_tokens_to_ids("<|assistant|>")
        self.max_len = max_len
        self.tokenizer = tokenizer
        with open(path, "r", encoding="utf-8") as f:
            self.examples = [l.strip() for l in f if l.strip()]
        if feedback_path and os.path.exists(feedback_path):
            fb = []
            with open(feedback_path, "r", encoding="utf-8") as f:
                for l in f:
                    try:
                        item = json.loads(l)
                        st, tr, co = item.get("state", "{}"), item.get("transcript", ""), item.get("corrected_json", "")
                        if tr and co:
                            fb.append(f"<|state|>{st}<|user|>{tr}<|assistant|>{co}<|end|>")
                    except Exception:
                        pass
            if fb:
                print(f"--> Mixing {len(fb)} user corrections ({feedback_oversample}x oversampling)")
                self.examples.extend(fb * feedback_oversample)

    def __len__(self):
        return len(self.examples)

    def __getitem__(self, idx):
        text = self.examples[idx]
        tokens = self.tokenizer.encode(text, add_special_tokens=False)[:self.max_len]
        inp = list(tokens)
        lbl = list(tokens)
        try:
            asst_idx = inp.index(self.asst_id)
            for i in range(asst_idx + 1):
                lbl[i] = -100
        except ValueError:
            lbl = [-100] * len(lbl)
        return torch.tensor(inp, dtype=torch.long), torch.tensor(lbl, dtype=torch.long), text


def collate(batch, pad_id):
    max_l = max(len(b[0]) for b in batch)
    inps, lbls, attns, texts = [], [], [], []
    for inp, lbl, txt in batch:
        pl = max_l - len(inp)
        inps.append(torch.cat([inp, torch.full((pl,), pad_id, dtype=torch.long)]))
        lbls.append(torch.cat([lbl, torch.full((pl,), -100, dtype=torch.long)]))
        attns.append(torch.cat([torch.ones(len(inp), dtype=torch.long), torch.zeros(pl, dtype=torch.long)]))
        texts.append(txt)
    return torch.stack(inps), torch.stack(attns), torch.stack(lbls), texts


device = torch.device("cuda:0" if torch.cuda.is_available() else "cpu")
pad_id = fast_tok.convert_tokens_to_ids("<|pad|>")
bos_id = fast_tok.convert_tokens_to_ids("<|state|>")
eos_id = fast_tok.convert_tokens_to_ids("<|end|>")

fb_path = os.path.join(DATA_DIR, "brain_corrections.jsonl")
if not os.path.exists(fb_path):
    fb_path = os.path.join(WORK_DIR, "brain_corrections.jsonl")

train_ds = FridayDataset(train_file, fast_tok, feedback_path=fb_path)
val_ds = FridayDataset(val_file, fast_tok)

bs = 64 * max(1, device_count)
workers = min(cpu_count, 4)
train_loader = DataLoader(train_ds, batch_size=bs, shuffle=True, collate_fn=lambda b: collate(b, pad_id), num_workers=workers, pin_memory=torch.cuda.is_available())
val_loader = DataLoader(val_ds, batch_size=bs, shuffle=False, collate_fn=lambda b: collate(b, pad_id), num_workers=workers, pin_memory=torch.cuda.is_available())

model = LlamaForCausalLM(LlamaConfig(
    vocab_size=len(fast_tok),
    hidden_size=384,
    intermediate_size=1024,
    num_hidden_layers=6,
    num_attention_heads=6,
    num_key_value_heads=2,
    max_position_embeddings=256,
    rms_norm_eps=1e-6,
    tie_word_embeddings=True,
    pad_token_id=pad_id,
    bos_token_id=bos_id,
    eos_token_id=eos_id,
)).to(device)
print(f"Brain SLM params: {sum(p.numel() for p in model.parameters()):,}")

parallel_model = nn.DataParallel(model) if device_count > 1 else model
epochs = 4
optimizer = torch.optim.AdamW(model.parameters(), lr=6e-4, betas=(0.9, 0.95), weight_decay=0.01)
total_steps = len(train_loader) * epochs
scheduler = get_cosine_schedule_with_warmup(optimizer, num_warmup_steps=int(total_steps * 0.05), num_training_steps=total_steps)
scaler = torch.cuda.amp.GradScaler(enabled=torch.cuda.is_available())

best_val = float("inf")
for epoch in range(1, epochs + 1):
    parallel_model.train()
    tr_loss = 0.0
    for inps, attns, lbls, _ in train_loader:
        inps, attns, lbls = inps.to(device), attns.to(device), lbls.to(device)
        optimizer.zero_grad()
        with torch.cuda.amp.autocast(enabled=torch.cuda.is_available()):
            loss = parallel_model(input_ids=inps, attention_mask=attns, labels=lbls).loss.mean()
        scaler.scale(loss).backward()
        scaler.unscale_(optimizer)
        torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
        scaler.step(optimizer)
        scaler.update()
        scheduler.step()
        tr_loss += loss.item()

    parallel_model.eval()
    v_loss_sum = 0.0
    crit = nn.CrossEntropyLoss(ignore_index=-100)
    with torch.no_grad():
        for inps, attns, lbls, _ in val_loader:
            inps, attns, lbls = inps.to(device), attns.to(device), lbls.to(device)
            out = parallel_model(input_ids=inps, attention_mask=attns)
            vl = crit(out.logits[..., :-1, :].contiguous().view(-1, out.logits.size(-1)), lbls[..., 1:].contiguous().view(-1))
            v_loss_sum += vl.item() * inps.size(0)
    avg_val = v_loss_sum / len(val_ds)
    print(f"Epoch {epoch}/{epochs} | Train: {tr_loss/len(train_loader):.4f} | Val: {avg_val:.4f}")
    if avg_val < best_val:
        best_val = avg_val
        model.save_pretrained(HF_DIR)
        fast_tok.save_pretrained(HF_DIR)

# ==============================================================================
# STEP 4: GGUF Q4_K_M EXPORT & 10-PROMPT VERIFICATION
# ==============================================================================
if not os.path.exists(LLAMA_CPP_DIR):
    subprocess.run(["git", "clone", "--depth", "1", "https://github.com/ggml-org/llama.cpp.git", LLAMA_CPP_DIR], check=True)

# Patch BPE pre-tokenizer fallback for custom 4096-vocab tokenizer
import re  # noqa: E402
for root, _, files in os.walk(LLAMA_CPP_DIR):
    for fn in files:
        if fn.endswith(".py"):
            fp = os.path.join(root, fn)
            try:
                txt = open(fp, encoding="utf-8").read()
                if "BPE pre-tokenizer was not recognized" in txt:
                    txt2 = re.sub(r'raise (?:NotImplementedError|ValueError)\([\'\"f]?BPE pre-tokenizer was not recognized[^\'\"]*[\'\"]\)', 'return "default"', txt)
                    open(fp, "w", encoding="utf-8").write(txt2)
            except Exception:
                pass

subprocess.run(["cmake", "-B", f"{LLAMA_CPP_DIR}/build", "-DGGML_NATIVE=OFF", "-DGGML_BUILD_TESTS=OFF"], cwd=LLAMA_CPP_DIR, check=True)
subprocess.run(["cmake", "--build", f"{LLAMA_CPP_DIR}/build", "--config", "Release", f"-j{cpu_count}", "--target", "llama-completion", "llama-quantize"], cwd=LLAMA_CPP_DIR, check=True)

fp16_gguf = os.path.join(GGUF_DIR, "friday_brain_f16.gguf")
q4_gguf = os.path.join(GGUF_DIR, "friday_brain_q4_k_m.gguf")
subprocess.run([sys.executable, f"{LLAMA_CPP_DIR}/convert_hf_to_gguf.py", HF_DIR, "--outfile", fp16_gguf, "--outtype", "f16"], check=True)
subprocess.run([f"{LLAMA_CPP_DIR}/build/bin/llama-quantize", fp16_gguf, q4_gguf, "q4_k_m"], check=True)
print(f"Exported: {q4_gguf} ({os.path.getsize(q4_gguf)/(1024*1024):.2f} MB)")

test_prompts = [
    '<|state|>{}<|user|>set a timer for 10 minutes<|assistant|>',
    '<|state|>{}<|user|>wake me up at seven thirty am<|assistant|>',
    '<|state|>{}<|user|>set the snooze<|assistant|>',
    '<|state|>{"intent":"SET_SNOOZE","missing":["count","interval_minutes"]}<|user|>three times five minutes apart<|assistant|>',
    '<|state|>{}<|user|>remind me to study physics at 7 pm<|assistant|>',
    '<|state|>{}<|user|>open brave<|assistant|>',
    '<|state|>{}<|user|>search youtube for lofi beats<|assistant|>',
    '<|state|>{}<|user|>open file physics notes pdf<|assistant|>',
    '<|state|>{}<|user|>turn off the wifi<|assistant|>',
    '<|state|>{}<|user|>what is the capital of france<|assistant|>',
]
infer_bin = f"{LLAMA_CPP_DIR}/build/bin/llama-completion"
passed = 0
for i, p in enumerate(test_prompts, 1):
    t0 = time.time()
    res = subprocess.run([
        infer_bin, "-m", q4_gguf, "-p", p, "--special", "-n", "96",
        "--temp", "0.0", "--repeat-penalty", "1.15", "--reverse-prompt", "<|end|>",
        "--no-display-prompt", "-no-cnv", "--log-disable",
    ], input="", capture_output=True, text=True)
    raw = res.stdout.strip().replace("<|end|>", "").strip()
    s, e = raw.find("{"), raw.rfind("}")
    out_line = raw[s:e + 1] if (s != -1 and e >= s) else raw
    ok = False
    try:
        d = json.loads(out_line)
        ok = "intent" in d and "reply" in d
    except Exception:
        pass
    passed += int(ok)
    print(f"Test {i:02d}/10 [{'PASS' if ok else 'FAIL'}] ({int((time.time()-t0)*1000)} ms): {out_line}")
print(f"Verification Score: {passed}/10")

# ==============================================================================
# STEP 5: FETCH SHERPA-ONNX MODELS & BUNDLE assistant_assets.zip
# ==============================================================================
sherpa_script = os.path.join(os.path.dirname(os.path.abspath(__file__)), "fetch_sherpa_models.py")
if os.path.exists(sherpa_script):
    subprocess.run([sys.executable, sherpa_script], check=True)

bundle_path = os.path.join(WORK_DIR, "assistant_assets.zip")
with zipfile.ZipFile(bundle_path, "w", zipfile.ZIP_DEFLATED) as z:
    z.write(q4_gguf, arcname="models/friday_brain_q4_k_m.gguf")
    sherpa_dir = os.path.join(WORK_DIR, "sherpa_models")
    if os.path.isdir(sherpa_dir):
        for root, _, files in os.walk(sherpa_dir):
            for fn in files:
                fp = os.path.join(root, fn)
                rel = os.path.relpath(fp, sherpa_dir)
                z.write(fp, arcname=f"models/sherpa/{rel}")

for f in (train_file, val_file):
    if os.path.exists(f):
        os.remove(f)

print(f"\nDONE! Bundle: {bundle_path} ({os.path.getsize(bundle_path)/(1024*1024):.2f} MB)")
