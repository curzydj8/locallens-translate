# LocalLens Translate 模型评估（翻译部分）

探针日期：2026-12-19（云端 CPU 实测）。复现：`tools/probe_translate.py`
（`--download` 拉取钉版文件并校验 SHA256；无参运行探针，写 `docs/probe_results.json`）。
环境：Python 3.12.3、onnxruntime 1.32.0、sentencepiece 0.2.3、4 核共享 VM（内存 7.8G，
负载波动大，延迟为量级参考，须在目标机复测）。项目 venv 在 `.venv/`（`--system-site-packages`）。

## 结论

**可行。** OPUS-MT zh→en 与 en→zh 的 Xenova ONNX INT8（quantized）双向均在纯 CPU
跑通贪心解码，5+5 句输出基本达意；单句延迟约 0.5–1.1 秒（4 线程，中位数，见下）；
每方向模型资产约 122.5 MB（双向下载合计 245.0 MB，低于 600 MB 上限）；
Tokenizer 为 SentencePiece **UNIGRAM**，已导出 pieces+scores TSV，纯 Python
unigram Viterbi 原型（即纯 Java 可实现路径）与官方 SentencePiece 编码 **20/20 句一致**。

## 模型与文件清单

上游：Helsinki-NLP/opus-mt-zh-en、Helsinki-NLP/opus-mt-en-zh（MarianMT，
6+6 层、d_model=512、词表 65001，2020-07-17 版）。ONNX 导出：Xenova 仓库
（Transformers.js 布局），钉版 revision：

- zh-en：`Xenova/opus-mt-zh-en@39d480d52a9ea3065a1f117adfe4dbc55de10e6f`
- en-zh：`Xenova/opus-mt-en-zh@046f55aec303cdee3e0318604406d4df20f1e8ea`

Xenova 每仓库含多精度变体（encoder/decoder × fp32/fp16/int8/uint8/q4/q4f16/bnb4/
quantized，decoder 另有 merged 与 with_past 两种图）。关键大小（两方向相同字节数）：

| 文件 | 字节 | 说明 |
|---|---:|---|
| onnx/encoder_model.onnx（fp32） | 209,938,220 | 未下载 |
| onnx/decoder_model.onnx（fp32） | 235,603,669 | 未下载 |
| **onnx/encoder_model_quantized.onnx** | **52,899,742** | **已下载实测** |
| **onnx/decoder_model_quantized.onnx** | **59,842,102** | **已下载实测（非 merged、无 past）** |
| onnx/decoder_model_merged_quantized.onnx | 60,212,804 | 未下载（带 KV cache 分支，Transformers.js 默认） |
| onnx/decoder_with_past_model_quantized.onnx | 56,570,638 | 未下载 |
| tokenizer.json | 6,381,339 / 6,380,952 | 已下载（合并词表 Unigram，见下） |
| vocab.json | 1,747,906 / 1,747,795 | 已下载（65001 条 piece→模型 id） |
| source.spm / target.spm | 约 0.80 MB 各 | 已下载（与 Helsinki 原版同大小） |
| config.json / generation_config.json / tokenizer_config.json / special_tokens_map.json / quantize_config.json / README.md | 各 <4 KB | 已下载 |

Helsinki 原版仓库另有 pytorch_model.bin 312,087,009 字节等，未下载（不需要）。
量化方式（quantize_config.json）：per-channel、reduce_range、weight_type=QInt8，
即动态 INT8 权重量化。

已下载文件存放 `model-assets/translation/{zh-en,en-zh}/`，SHA256 与 HF LFS 记录
逐一校验一致（下载日志 `downloads/download_log.txt`）。ONNX 核心文件 SHA256：

| 文件 | SHA256 |
|---|---|
| zh-en encoder_model_quantized.onnx | `84d5e171b626bc8b6b220d022ac58696e9528c25deeacca62b5cbf4364547a99` |
| zh-en decoder_model_quantized.onnx | `debcc3054b9ff9aaed972bd6e251a459abe1e2f1402da1efa63163dc2f46ef73` |
| en-zh encoder_model_quantized.onnx | `d3b7912bf6a9bd27e4c074c2df91d4ff3d5b4bc5f7f6c8d7cc9c805c98fbafee` |
| en-zh decoder_model_quantized.onnx | `2c66a3981099b40edbb3a0d65e015d05964d42fecb9780f8422776eff5939112` |

其余文件 SHA256 见 `docs/probe_results.json` 的 `files` 字段。
App 打包最小集（每方向）：两个 ONNX（112.7 MB）+ source/target pieces TSV（各约
1.25 MB，含模型 id 映射）≈ **115 MB/方向、230 MB 双向**；tokenizer.json、.spm、
vocab.json 在 TSV 路径下可不打包。

