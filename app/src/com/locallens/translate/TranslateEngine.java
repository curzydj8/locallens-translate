package com.locallens.translate;

import android.content.Context;
import android.util.Log;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import java.io.IOException;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * OPUS-MT（MarianMT）ONNX INT8 翻译引擎，纯离线、CPU 推理。
 * encoder 一次前向 + decoder 非 merged 图逐步贪心解码（每步重算全序列、无 KV cache，
 * 接口最简；只请求 logits 输出，跳过 present.* 张量拷贝）。
 * 内存考虑：同一时刻只常驻一个方向的双 session，切换方向时先释放旧方向。
 * 所有方法应在后台线程调用；translate 内部同步串行化。
 */
public final class TranslateEngine {
    private static final String TAG = "LocalLens";
    /** 单段最大生成 token 数（探针上限 96）。 */
    public static final int MAX_GEN_TOKENS = 96;
    /** 长文本分段的单段字符上限，避免源序列过长（模型 max_position=512）。 */
    static final int MAX_SEGMENT_CHARS = 180;

    public enum Direction {
        ZH_EN("zh-en"),
        EN_ZH("en-zh");
        public final String id;
        Direction(String id) { this.id = id; }
    }

    public static final class Result {
        public final String text;
        public final long elapsedMs;
        public final int segments;
        Result(String text, long elapsedMs, int segments) {
            this.text = text;
            this.elapsedMs = elapsedMs;
            this.segments = segments;
        }
    }

    private final Context appContext;
    private final ModelStore modelStore;
    private OrtEnvironment env;
    private OrtSession encoder;
    private OrtSession decoder;
    private Tokenizer sourceTokenizer;
    private Tokenizer targetTokenizer;
    private Direction loadedDirection;
    private boolean closed = false;

    public TranslateEngine(Context context, ModelStore modelStore) {
        this.appContext = context.getApplicationContext();
        this.modelStore = modelStore;
    }

    private OrtEnvironment env() {
        if (env == null) {
            env = OrtEnvironment.getEnvironment();
            try {
                env.setTelemetry(false); // 明确关闭遥测（且 APK 无 INTERNET 权限）
            } catch (Exception ignored) {
                // 旧版 API 无此方法时忽略；无网络权限是硬保证
            }
            Log.i(TAG, "ORT 版本 " + env.getVersion());
        }
        return env;
    }

    private OrtSession.SessionOptions sessionOptions() throws OrtException {
        OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
        int cores = Runtime.getRuntime().availableProcessors();
        opts.setIntraOpNumThreads(Math.max(1, Math.min(4, cores)));
        opts.setInterOpNumThreads(1);
        return opts;
    }

    /** 按需加载某方向模型（复制 assets→filesDir + 建 session + 读词表）。 */
    private synchronized void ensureLoaded(Direction dir) throws IOException, OrtException {
        if (closed) throw new IllegalStateException("引擎已释放");
        if (loadedDirection == dir && encoder != null) return;
        closeSessionsLocked(); // 释放另一方向，控制常驻内存
        long t0 = System.currentTimeMillis();
        String encAsset = dir == Direction.ZH_EN
                ? ModelStore.ZH_EN_ENCODER : ModelStore.EN_ZH_ENCODER;
        String decAsset = dir == Direction.ZH_EN
                ? ModelStore.ZH_EN_DECODER : ModelStore.EN_ZH_DECODER;
        String encPath = modelStore.ensureModelFile(encAsset);
        String decPath = modelStore.ensureModelFile(decAsset);
        sourceTokenizer = Tokenizer.load(appContext,
                "models/translation/" + dir.id + "/source_pieces.tsv");
        targetTokenizer = Tokenizer.load(appContext,
                "models/translation/" + dir.id + "/target_pieces.tsv");
        try (OrtSession.SessionOptions opts = sessionOptions()) {
            encoder = env().createSession(encPath, opts);
            decoder = env().createSession(decPath, opts);
        }
        loadedDirection = dir;
        Log.i(TAG, "翻译模型已加载 " + dir.id + " 耗时"
                + (System.currentTimeMillis() - t0) + "ms");
    }

    /** 翻译整段文本（自动按句/长度分段，逐段翻译后拼接）。 */
    public synchronized Result translate(String text, Direction dir)
            throws IOException, OrtException {
        long t0 = System.currentTimeMillis();
        ensureLoaded(dir);
        List<String> segments = splitSegments(text);
        StringBuilder out = new StringBuilder();
        for (String seg : segments) {
            if (seg.trim().isEmpty()) continue;
            String translated = translateSegment(seg.trim(), dir);
            if (out.length() > 0) out.append(dir == Direction.ZH_EN ? " " : "");
            out.append(translated);
        }
        long elapsed = System.currentTimeMillis() - t0;
        Log.i(TAG, "翻译完成 " + dir.id + " 段数=" + segments.size()
                + " 耗时=" + elapsed + "ms");
        return new Result(out.toString().trim(), elapsed, segments.size());
    }

