package com.locallens.translate;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.util.Log;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * PP-OCRv4（RapidOCR 模型）ONNX OCR 引擎，纯离线。
 * det：DBNet 概率图 → 阈值 0.3 → 连通域 → 轴对齐框（简化版，见下）；
 * rec：裁剪行图 resize 到高 48 → CTC 贪心解码（字典 ppocr_keys_v4.txt 6623 字，
 * 类别数 6625 = blank + 字典 + 空格）。
 * 预处理与探针 Python 实现一致：通道序 BGR、归一化 (x/255-0.5)/0.5。
 *
 * 与探针的差异（有意简化，须知）：探针用 OpenCV minAreaRect 旋转框 + 透视裁剪；
 * 本实现用轴对齐框 + 矩形裁剪。水平文字效果接近；倾斜/透视文字的框会偏大、
 * 识别率下降。unclip 用矩形扩张近似（扩张量 area*1.6/perimeter，与探针同公式）。
 */
public final class OcrEngine {
    private static final String TAG = "LocalLens";
    /** det 输入长边上限（探针建议 960–1280，取 960 控延迟）。 */
    static final int DET_MAX_SIDE = 960;
    private static final float DET_THRESHOLD = 0.3f;
    private static final float BOX_SCORE_THRESHOLD = 0.5f;
    private static final int REC_HEIGHT = 48;
    private static final int REC_MAX_WIDTH = 1280;

    public static final class Line {
        public final Rect box;       // 原图坐标系轴对齐框
        public final String text;
        public final float detScore;
        public final float recConf;
        Line(Rect box, String text, float detScore, float recConf) {
            this.box = box;
            this.text = text;
            this.detScore = detScore;
            this.recConf = recConf;
        }
    }

    public static final class Result {
        public final List<Line> lines;
        public final long detMs;
        public final long recMs;
        public final long totalMs;
        Result(List<Line> lines, long detMs, long recMs, long totalMs) {
            this.lines = lines;
            this.detMs = detMs;
            this.recMs = recMs;
            this.totalMs = totalMs;
        }
    }

    private final Context appContext;
    private final ModelStore modelStore;
    private OrtEnvironment env;
    private OrtSession detSession;
    private OrtSession recSession;
    private List<String> dict; // 6623 字，CTC 类别 = blank + dict + 空格
    private boolean closed = false;

    public OcrEngine(Context context, ModelStore modelStore) {
        this.appContext = context.getApplicationContext();
        this.modelStore = modelStore;
    }