## 许可证（模型卡原文核实）

- **zh→en：CC-BY-4.0。** Helsinki-NLP/opus-mt-zh-en 模型卡 frontmatter
  `license: cc-by-4.0`，正文「**License:** CC-BY-4.0」「Developed by: Language
  Technology Research Group at the University of Helsinki」。
- **en→zh：模型卡标 apache-2.0，与原始发布许可存在口径冲突，须按 CC-BY-4.0 从严。**
  Helsinki-NLP/opus-mt-en-zh 模型卡 frontmatter 为 `license: apache-2.0`（正文无
  License 行）；但 OPUS-MT 原始发布（opus-2020-07-17.zip）的 LICENSE 为 CC-BY-4.0，
  已有多个 ONNX 转换仓库（如 parseh/opus-mt-en-zh）据此按 CC-BY-4.0 发布并注明
  此冲突。Xenova 两仓库 README 均无 license 字段，仅指向 Helsinki 原版。
- 结论：两方向统一按 **CC-BY-4.0** 处理（可商用、须署名 Helsinki-NLP / OPUS-MT
  并标注 ONNX 转换与量化修改），满足 Apache-2.0 口径下亦不冲突；正式发布前建议
  法务再确认 en→zh 口径。Helsinki 模型卡原文存 `downloads/helsinki_*_README.md`。

## 推理方法（探针实现）

- 编码：source.spm SentencePiece 编码为 pieces → 经 vocab.json 映射为模型 id
  （**spm id 与模型 id 不是恒等映射**，合并词表重排过）→ 末尾追加 EOS。
  en→zh 额外在句首前置语言 token `>>cmn_Hans<<`（模型 id 5；Helsinki 模型卡原文：
  "a sentence initial language token is required in the form of `>>id<<`"）。
- 特殊 token（模型 id）：EOS `</s>`=0、UNK `<unk>`=1、PAD `<pad>`=65000、
  decoder_start=65000（=PAD）、bad_words=[65000]。注意 .spm 内部 id 不同
  （unk=0、bos=1、eos=2、无 pad），勿混用。
- 解码：encoder 一次前向；decoder 非 merged 图逐步贪心（每步重算全序列、无
  KV cache，接口最简，适合 Java/Android 首版），只请求 `logits` 输出
  （图还会输出 present.* KV 张量，不请求可省拷贝）；上限 96 token，遇 EOS 停。
  generation_config 的 num_beams 为 zh-en 6 / en-zh 4，探针按任务要求用贪心。
- ONNX 接口：encoder 输入 input_ids/attention_mask（int64），输出
  last_hidden_state [batch, src_len, 512]；decoder 输入 input_ids、
  encoder_attention_mask、encoder_hidden_states，输出 logits [batch, tgt_len, 65001]。

## 实测结果（贪心，4 线程，每句 3 次取中位数；输出 3 次一致）

### zh→en

| 源句 | 输出 | 延迟 |
|---|---|---:|
| 你好，世界。这是一个离线翻译测试。 | Hello, world. It's a offline translation test. | 906 ms |
| 我明天早上八点去火车站接朋友。 | I'll pick up my friends at the train station tomorrow morning at 8:00. | 1122 ms |
| 这家餐厅的菜很好吃，价格也不贵。 | The restaurant is delicious and expensive. | 507 ms |
| 请把窗户打开，让新鲜空气进来。 | Open the window and let the fresh air in. | 616 ms |
| 机器学习正在改变我们的工作方式。 | Machine learning is changing our way of working. | 614 ms |

### en→zh（前置 `>>cmn_Hans<<`）

| 源句 | 输出 | 延迟 |
|---|---|---:|
| Hello, world. This is an offline translation test. | 你好,世界,这是一次离线翻译测试 | 680 ms |
| I will go to the train station to pick up my friend at eight tomorrow morning. | 明天早上八点我去火车站接我的朋友 | 511 ms |
| The food at this restaurant is delicious and not expensive. | 这家餐厅的食物很好吃,不贵 | 513 ms |
| Please open the window and let in some fresh air. | 请打开窗户,让新鲜空气。 | 601 ms |
| Machine learning is changing the way we work. | 机器学习正在改变我们的工作方式 | 519 ms |

质量观察（真实缺陷，不粉饰）：zh→en 第 3 句否定丢失（「不贵」→"expensive"，
语义反转）、第 1 句 "a offline" 冠词错误、第 3 句主语漂移（菜→restaurant）；
en→zh 输出普遍缺句末标点、逗号为半角、第 4 句「让新鲜空气。」不完整。
beam=4 对照（单线程，临时脚本）：zh→en 两处错误**未修复**（同输出），
en→zh 第 4 句改善为「请打开窗户 呼吸新鲜空气」；beam 延迟与贪心同量级
（314–691 ms）。即质量短板主要是 2020 年小模型本身，非贪心/量化独有。

