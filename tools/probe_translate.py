#!/usr/bin/env python3
"""LocalLens Translate probe: OPUS-MT zh<->en ONNX INT8 (Xenova export) on CPU.

Usage:
  python3 -m venv --system-site-packages .venv
  .venv/bin/pip install onnxruntime sentencepiece
  .venv/bin/python tools/probe_translate.py --download   # fetch pinned files (<600MB total)
  .venv/bin/python tools/probe_translate.py              # run probe, write docs/probe_results.json

Decoding: greedy, encoder_model_quantized.onnx + decoder_model_quantized.onnx
(non-merged, no past/KV-cache: decoder recomputed each step; simplest Java/Android
interface). Tokenization: SentencePiece (source.spm) -> pieces -> vocab.json model
ids -> append EOS(0). en->zh prepends the required >>cmn_Hans<< language token.
Also exports pieces+scores TSVs and verifies a pure-Python unigram Viterbi encoder
(the algorithm a pure-Java implementation would use) against official SentencePiece.
"""
import argparse, hashlib, json, os, resource, statistics, sys, time, unicodedata
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DIRS = {
    "zh-en": dict(repo="Xenova/opus-mt-zh-en",
                  rev="39d480d52a9ea3065a1f117adfe4dbc55de10e6f", lang_token=None),
    "en-zh": dict(repo="Xenova/opus-mt-en-zh",
                  rev="046f55aec303cdee3e0318604406d4df20f1e8ea", lang_token=">>cmn_Hans<<"),
}
FILES = ["README.md", "config.json", "generation_config.json", "quantize_config.json",
         "source.spm", "target.spm", "special_tokens_map.json", "tokenizer_config.json",
         "tokenizer.json", "vocab.json",
         "onnx/encoder_model_quantized.onnx", "onnx/decoder_model_quantized.onnx"]
EOS, UNK, PAD = 0, 1, 65000          # model vocab ids (config/generation_config)
DECODER_START = 65000                # = pad id, Marian convention

ZH = ["你好，世界。这是一个离线翻译测试。",
      "我明天早上八点去火车站接朋友。",
      "这家餐厅的菜很好吃，价格也不贵。",
      "请把窗户打开，让新鲜空气进来。",
      "机器学习正在改变我们的工作方式。"]
EN = ["Hello, world. This is an offline translation test.",
      "I will go to the train station to pick up my friend at eight tomorrow morning.",
      "The food at this restaurant is delicious and not expensive.",
      "Please open the window and let in some fresh air.",
      "Machine learning is changing the way we work."]
# extra tokenizer stress cases (per source language)
TOK_EXTRA = {
    "zh-en": ["2026年12月19日，价格是3.5元。", "我用Python和Java写代码！", "ＡＢＣ１２３全角字符测试",
              "  多个   空格  测试  ", "未知符号🙂测试"],
    "en-zh": ["The price is 3.5 dollars in 2026.", "I write code in Python and Java!",
              "ＡＢＣ１２３ fullwidth test", "  multiple   spaces  test  ", "Unknown symbol 🙂 test"],
}


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def download():
    total = 0
    for d, cfg in DIRS.items():
        dest = os.path.join(ROOT, "model-assets/translation", d)
        # expected LFS sha256 from HF API for verification
        api = f"https://huggingface.co/api/models/{cfg['repo']}?blobs=true"
        with urllib.request.urlopen(api, timeout=60) as r:
            meta = json.load(r)
        expect = {s["rfilename"]: (s.get("lfs") or {}).get("sha256") for s in meta["siblings"]}
        for fn in FILES:
            out = os.path.join(dest, fn)
            os.makedirs(os.path.dirname(out), exist_ok=True)
            if not os.path.exists(out):
                url = f"https://huggingface.co/{cfg['repo']}/resolve/{cfg['rev']}/{fn}"
                print("GET", url, flush=True)
                urllib.request.urlretrieve(url, out)
            size = os.path.getsize(out)
            total += size
            got = sha256(out)
            exp = expect.get(fn)
            status = "OK" if exp in (None, got) else f"MISMATCH exp={exp}"
            print(f"  {d}/{fn} {size} sha256={got} {status}")
            if status != "OK":
                sys.exit(1)
    print(f"total downloaded bytes={total} ({total/1e6:.1f} MB)")


