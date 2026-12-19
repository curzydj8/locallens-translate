package com.locallens.translate;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * 模型文件管理：ONNX 模型打包在 APK assets 中（Stored 不压缩），
 * 首次使用时复制到 filesDir 并校验字节数；已存在且大小一致则跳过复制。
 * 按需复制（只复制当前方向/当前功能需要的模型），避免首次启动长时间等待。
 */
public final class ModelStore {
    private static final String TAG = "LocalLens";

    // assets 内模型路径常量（与 build.sh 的 assets 暂存布局一致）
    public static final String ZH_EN_ENCODER = "models/translation/zh-en/encoder.onnx";
    public static final String ZH_EN_DECODER = "models/translation/zh-en/decoder.onnx";
    public static final String EN_ZH_ENCODER = "models/translation/en-zh/encoder.onnx";
    public static final String EN_ZH_DECODER = "models/translation/en-zh/decoder.onnx";
    public static final String OCR_DET = "models/ocr/det.onnx";
    public static final String OCR_REC = "models/ocr/rec.onnx";

    // 期望字节数（探针阶段已与上游 SHA256 校验一致，见 model-assets/manifest.json）
    private static final Map<String, Long> EXPECTED_SIZE = new HashMap<>();
    static {
        EXPECTED_SIZE.put(ZH_EN_ENCODER, 52899742L);
        EXPECTED_SIZE.put(ZH_EN_DECODER, 59842102L);
        EXPECTED_SIZE.put(EN_ZH_ENCODER, 52899742L);
        EXPECTED_SIZE.put(EN_ZH_DECODER, 59842102L);
        EXPECTED_SIZE.put(OCR_DET, 4745517L);
        EXPECTED_SIZE.put(OCR_REC, 10857958L);
    }

    private final Context appContext;

    public ModelStore(Context context) {
        this.appContext = context.getApplicationContext();
    }

    /** 确保模型文件已落盘，返回 filesDir 下的绝对路径。应在后台线程调用。 */
    public synchronized String ensureModelFile(String assetPath) throws IOException {
        File dest = new File(appContext.getFilesDir(), assetPath);
        Long expected = EXPECTED_SIZE.get(assetPath);
        if (dest.isFile() && expected != null && dest.length() == expected) {
            return dest.getAbsolutePath(); // 已存在且大小一致，跳过复制
        }
        File parent = dest.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("无法创建模型目录: " + parent);
        }
        File tmp = new File(dest.getAbsolutePath() + ".tmp");
        long t0 = System.currentTimeMillis();
        try (InputStream in = appContext.getAssets().open(assetPath);
             FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[1 << 20];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.getFD().sync();
        }
        if (expected != null && tmp.length() != expected) {
            long got = tmp.length();
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("模型大小校验失败 " + assetPath
                    + " 期望=" + expected + " 实际=" + got);
        }
        if (dest.exists() && !dest.delete()) {
            throw new IOException("无法替换旧模型文件: " + dest);
        }
        if (!tmp.renameTo(dest)) {
            throw new IOException("模型文件落盘失败: " + dest);
        }
        Log.i(TAG, "模型已复制 " + assetPath + " " + dest.length() + "B 耗时"
                + (System.currentTimeMillis() - t0) + "ms");
        return dest.getAbsolutePath();
    }
}