    /** 单段贪心解码。 */
    private String translateSegment(String text, Direction dir) throws OrtException {
        List<Integer> srcIds = new ArrayList<>();
        if (dir == Direction.EN_ZH) {
            srcIds.add(Tokenizer.LANG_TOKEN_CMN_HANS); // >>cmn_Hans<< 必须前置
        }
        srcIds.addAll(sourceTokenizer.encodeToModelIds(text));
        srcIds.add(Tokenizer.EOS);

        long[][] inputIds = new long[1][srcIds.size()];
        long[][] attnMask = new long[1][srcIds.size()];
        for (int i = 0; i < srcIds.size(); i++) {
            inputIds[0][i] = srcIds.get(i);
            attnMask[0][i] = 1L;
        }

        OrtEnvironment e = env();
        try (OnnxTensor inTensor = OnnxTensor.createTensor(e, inputIds);
             OnnxTensor maskTensor = OnnxTensor.createTensor(e, attnMask)) {
            Map<String, OnnxTensor> encInputs = new HashMap<>();
            encInputs.put("input_ids", inTensor);
            encInputs.put("attention_mask", maskTensor);
            try (OrtSession.Result encResult = encoder.run(encInputs)) {
                OnnxTensor hidden = (OnnxTensor) encResult.get(0);
                List<Integer> outIds = new ArrayList<>();
                outIds.add(Tokenizer.PAD); // decoder_start = PAD = 65000
                for (int step = 0; step < MAX_GEN_TOKENS; step++) {
                    long[][] decIds = new long[1][outIds.size()];
                    for (int i = 0; i < outIds.size(); i++) decIds[0][i] = outIds.get(i);
                    int next;
                    try (OnnxTensor decTensor = OnnxTensor.createTensor(e, decIds)) {
                        Map<String, OnnxTensor> decInputs = new HashMap<>();
                        decInputs.put("input_ids", decTensor);
                        decInputs.put("encoder_attention_mask", maskTensor);
                        decInputs.put("encoder_hidden_states", hidden);
                        try (OrtSession.Result decResult = decoder.run(
                                decInputs, Collections.singleton("logits"))) {
                            OnnxTensor logits = (OnnxTensor) decResult.get(0);
                            FloatBuffer fb = logits.getFloatBuffer();
                            int vocab = 65001;
                            int offset = (outIds.size() - 1) * vocab;
                            next = argmaxExcludingPad(fb, offset, vocab);
                        }
                    }
                    outIds.add(next);
                    if (next == Tokenizer.EOS) break;
                }
                return targetTokenizer.decode(outIds.subList(1, outIds.size()));
            }
        }
    }

    /** argmax，并排除 PAD（generation_config bad_words_ids=[65000]，取次优）。 */
    private static int argmaxExcludingPad(FloatBuffer fb, int offset, int vocab) {
        int best = 0;
        float bestVal = -Float.MAX_VALUE;
        for (int i = 0; i < vocab; i++) {
            if (i == Tokenizer.PAD) continue;
            float v = fb.get(offset + i);
            if (v > bestVal) {
                bestVal = v;
                best = i;
            }
        }
        return best;
    }

    /**
     * 长文本分段：先按换行与句末标点切句，再把过长句按逗号/空格/硬切到上限内。
     * 保证每段源 token 数远低于模型位置上限。
     */
    static List<String> splitSegments(String text) {
        List<String> sentences = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            cur.append(c);
            if (c == '\n' || c == '。' || c == '！' || c == '？'
                    || c == '.' || c == '!' || c == '?') {
                sentences.add(cur.toString());
                cur.setLength(0);
            }
        }
        if (cur.length() > 0) sentences.add(cur.toString());

        List<String> out = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        for (String s : sentences) {
            String piece = s.trim();
            if (piece.isEmpty()) continue;
            while (piece.length() > MAX_SEGMENT_CHARS) {
                int cut = piece.lastIndexOf('，', MAX_SEGMENT_CHARS);
                if (cut < MAX_SEGMENT_CHARS / 2) cut = piece.lastIndexOf(',', MAX_SEGMENT_CHARS);
                if (cut < MAX_SEGMENT_CHARS / 2) cut = piece.lastIndexOf(' ', MAX_SEGMENT_CHARS);
                if (cut < MAX_SEGMENT_CHARS / 2) cut = MAX_SEGMENT_CHARS;
                else cut = cut + 1;
                if (buf.length() > 0) {
                    out.add(buf.toString());
                    buf.setLength(0);
                }
                out.add(piece.substring(0, cut).trim());
                piece = piece.substring(cut).trim();
            }
            if (buf.length() + piece.length() > MAX_SEGMENT_CHARS && buf.length() > 0) {
                out.add(buf.toString());
                buf.setLength(0);
            }
            if (buf.length() > 0) buf.append(' ');
            buf.append(piece);
        }
        if (buf.length() > 0) out.add(buf.toString());
        if (out.isEmpty() && !text.trim().isEmpty()) out.add(text.trim());
        return out;
    }

    /** 自动判语：含汉字判中文→英文，否则英文→中文。 */
    public static Direction detectDirection(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) return Direction.ZH_EN;
        }
        return Direction.EN_ZH;
    }

    private void closeSessionsLocked() {
        try { if (encoder != null) encoder.close(); } catch (Exception ignored) {}
        try { if (decoder != null) decoder.close(); } catch (Exception ignored) {}
        encoder = null;
        decoder = null;
        loadedDirection = null;
    }

    /** 释放全部 session（Activity 退出时调用）。 */
    public synchronized void close() {
        closed = true;
        closeSessionsLocked();
    }
}