    private synchronized void ensureLoaded() throws IOException, OrtException {
        if (closed) throw new IllegalStateException("引擎已释放");
        if (detSession != null) return;
        long t0 = System.currentTimeMillis();
        String detPath = modelStore.ensureModelFile(ModelStore.OCR_DET);
        String recPath = modelStore.ensureModelFile(ModelStore.OCR_REC);
        dict = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                appContext.getAssets().open("models/ocr/ppocr_keys_v4.txt"),
                StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                dict.add(line);
            }
        }
        env = OrtEnvironment.getEnvironment();
        try {
            env.setTelemetry(false);
        } catch (Exception ignored) {
        }
        OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
        int cores = Runtime.getRuntime().availableProcessors();
        opts.setIntraOpNumThreads(Math.max(1, Math.min(4, cores)));
        opts.setInterOpNumThreads(1);
        detSession = env.createSession(detPath, opts);
        recSession = env.createSession(recPath, opts);
        opts.close();
        Log.i(TAG, "OCR 模型已加载 字典=" + dict.size() + "字 耗时"
                + (System.currentTimeMillis() - t0) + "ms");
    }

    /** 对一张位图做 OCR（检测+逐行识别）。后台线程调用，内部串行化。 */
    public synchronized Result recognize(Bitmap bitmap) throws IOException, OrtException {
        ensureLoaded();
        long t0 = System.currentTimeMillis();
        List<ScoredBox> boxes = detect(bitmap);
        long detMs = System.currentTimeMillis() - t0;
        Log.i(TAG, "OCR det 完成 框数=" + boxes.size() + " det=" + detMs + "ms");
        long recStart = System.currentTimeMillis();
        List<Line> lines = new ArrayList<>();
        for (ScoredBox sb : boxes) {
            Rect r = clamp(sb.box, bitmap.getWidth(), bitmap.getHeight());
            if (r.width() < 4 || r.height() < 4) continue;
            Bitmap crop = Bitmap.createBitmap(bitmap, r.left, r.top, r.width(), r.height());
            try {
                RecOutput ro = recognizeLine(crop);
                if (!ro.text.trim().isEmpty()) {
                    lines.add(new Line(r, ro.text.trim(), sb.score, ro.conf));
                }
            } finally {
                crop.recycle();
            }
        }
        long recMs = System.currentTimeMillis() - recStart;
        long total = System.currentTimeMillis() - t0;
        Log.i(TAG, "OCR 完成 行数=" + lines.size() + " det=" + detMs
                + "ms rec=" + recMs + "ms 总=" + total + "ms");
        return new Result(lines, detMs, recMs, total);
    }

    private static final class ScoredBox {
        final Rect box;
        final float score;
        ScoredBox(Rect box, float score) {
            this.box = box;
            this.score = score;
        }
    }

    /** DB 检测：缩放（长边≤960、边长 32 倍数）→ 概率图 → 连通域轴对齐框。 */
    private List<ScoredBox> detect(Bitmap bitmap) throws OrtException {
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        float scale = Math.min(1f, (float) DET_MAX_SIDE / Math.max(w, h));
        int rw = Math.max(32, Math.round(w * scale / 32f) * 32);
        int rh = Math.max(32, Math.round(h * scale / 32f) * 32);
        Bitmap scaled = Bitmap.createScaledBitmap(bitmap, rw, rh, true);
        float[] prob;
        try {
            FloatBuffer input = bitmapToTensor(scaled);
            try (OnnxTensor tensor = OnnxTensor.createTensor(env, input,
                    new long[]{1, 3, rh, rw})) {
                Map<String, OnnxTensor> inputs = new HashMap<>();
                inputs.put("x", tensor);
                try (OrtSession.Result result = detSession.run(inputs)) {
                    FloatBuffer out = ((OnnxTensor) result.get(0)).getFloatBuffer();
                    prob = new float[rw * rh];
                    out.get(prob);
                }
            }
        } finally {
            if (scaled != bitmap) scaled.recycle();
        }

        // 阈值 + 2x2 膨胀（与探针 cv2.dilate 2x2 近似：向右/下扩张 1px）
        boolean[] mask = new boolean[rw * rh];
        for (int y = 0; y < rh; y++) {
            for (int x = 0; x < rw; x++) {
                if (prob[y * rw + x] > DET_THRESHOLD) {
                    mask[y * rw + x] = true;
                    if (x + 1 < rw) mask[y * rw + x + 1] = true;
                    if (y + 1 < rh) mask[(y + 1) * rw + x] = true;
                }
            }
        }

        // 连通域（迭代式洪泛，8 邻域）
        int[] label = new int[rw * rh];
        List<ScoredBox> boxes = new ArrayList<>();
        int[] stack = new int[rw * rh];
        int curLabel = 0;
        for (int i = 0; i < rw * rh; i++) {
            if (!mask[i] || label[i] != 0) continue;
            curLabel++;
            int sp = 0;
            stack[sp++] = i;
            label[i] = curLabel;
            int minX = rw, maxX = 0, minY = rh, maxY = 0;
            double scoreSum = 0;
            int count = 0;
            while (sp > 0) {
                int p = stack[--sp];
                int px = p % rw;
                int py = p / rw;
                if (px < minX) minX = px;
                if (px > maxX) maxX = px;
                if (py < minY) minY = py;
                if (py > maxY) maxY = py;
                scoreSum += prob[p];
                count++;
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        int nx = px + dx;
                        int ny = py + dy;
                        if (nx < 0 || ny < 0 || nx >= rw || ny >= rh) continue;
                        int np = ny * rw + nx;
                        if (mask[np] && label[np] == 0) {
                            label[np] = curLabel;
                            stack[sp++] = np;
                        }
                    }
                }
            }
            int bw = maxX - minX + 1;
            int bh = maxY - minY + 1;
            if (Math.min(bw, bh) < 3 || count < 10) continue;
            // 框分数：连通域像素平均概率（探针为旋转矩形内平均，简化差异见类注释）
            float score = (float) (scoreSum / count);
            if (score < BOX_SCORE_THRESHOLD) continue;
            boxes.add(new ScoredBox(new Rect(minX, minY, maxX + 1, maxY + 1), score));
        }

        boxes = mergeSameRow(boxes);

        // unclip 矩形扩张 + 映射回原图坐标
        List<ScoredBox> out = new ArrayList<>();
        float sx = (float) w / rw;
        float sy = (float) h / rh;
        for (ScoredBox sb : boxes) {
            Rect r = sb.box;
            float bw = r.width();
            float bh = r.height();
            float dist = bw * bh * 1.6f / (2f * (bw + bh));
            Rect expanded = new Rect(
                    Math.round((r.left - dist) * sx),
                    Math.round((r.top - dist) * sy),
                    Math.round((r.right + dist) * sx),
                    Math.round((r.bottom + dist) * sy));
            out.add(new ScoredBox(clamp(expanded, w, h), sb.score));
        }
        // 阅读序：按行（y 容差）再按 x
        Collections.sort(out, new Comparator<ScoredBox>() {
            @Override
            public int compare(ScoredBox a, ScoredBox b) {
                int rowTol = Math.max(a.box.height(), b.box.height()) / 2;
                if (Math.abs(a.box.top - b.box.top) > rowTol) {
                    return a.box.top - b.box.top;
                }
                return a.box.left - b.box.left;
            }
        });
        return out;
    }

    /** 同行相邻碎框合并（轴对齐简化下汉字笔画间隙可能断开时的补救）。 */
    private List<ScoredBox> mergeSameRow(List<ScoredBox> boxes) {
        if (boxes.size() < 2) return boxes;
        List<ScoredBox> sorted = new ArrayList<>(boxes);
        Collections.sort(sorted, new Comparator<ScoredBox>() {
            @Override
            public int compare(ScoredBox a, ScoredBox b) {
                if (a.box.top != b.box.top) return a.box.top - b.box.top;
                return a.box.left - b.box.left;
            }
        });
        List<ScoredBox> merged = new ArrayList<>();
        for (ScoredBox sb : sorted) {
            ScoredBox last = merged.isEmpty() ? null : merged.get(merged.size() - 1);
            if (last != null) {
                Rect a = last.box;
                Rect b = sb.box;
                int overlapY = Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top);
                int gapX = b.left - a.right;
                int refH = Math.max(a.height(), b.height());
                if (overlapY > refH / 2 && gapX >= -refH && gapX < refH) {
                    Rect union = new Rect(Math.min(a.left, b.left), Math.min(a.top, b.top),
                            Math.max(a.right, b.right), Math.max(a.bottom, b.bottom));
                    merged.set(merged.size() - 1,
                            new ScoredBox(union, Math.max(last.score, sb.score)));
                    continue;
                }
            }
            merged.add(sb);
        }
        return merged;
    }

    private static final class RecOutput {
        final String text;
        final float conf;
        RecOutput(String text, float conf) {
            this.text = text;
            this.conf = conf;
        }
    }

    /** 单行识别：resize 高 48（宽按比例、上限 1280）→ CTC 贪心。 */
    private RecOutput recognizeLine(Bitmap crop) throws OrtException {
        int cw = crop.getWidth();
        int ch = crop.getHeight();
        Bitmap work = crop;
        if (ch > 0 && (float) cw / ch < 1.5f) {
            // 竖排/窄框旋转 90°（与探针 np.rot90 对应）
            android.graphics.Matrix m = new android.graphics.Matrix();
            m.postRotate(-90);
            work = Bitmap.createBitmap(crop, 0, 0, cw, ch, m, true);
            cw = work.getWidth();
            ch = work.getHeight();
        }
        int rw = Math.max(16, Math.min(REC_MAX_WIDTH,
                Math.round((float) REC_HEIGHT * cw / Math.max(1, ch))));
        Bitmap scaled = Bitmap.createScaledBitmap(work, rw, REC_HEIGHT, true);
        try {
            FloatBuffer input = bitmapToTensor(scaled);
            try (OnnxTensor tensor = OnnxTensor.createTensor(env, input,
                    new long[]{1, 3, REC_HEIGHT, rw})) {
                Map<String, OnnxTensor> inputs = new HashMap<>();
                inputs.put("x", tensor);
                try (OrtSession.Result result = recSession.run(inputs)) {
                    FloatBuffer out = ((OnnxTensor) result.get(0)).getFloatBuffer();
                    int classes = dict.size() + 2; // blank + 字典 + 空格 = 6625
                    int steps = out.remaining() / classes;
                    StringBuilder sb = new StringBuilder();
                    double confSum = 0;
                    int confCount = 0;
                    int prev = -1;
                    for (int t = 0; t < steps; t++) {
                        int best = 0;
                        float bestVal = -Float.MAX_VALUE;
                        int base = t * classes;
                        for (int c = 0; c < classes; c++) {
                            float v = out.get(base + c);
                            if (v > bestVal) {
                                bestVal = v;
                                best = c;
                            }
                        }
                        if (best != prev && best != 0) {
                            if (best == classes - 1) {
                                sb.append(' ');
                            } else {
                                sb.append(dict.get(best - 1));
                            }
                            confSum += bestVal;
                            confCount++;
                        }
                        prev = best;
                    }
                    float conf = confCount > 0 ? (float) (confSum / confCount) : 0f;
                    return new RecOutput(sb.toString(), conf);
                }
            }
        } finally {
            if (scaled != work) scaled.recycle();
            if (work != crop) work.recycle();
        }
    }

    /** Bitmap → NCHW FloatBuffer，BGR 通道序，(x/255-0.5)/0.5 归一化（同探针）。 */
    private static FloatBuffer bitmapToTensor(Bitmap bitmap) {
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        int[] pixels = new int[w * h];
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h);
        ByteBuffer bb = ByteBuffer.allocateDirect(3 * w * h * 4);
        bb.order(ByteOrder.nativeOrder());
        FloatBuffer fb = bb.asFloatBuffer();
        int plane = w * h;
        for (int i = 0; i < plane; i++) {
            int p = pixels[i];
            fb.put(i, (((p & 0xFF) / 255f) - 0.5f) / 0.5f);            // B
            fb.put(plane + i, ((((p >> 8) & 0xFF) / 255f) - 0.5f) / 0.5f);  // G
            fb.put(2 * plane + i, ((((p >> 16) & 0xFF) / 255f) - 0.5f) / 0.5f); // R
        }
        fb.rewind();
        return fb;
    }

    private static Rect clamp(Rect r, int w, int h) {
        return new Rect(Math.max(0, r.left), Math.max(0, r.top),
                Math.min(w, r.right), Math.min(h, r.bottom));
    }

    /** 释放 session（Activity 退出时调用）。 */
    public synchronized void close() {
        closed = true;
        try { if (detSession != null) detSession.close(); } catch (Exception ignored) {}
        try { if (recSession != null) recSession.close(); } catch (Exception ignored) {}
        detSession = null;
        recSession = null;
    }
}
