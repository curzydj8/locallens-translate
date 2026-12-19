# 模型指南

探针依据：`MODEL_EVALUATION.md`（翻译）、`OCR_PROBE.md`（OCR）、
`tools/probe_translate.py`、`probe/ocr_probe.py`。本文记录 Android 落地参数。

## 翻译：OPUS-MT ONNX INT8 双向

| 项 | zh→en | en→zh |
|---|---|---|
| 上游 | Helsinki-NLP/opus-mt-zh-en | Helsinki-NLP/opus-mt-en-zh |
| ONNX 导出 | Xenova/opus-mt-zh-en@39d480d | Xenova/opus-mt-en-zh@046f55a |
| encoder | 52,899,742 B | 52,899,742 B |
| decoder（非 merged、无 past） | 59,842,102 B | 59,842,102 B |
| 量化 | 动态 INT8 权重（per-channel、reduce_range、QInt8） | 同 |
| 许可 | CC-BY-4.0 | 按 CC-BY-4.0 从严（见 LICENSES） |

- 架构 MarianMT 6+6 层、d_model=512、词表 65001、max_position=512。
- 特殊 token（模型 id）：EOS `</s>`=0、UNK `<unk>`=1、PAD `<pad>`=65000、
  decoder_start=65000。en→zh 句首必须前置语言 token `>>cmn_Hans<<`（id=5），
  探针对照实验已证去掉会变差。
- ONNX 接口：encoder 输入 `input_ids`/`attention_mask`（int64），
  输出 `last_hidden_state` [1, src, 512]；decoder 输入 `input_ids`、
  `encoder_attention_mask`、`encoder_hidden_states`，只请求 `logits` 输出
  （跳过 present.* KV 张量拷贝）。贪心解码，每步重算全序列（无 KV cache），
  上限 96 token，遇 EOS 停；argmax 排除 PAD（bad_words_ids=[65000] 取次优）。
  generation_config 的 beam（zh-en 6 / en-zh 4）未采用：探针实测 beam
  未修复主要质量缺陷且实现复杂，首版贪心。
- 长文本：按换行/句末标点分段，单段 ≤180 字符（过长句按逗号/空格再切），
  逐段翻译拼接。

### Tokenizer（纯 Java）

- SentencePiece **UNIGRAM**（非 BPE），piece_size=32000，max piece 长度 16，
  无 byte_fallback。资产为探针导出的 `source_pieces.tsv` / `target_pieces.tsv`
  （列：spm_id、piece、score、type、model_vocab_id；约 1.25 MB/份）。
  **spm id 与模型 id 不是恒等映射**（合并词表重排），必须经 model_vocab_id 列映射；
  model_vocab_id=-1 的 piece 编码时按 UNK=1。
- 编码：NFKC 规范化（`java.text.Normalizer`）+ 空白折叠 + 前置 ▁（U+2581）+
  空格转 ▁ + unigram Viterbi（最大化 Σscore）；未知字单字成 UNK，
  罚分 min_score−10，连续 UNK 合并。未知字按完整码点跳过（不拆代理对）。
- 解码：模型 id 经 target TSV 反查 piece，拼接后 ▁→空格、去首尾空白；
  EOS/PAD 跳过，UNK 显示为 �。
- 验证：同一算法的 Python 原型与官方 SentencePiece 编码 20/20 句一致
  （含数字、全角、多空格、emoji 压力句）。
- 风险：`nmt_nfkc` 预编译字符映射（237,538 B）与标准 NFKC 不完全等价，
  生僻兼容字符可能与官方编码分叉；emoji 等未知字变 UNK 后信息不可恢复。

### 已知质量缺陷（探针实测，不粉饰）

2020 年小模型上限：zh→en 出现否定丢失（「不贵」→"expensive" 语义反转）、
冠词错误（"a offline"）、主语漂移；en→zh 缺句末标点、半角逗号、偶有不完整句。
定位为「离线可用」，非高质量翻译。

## OCR：PP-OCRv4 mobile ONNX

| 文件 | 字节 | 说明 |
|---|---:|---|
| det.onnx | 4,745,517 | DBNet，输入 `x` [N,3,H,W]，输出概率图 [N,1,H,W] |
| rec.onnx | 10,857,958 | CRNN，输入 [N,3,48,W]，输出 [N,T,6625] |
| ppocr_keys_v4.txt | 26,250 | 字典 6623 字（6625 = blank + 字典 + 空格） |

来源 RapidOCR `rapidocr-onnxruntime 1.4.4` wheel，Apache-2.0。
方向分类 cls 模型未打包（屏幕/拍照水平文字为主；倒置文字未处理）。

### 预处理（与探针一致）

- 通道序 **BGR**，归一化 `(x/255 − 0.5) / 0.5`，NCHW float。
- det 输入：长边上限 960（探针建议 960–1280），等比缩放后边长取 32 倍数。
- rec 输入：行图裁剪后 resize 到高 48、宽按比例（下限 16、上限 1280）；
  窄框（宽高比 <1.5）先旋转 -90°。

### 后处理（轴对齐简化版，与探针差异须知）

探针 Python 用 OpenCV：概率图阈值 0.3 → 轮廓 → minAreaRect **旋转框** →
框内平均分过滤（<0.5 丢弃）→ unclip 扩张（dist=area×1.6/perimeter）→
透视裁剪 → CTC 贪心。6/6 行识别正确。

Android 实现（无 OpenCV）简化为：

1. 阈值 0.3 + 2×2 膨胀（向右/下 1px）；
2. 8 邻域连通域 → **轴对齐包围框**，短边 <3px 或像素数 <10 丢弃；
3. 框分数 = 连通域像素平均概率（探针为旋转矩形内平均），<0.5 丢弃；
4. 同行碎框合并：纵向重叠 > 半高且横向间隙 < 行高时合并
   （汉字笔画间隙断开的补救；可能误合并紧邻的双列文字）；
5. unclip 矩形扩张（同探针公式）→ 映射回原图坐标；
6. 矩形裁剪（非透视）→ rec → CTC 贪心（去 blank、折叠重复）。

影响：水平文字与探针接近；倾斜、透视、弯曲、竖排文字框偏大且识别率下降。
后续如需旋转框，须自研凸包+最小外接矩形+透视变换或引入 OpenCV AAR
（体积/许可证另行核查，默认不引入）。

## 运行时

ONNX Runtime Android 1.32.0，CPU EP，intra-op 线程 min(4, 核数)、inter-op 1。
NNAPI/XNNPACK EP 未启用（真机收益与 INT8 算子兼容性待测）。
遥测：代码显式 `setTelemetry(false)`，且 AAR manifest 未合并、APK 无网络权限，
双重保证无外联（见 `OFFLINE_VERIFICATION.md`）。