# ---------- pure-Python unigram Viterbi (Java-port prototype, TSV only) ----------
class Viterbi:
    """Unigram encoder using only exported pieces+scores TSV.

    Normalization approximates SentencePiece nmt_nfkc with unicodedata NFKC +
    remove_extra_whitespaces + add_dummy_prefix + space->U+2581. This is the part
    a Java port must replicate (java.text.Normalizer NFKC is the analogue); the
    exact precompiled_charsmap (237538 bytes in each .spm) is NOT identical to
    plain NFKC, see MODEL_EVALUATION.md risks.
    """
    def __init__(self, tsv_path):
        self.pieces = {}   # piece -> (spm_id, score)
        self.max_len = 0
        self.min_score = 0.0
        with open(tsv_path, encoding="utf-8") as f:
            next(f)
            for line in f:
                spm_id, piece, score, ptype, _model_id = line.rstrip("\n").split("\t")
                if ptype != "NORMAL":
                    continue
                score = float(score)
                self.pieces[piece] = (int(spm_id), score)
                self.max_len = max(self.max_len, len(piece))
                self.min_score = min(self.min_score, score)
        self.unk_score = self.min_score - 10.0   # SentencePiece kUnkPenalty

    @staticmethod
    def normalize(text):
        text = unicodedata.normalize("NFKC", text)
        text = " ".join(text.split())            # remove_extra_whitespaces + trim
        return "▁" + text.replace(" ", "▁")      # add_dummy_prefix + escape

    def encode(self, text):
        s = self.normalize(text)
        n = len(s)
        best = [None] * (n + 1)                  # (score, prev_pos, spm_id, is_unk)
        best[0] = (0.0, -1, -1, False)
        for i in range(n):
            if best[i] is None:
                continue
            base = best[i][0]
            matched = False
            for j in range(i + 1, min(n, i + self.max_len) + 1):
                hit = self.pieces.get(s[i:j])
                if hit:
                    matched = True
                    cand = base + hit[1]
                    if best[j] is None or cand > best[j][0]:
                        best[j] = (cand, i, hit[0], False)
            if not matched:                      # unknown single char
                cand = base + self.unk_score
                if best[i + 1] is None or cand > best[i + 1][0]:
                    best[i + 1] = (cand, i, 0, True)   # spm <unk> id = 0
        ids, pos = [], n
        while pos > 0:
            _, prev, spm_id, is_unk = best[pos]
            ids.append((spm_id, is_unk))
            pos = prev
        ids.reverse()
        out = []                                 # merge consecutive unks (SP behaviour)
        for spm_id, is_unk in ids:
            if is_unk and out and out[-1] == 0:
                continue
            out.append(spm_id)
        return out


def export_tsv(direction):
    import sentencepiece as spm
    from sentencepiece import sentencepiece_model_pb2 as pb
    base = os.path.join(ROOT, "model-assets/translation", direction)
    vocab = json.load(open(os.path.join(base, "vocab.json"), encoding="utf-8"))
    info = {}
    for side in ("source", "target"):
        path = os.path.join(base, f"{side}.spm")
        proto = pb.ModelProto()
        proto.ParseFromString(open(path, "rb").read())
        ts, ns = proto.trainer_spec, proto.normalizer_spec
        proc = spm.SentencePieceProcessor(model_file=path)
        tsv = os.path.join(base, f"{side}_pieces.tsv")
        with open(tsv, "w", encoding="utf-8") as f:
            f.write("spm_id\tpiece\tscore\ttype\tmodel_vocab_id\n")
            for i, p in enumerate(proto.pieces):
                assert "\t" not in p.piece and "\n" not in p.piece
                f.write(f"{i}\t{p.piece}\t{p.score:.6f}\t"
                        f"{pb.ModelProto.SentencePiece.Type.Name(p.type)}\t"
                        f"{vocab.get(p.piece, -1)}\n")
        info[side] = dict(
            model_type=pb.TrainerSpec.ModelType.Name(ts.model_type),
            piece_size=proc.get_piece_size(), vocab_size_spec=ts.vocab_size,
            spm_unk_id=ts.unk_id, spm_bos_id=ts.bos_id, spm_eos_id=ts.eos_id,
            spm_pad_id=ts.pad_id, byte_fallback=ts.byte_fallback,
            split_by_unicode_script=ts.split_by_unicode_script,
            split_by_number=ts.split_by_number, split_by_whitespace=ts.split_by_whitespace,
            max_sentencepiece_length=ts.max_sentencepiece_length,
            normalizer=ns.name, add_dummy_prefix=ns.add_dummy_prefix,
            remove_extra_whitespaces=ns.remove_extra_whitespaces,
            precompiled_charsmap_bytes=len(ns.precompiled_charsmap),
            tsv=os.path.relpath(tsv, ROOT), tsv_bytes=os.path.getsize(tsv),
            tsv_sha256=sha256(tsv))
    return info


