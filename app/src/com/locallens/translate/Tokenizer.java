package com.locallens.translate;

import android.content.Context;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 纯 Java SentencePiece UNIGRAM 分词器。
 * 词表来自探针导出的 pieces TSV（列：spm_id、piece、score、type、model_vocab_id），
 * 编码 = NFKC 规范化 + 空白折叠 + 前置 ▁ + unigram Viterbi（最大化 Σscore），
 * 未知字单字成 UNK（罚分 min_score-10，连续 UNK 合并），与探针 Python 原型一致，
 * 该原型已验证与官方 SentencePiece 编码 20/20 句一致。
 * 注意 nmt_nfkc 预编译字符映射与标准 NFKC 长尾可能分叉（见 docs/MODEL_GUIDE.md）。
 */
public final class Tokenizer {
    public static final int EOS = 0;
    public static final int UNK = 1;
    public static final int PAD = 65000;
    /** en→zh 句首语言 token >>cmn_Hans<< 的模型 id。 */
    public static final int LANG_TOKEN_CMN_HANS = 5;

    private static final char SPACE_MARK = '▁'; // U+2581

    private static final class Piece {
        final float score;
        final int modelId;
        Piece(float score, int modelId) {
            this.score = score;
            this.modelId = modelId;
        }
    }

    private final Map<String, Piece> pieces = new HashMap<>();
    private final Map<Integer, String> idToPiece = new HashMap<>();
    private int maxPieceLen = 0;
    private float unkScore = 0f;

    private Tokenizer() {}

    /** 从 assets 的 TSV 加载词表。source=true 时建编码表，否则建解码反查表（两者都建，体积小）。 */
    public static Tokenizer load(Context context, String assetPath) throws IOException {
        Tokenizer tk = new Tokenizer();
        float minScore = Float.MAX_VALUE;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                context.getAssets().open(assetPath), StandardCharsets.UTF_8))) {
            String line = br.readLine(); // 表头
            while ((line = br.readLine()) != null) {
                if (line.isEmpty()) continue;
                String[] cols = line.split("\t", -1);
                if (cols.length < 5) continue;
                String piece = cols[1];
                float score = Float.parseFloat(cols[2]);
                String type = cols[3];
                int modelId = Integer.parseInt(cols[4]);
                if (!"NORMAL".equals(type)) continue;
                tk.pieces.put(piece, new Piece(score, modelId));
                if (modelId >= 0 && !tk.idToPiece.containsKey(modelId)) {
                    tk.idToPiece.put(modelId, piece);
                }
                if (piece.length() > tk.maxPieceLen) tk.maxPieceLen = piece.length();
                if (score < minScore) minScore = score;
            }
        }
        tk.unkScore = minScore - 10f; // SentencePiece kUnkPenalty
        return tk;
    }

    /** 规范化：NFKC + 空白折叠去首尾 + 前置 ▁ + 空格转 ▁。 */
    static String normalize(String text) {
        String nfkc = Normalizer.normalize(text, Normalizer.Form.NFKC);
        StringBuilder sb = new StringBuilder(nfkc.length() + 1);
        sb.append(SPACE_MARK);
        boolean lastWasSpace = true; // 跳过首部空白
        for (int i = 0; i < nfkc.length(); i++) {
            char c = nfkc.charAt(i);
            if (Character.isWhitespace(c) || c == '　') {
                if (!lastWasSpace) {
                    sb.append(SPACE_MARK);
                    lastWasSpace = true;
                }
            } else {
                sb.append(c);
                lastWasSpace = false;
            }
        }
        // 去掉尾部多余的 ▁（但保留至少一个）
        while (sb.length() > 1 && sb.charAt(sb.length() - 1) == SPACE_MARK) {
            sb.deleteCharAt(sb.length() - 1);
        }
        return sb.toString();
    }

    /**
     * 编码为模型 id 序列（不含 EOS/语言 token，由调用方拼接）。
     * Viterbi 在 char 下标上推进，未知字按完整码点跳过，避免拆开代理对。
     */
    public List<Integer> encodeToModelIds(String text) {
        String s = normalize(text);
        int n = s.length();
        double[] best = new double[n + 1];
        int[] prev = new int[n + 1];
        int[] pieceModelId = new int[n + 1]; // 到达该位置所用 piece 的模型 id，-2 表示 UNK
        boolean[] reached = new boolean[n + 1];
        reached[0] = true;
        for (int i = 0; i < n; i++) {
            if (!reached[i]) continue;
            boolean matched = false;
            int maxJ = Math.min(n, i + maxPieceLen);
            for (int j = i + 1; j <= maxJ; j++) {
                Piece p = pieces.get(s.substring(i, j));
                if (p != null) {
                    matched = true;
                    double cand = best[i] + p.score;
                    if (!reached[j] || cand > best[j]) {
                        reached[j] = true;
                        best[j] = cand;
                        prev[j] = i;
                        pieceModelId[j] = p.modelId;
                    }
                }
            }
            if (!matched) {
                int step = Character.charCount(s.codePointAt(i));
                int j = i + step;
                double cand = best[i] + unkScore;
                if (!reached[j] || cand > best[j]) {
                    reached[j] = true;
                    best[j] = cand;
                    prev[j] = i;
                    pieceModelId[j] = -2;
                }
            }
        }
        // 回溯
        List<Integer> reversed = new ArrayList<>();
        int pos = n;
        while (pos > 0) {
            reversed.add(pieceModelId[pos]);
            pos = prev[pos];
        }
        List<Integer> out = new ArrayList<>();
        boolean lastWasUnk = false;
        for (int i = reversed.size() - 1; i >= 0; i--) {
            int id = reversed.get(i);
            if (id == -2 || id < 0) { // 未知字或不在合并词表的 piece → UNK
                if (!lastWasUnk) out.add(UNK);
                lastWasUnk = true;
            } else {
                out.add(id);
                lastWasUnk = false;
            }
        }
        return out;
    }

    /** 解码模型 id 序列为文本（跳过 EOS/PAD，▁ 还原为空格）。 */
    public String decode(List<Integer> modelIds) {
        StringBuilder sb = new StringBuilder();
        for (int id : modelIds) {
            if (id == EOS || id == PAD) continue;
            if (id == UNK) {
                sb.append('�');
                continue;
            }
            String piece = idToPiece.get(id);
            if (piece != null) sb.append(piece);
        }
        return sb.toString().replace(SPACE_MARK, ' ').trim();
    }
}
