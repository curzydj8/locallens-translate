package com.locallens.translate;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * 译文叠加层：在预览/原图上绘制识别框与译文标签。
 * 坐标映射两种模式：FIT（结果页，原图 fitCenter 显示）与 FILL（实时预览，
 * 分析帧即预览画面尺寸，近似铺满）。支持「仅译文 / 原文+译文」两种标签模式。
 */
public final class OverlayView extends View {
    public static final class Item {
        public final Rect box;        // 源图坐标
        public final String original;
        public final String translated;
        public Item(Rect box, String original, String translated) {
            this.box = box;
            this.original = original;
            this.translated = translated;
        }
    }

    private final Paint boxPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint highlightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private List<Item> items = new ArrayList<>();
    private int srcWidth = 1;
    private int srcHeight = 1;
    private boolean fitMode = true;
    private boolean showOriginal = false;
    private int highlightIndex = -1;

    public OverlayView(Context context) {
        super(context);
        boxPaint.setStyle(Paint.Style.STROKE);
        boxPaint.setStrokeWidth(Ui.dp(context, 1.5f));
        boxPaint.setColor(Color.rgb(0xFB, 0xBC, 0x04)); // 琥珀色框，实景上醒目
        highlightPaint.setStyle(Paint.Style.STROKE);
        highlightPaint.setStrokeWidth(Ui.dp(context, 3));
        highlightPaint.setColor(Ui.COLOR_ACCENT);
        labelBgPaint.setColor(Color.argb(0xE6, 0x1A, 0x73, 0xE8));
        labelTextPaint.setColor(Color.WHITE);
        setClickable(false);
    }

    public void setItems(List<Item> newItems, int srcW, int srcH, boolean fit) {
        this.items = newItems != null ? newItems : new ArrayList<Item>();
        this.srcWidth = Math.max(1, srcW);
        this.srcHeight = Math.max(1, srcH);
        this.fitMode = fit;
        invalidate();
    }

    public void setShowOriginal(boolean show) {
        this.showOriginal = show;
        invalidate();
    }

    public void setHighlightIndex(int idx) {
        this.highlightIndex = idx;
        invalidate();
    }

    public void clear() {
        items = new ArrayList<>();
        highlightIndex = -1;
        invalidate();
    }

    /** 计算源图→视图的映射（缩放 + 偏移）。 */
    private float[] mapping() {
        float vw = getWidth();
        float vh = getHeight();
        float scale;
        float offsetX = 0;
        float offsetY = 0;
        if (fitMode) {
            scale = Math.min(vw / srcWidth, vh / srcHeight);
            offsetX = (vw - srcWidth * scale) / 2f;
            offsetY = (vh - srcHeight * scale) / 2f;
        } else {
            scale = Math.max(vw / srcWidth, vh / srcHeight);
            offsetX = (vw - srcWidth * scale) / 2f;
            offsetY = (vh - srcHeight * scale) / 2f;
        }
        return new float[]{scale, offsetX, offsetY};
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (items.isEmpty() || getWidth() == 0) return;
        float[] m = mapping();
        float scale = m[0];
        float ox = m[1];
        float oy = m[2];
        float pad = Ui.dp(getContext(), 4);
        for (int i = 0; i < items.size(); i++) {
            Item it = items.get(i);
            RectF r = new RectF(
                    it.box.left * scale + ox,
                    it.box.top * scale + oy,
                    it.box.right * scale + ox,
                    it.box.bottom * scale + oy);
            canvas.drawRect(r, i == highlightIndex ? highlightPaint : boxPaint);

            String label = showOriginal && it.original != null && !it.original.isEmpty()
                    ? it.original + "\n" + it.translated
                    : it.translated;
            if (label == null || label.isEmpty()) continue;
            // 标签字号随框高自适应，下限保证可读
            float textSize = Math.max(Ui.dp(getContext(), 11),
                    Math.min(Ui.dp(getContext(), 20), r.height() * 0.55f));
            labelTextPaint.setTextSize(textSize);
            String[] lines = label.split("\n");
            float maxW = 0;
            for (String ln : lines) {
                maxW = Math.max(maxW, labelTextPaint.measureText(ln));
            }
            float lineH = textSize * 1.25f;
            float labelW = Math.min(maxW + pad * 2, getWidth() - pad * 2);
            float labelH = lineH * lines.length + pad;
            float lx = Math.max(pad, Math.min(r.left, getWidth() - labelW - pad));
            float ly = r.top - labelH - pad;
            if (ly < pad) ly = Math.min(r.bottom + pad, getHeight() - labelH - pad);
            canvas.drawRoundRect(new RectF(lx, ly, lx + labelW, ly + labelH),
                    Ui.dp(getContext(), 4), Ui.dp(getContext(), 4), labelBgPaint);
            float ty = ly + pad / 2 + textSize;
            for (String ln : lines) {
                canvas.drawText(ln, lx + pad, ty, labelTextPaint);
                ty += lineH;
            }
        }
    }
}