class Translator:
    def __init__(self, direction, threads=4):
        import numpy as np, onnxruntime as ort, sentencepiece as spm
        self.np = np
        base = os.path.join(ROOT, "model-assets/translation", direction)
        self.base, self.direction = base, direction
        self.vocab = json.load(open(os.path.join(base, "vocab.json"), encoding="utf-8"))
        self.inv = {i: p for p, i in self.vocab.items()}
        self.src = spm.SentencePieceProcessor(model_file=os.path.join(base, "source.spm"))
        so = ort.SessionOptions()
        so.intra_op_num_threads = threads
        so.inter_op_num_threads = 1
        self.enc = ort.InferenceSession(
            os.path.join(base, "onnx/encoder_model_quantized.onnx"), so,
            providers=["CPUExecutionProvider"])
        self.dec = ort.InferenceSession(
            os.path.join(base, "onnx/decoder_model_quantized.onnx"), so,
            providers=["CPUExecutionProvider"])

    def encode_ids(self, text, lang_token=None):
        ids = []
        if lang_token:
            ids.append(self.vocab[lang_token])
        for piece in self.src.encode_as_pieces(text):
            ids.append(self.vocab.get(piece, UNK))
        ids.append(EOS)
        return ids

    def translate(self, text, lang_token=None, max_len=96):
        np = self.np
        src_ids = self.encode_ids(text, lang_token)
        input_ids = np.array([src_ids], dtype=np.int64)
        attn = np.ones_like(input_ids)
        t0 = time.perf_counter()
        hidden = self.enc.run(None, {"input_ids": input_ids, "attention_mask": attn})[0]
        out_ids = [DECODER_START]
        for _ in range(max_len):
            # request only logits: decoder graph also emits present.* KV tensors
            logits = self.dec.run(["logits"], {
                "input_ids": np.array([out_ids], dtype=np.int64),
                "encoder_attention_mask": attn,
                "encoder_hidden_states": hidden})[0]
            nxt = int(np.argmax(logits[0, -1]))
            if nxt == PAD:      # bad_words_ids=[65000]: take runner-up
                logits[0, -1, PAD] = -1e30
                nxt = int(np.argmax(logits[0, -1]))
            out_ids.append(nxt)
            if nxt == EOS:
                break
        elapsed = time.perf_counter() - t0
        pieces = [self.inv[i] for i in out_ids[1:] if i not in (EOS, PAD)]
        text_out = "".join(pieces).replace("▁", " ").strip()
        return text_out, out_ids, src_ids, elapsed


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--download", action="store_true")
    args = ap.parse_args()
    if args.download:
        download()
        return
    import onnxruntime as ort, sentencepiece as spm
    results = dict(env=dict(python=sys.version.split()[0], onnxruntime=ort.__version__,
                            sentencepiece=spm.__version__, cpu_count=os.cpu_count()),
                   directions={})
    for direction, sentences in (("zh-en", ZH), ("en-zh", EN)):
        cfg = DIRS[direction]
        base = os.path.join(ROOT, "model-assets/translation", direction)
        files = {}
        for fn in FILES:
            p = os.path.join(base, fn)
            files[fn] = dict(bytes=os.path.getsize(p), sha256=sha256(p))
        tok_info = export_tsv(direction)
        tr = Translator(direction, threads=4)
        io = dict(encoder_inputs=[(i.name, i.shape, i.type) for i in tr.enc.get_inputs()],
                  encoder_outputs=[(o.name, o.shape) for o in tr.enc.get_outputs()],
                  decoder_inputs=[(i.name, i.shape, i.type) for i in tr.dec.get_inputs()],
                  decoder_outputs=[(o.name, o.shape) for o in tr.dec.get_outputs()])
        tr.translate(sentences[0], cfg["lang_token"])   # warmup, untimed
        rows = []
        for s in sentences:
            runs = [tr.translate(s, cfg["lang_token"]) for _ in range(3)]
            out, out_ids, src_ids, _ = runs[0]
            times = [r[3] for r in runs]
            assert all(r[0] == out for r in runs), "non-deterministic output"
            rows.append(dict(source=s, output=out, src_ids=src_ids, out_ids=out_ids,
                             latency_s_median=statistics.median(times),
                             latency_s_runs=times))
            print(f"[{direction}] {s}\n  -> {out}  ({statistics.median(times)*1000:.0f} ms)")
        control = None
        if direction == "en-zh":   # control: same sentence WITHOUT language token
            out, out_ids, src_ids, t = tr.translate(sentences[0], None)
            control = dict(source=sentences[0], output=out, out_ids=out_ids, latency_s=t)
            print(f"[en-zh no-lang-token control] -> {out}")
        # single-thread latency, first sentence
        tr1 = Translator(direction, threads=1)
        tr1.translate(sentences[0], cfg["lang_token"])
        t1 = [tr1.translate(sentences[0], cfg["lang_token"])[3] for _ in range(3)]
        del tr1
        # tokenizer Viterbi-vs-official comparison on source side
        vit = Viterbi(os.path.join(base, "source_pieces.tsv"))
        cmp_rows = []
        for s in sentences + TOK_EXTRA[direction]:
            official = tr.src.encode(s)
            mine = vit.encode(s)
            cmp_rows.append(dict(text=s, official_ids=official, viterbi_ids=mine,
                                 match=official == mine))
            print(f"  tok {'OK ' if official == mine else 'DIFF'} {s!r} official={official} viterbi={mine}")
        # Alternative Java asset: tokenizer.json combined unigram vocab (index=model
        # id). Check whether Viterbi over it matches the source.spm path.
        tj = json.load(open(os.path.join(base, "tokenizer.json"), encoding="utf-8"))
        cv = Viterbi.__new__(Viterbi)
        cv.pieces, cv.max_len, cv.min_score = {}, 0, 0.0
        for i, (piece, score) in enumerate(tj["model"]["vocab"]):
            if piece in ("</s>", "<unk>", "<pad>"):
                continue
            cv.pieces[piece] = (i, score)
            cv.max_len = max(cv.max_len, len(piece))
            cv.min_score = min(cv.min_score, score)
        cv.unk_score = cv.min_score - 10.0
        combined = []
        for s in sentences + TOK_EXTRA[direction]:
            ref = [tr.vocab.get(p, UNK) for p in tr.src.encode_as_pieces(s)]
            mine = [UNK if i == 0 else i for i in cv.encode(s)]  # unk -> model id 1
            combined.append(dict(text=s, match=ref == mine, ref_ids=ref, viterbi_ids=mine))
        results["directions"][direction] = dict(
            repo=cfg["repo"], revision=cfg["rev"], lang_token=cfg["lang_token"],
            files=files, tokenizer=tok_info, onnx_io=io, translations=rows,
            control_no_lang_token=control,
            single_thread_latency_s_median=statistics.median(t1),
            tokenizer_comparison=cmp_rows,
            combined_vocab_tokenizer_json=dict(
                model_type=tj["model"]["type"], vocab_entries=len(tj["model"]["vocab"]),
                unk_id_in_file=tj["model"].get("unk_id"), comparison=combined))
        del tr
    results["peak_rss_mb"] = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / 1024
    out_path = os.path.join(ROOT, "docs/probe_results.json")
    os.makedirs(os.path.dirname(out_path), exist_ok=True)
    with open(out_path, "w", encoding="utf-8") as f:
        json.dump(results, f, ensure_ascii=False, indent=1)
    print("wrote", out_path, "peak RSS MB", round(results["peak_rss_mb"], 1))


if __name__ == "__main__":
    main()