对照实验：en→zh **不加**语言 token 时 5 句中 3 句输出不同（如第 2 句语序、
第 4 句变「请打开窗户,让空气新鲜空气」更差），证实语言 token 必须保留。

延迟与资源：4 线程中位数 507–1122 ms/句；单线程首句中位数 zh-en 516 ms、
en-zh 323 ms，另一轮单线程 5 句中位数 303/268 ms——本共享 VM 上多线程无收益
甚至更慢（CPU 配额 1.5 核量级），Android 上线程数须实测再定。探针进程峰值
RSS 约 1.28 GB（含双方向先后加载与 Python 开销，非单模型常驻值）。

## Tokenizer 方案与纯 Java 路径

四套 .spm（两方向 × source/target）参数一致（解析 ModelProto 实测）：

- 类型 **UNIGRAM**（非 BPE，无 merges），piece_size=32000（NORMAL 31997 +
  UNKNOWN 1 + CONTROL 2），max_sentencepiece_length=16，byte_fallback=false。
- 规范化 `nmt_nfkc`，add_dummy_prefix=true，remove_extra_whitespaces=true，
  escape_whitespaces=true（空格→▁ U+2581）；split_by_unicode_script/number/
  whitespace 均为 true（训练约束，编码 Viterbi 无需单独实现，实测一致）。
- 已导出 TSV：`model-assets/translation/{zh-en,en-zh}/{source,target}_pieces.tsv`
  （列：spm_id、piece、score、type、model_vocab_id；约 1.25 MB/份）。
  Java 编码 = NFKC 规范化 + 空白折叠 + 前置 ▁ + unigram Viterbi
  （最大化 Σscore，未知字单字成 `<unk>`、罚分 min_score−10、连续 unk 合并），
  再用 model_vocab_id 列映射到模型 id（-1 的 piece 不在合并词表，编码时按 UNK=1）。
  解码 = 模型 id 经 target TSV 的 model_vocab_id 反查 piece，拼接后 ▁→空格。
- 验证：纯 Python Viterbi 原型（只读 TSV）与官方 SentencePiece 在 20 句上
  **全部一致**（双向各 5 句翻译句 + 5 句压力句：数字日期/小数、中英混排、
  全角字符、多空格、emoji 未知字）。明细见 probe_results.json
  `tokenizer_comparison`。
- 备选资产 tokenizer.json（合并词表 65001 条、顺序即模型 id、含 score）也可
  直接 Viterbi，但与 source.spm 路径在 zh-en 压力句上 **8/10** 一致
  （句首数字/全角拉丁时选了英文侧 piece），且其 `model.unk_id=2` 与实际
  `<unk>`=1 不符（导出瑕疵）。**推荐 TSV 路径**，tokenizer.json 仅作参考。
- 规范化风险：`nmt_nfkc` 的 precompiled_charsmap 为 237,538 字节，与标准
  NFKC 不完全等价；原型用 unicodedata NFKC 在 20 句（含全角）上一致，
  Java 用 `java.text.Normalizer` NFKC 为对应实现，但生僻符号/兼容字符可能
  与官方编码分叉，须在 Java 落地时用同一批用例回归，必要时导出 charsmap
  差异表。未知字无 byte_fallback，emoji 等直接变 `<unk>`，信息丢失不可恢复。

## 风险与待办

1. **质量上限**：2020 年 OPUS-MT 小模型，否定/冠词/标点缺陷实测存在；
   长句、领域文本、口语未测。产品定位应为「离线可用」而非高质量翻译；
   如需更好质量须另评更大模型（体积/延迟代价）。
2. **体积**：双向约 230 MB 打包量，对移动端偏大；可按需下载单方向、
   或评估 merged/with_past 图 + KV cache 换延迟（体积相近），
   或 q4 变体（decoder_q4 约 150 MB 反而更大，不划算；fp16 更大）。
3. **延迟未在目标机验证**：云端共享 CPU 数据仅量级参考；Android
   ONNX Runtime（NNAPI/XNNPACK）线程与量化算子支持须真机实测，
   尤其 QInt8 动态量化 MatMul 在 ARM 上的实际加速与兼容性。
4. **许可证口径**：en→zh 模型卡 apache-2.0 与原始发布 CC-BY-4.0 冲突，
   已按从严 CC-BY-4.0 建议处理，发布前法务确认并做署名。
5. **规范化分叉**：nmt_nfkc vs Java NFKC 的长尾差异（见上）。
6. 探针未测：超长输入（max_position 512）、空输入、纯标点、繁体中文输入
   zh→en、en→zh 繁体输出（`>>cmn_Hant<<`）等边界，落地时补测。
