package com.locallens.translate;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * LocalLens Translate 主界面：首页文字翻译 / 镜头页（实时+拍照）/ 拍照结果页，
 * 单 Activity 三屏切换，程序化 UI（无 Compose/Gradle）。
 * 只呈现已实现功能：无语音、无账号、无收藏。全部推理本机离线完成，
 * APK 不声明 INTERNET 权限。
 *
 * 测试钩子（仅自动化实测用，正式使用不触发）：
 *   adb shell am start -n com.locallens.translate/.MainActivity \
 *       --es test_text "Hello world" --es test_dir en-zh
 *   adb shell am start ... --ez test_image true   （读应用外部目录 test_ocr.png）
 *   adb shell am start ... --es test_screen lens  （直达镜头页截图）
 * 结果以 LOCALLENS_TEST 前缀打 logcat。
 */
public final class MainActivity extends Activity {
    private static final String TAG = "LocalLens";
    private static final int REQ_CAMERA = 1001;
    private static final int REQ_PICK_IMAGE = 1002;
    /** 实时分析最小间隔（≤2fps 起，实际受推理耗时约束）。 */
    private static final long REALTIME_INTERVAL_MS = 500;

    private ModelStore modelStore;
    private TranslateEngine translateEngine;
    private OcrEngine ocrEngine;
    private final ExecutorService inferenceExecutor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    // 方向状态：默认 英语→中文（简体），自动判语开启时按输入内容判定
    private TranslateEngine.Direction direction = TranslateEngine.Direction.EN_ZH;
    private boolean autoDetect = true;
    private boolean showOriginal = false;

    // 首页控件
    private EditText inputEdit;
    private TextView outputText;
    private TextView homeStatus;
    private TextView homeSrcLabel;
    private TextView homeDstLabel;
    private Button autoChip;

    // 镜头页控件
    private TextureView previewView;
    private OverlayView lensOverlay;
    private TextView lensStatus;
    private TextView lensTitle;
    private TextView lensSrcLabel;
    private TextView lensDstLabel;
    private Button pauseButton;
    private Button realtimeModeChip;
    private Button cameraModeChip;
    private Button lensOnlyChip;
    private Button lensBothChip;
    private CameraController cameraController;
    private boolean lensVisible = false;
    private boolean realtimeMode = true;
    private boolean realtimePaused = false;
    private boolean analysisBusy = false;
    private String lastOcrSignature = "";
    /** 译文缓存（方向+原文 → 译文），实时去重与重复行复用。 */
    private final Map<String, String> translationCache =
            new LinkedHashMap<String, String>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> e) {
                    return size() > 256;
                }
            };

    // 结果页控件
    private ImageView resultImage;
    private OverlayView resultOverlay;
    private LinearLayout resultList;
    private TextView resultStatus;
    private Button resultOnlyChip;
    private Button resultBothChip;
    private Bitmap resultBitmap;
    private List<OverlayView.Item> resultItems = new ArrayList<>();
    private boolean resultFromLens = false;

    private View homeScreen;
    private View lensScreen;
    private View resultScreen;
    private FrameLayout rootFrame;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        modelStore = new ModelStore(this);
        translateEngine = new TranslateEngine(this, modelStore);
        ocrEngine = new OcrEngine(this, modelStore);

        rootFrame = new FrameLayout(this);
        homeScreen = buildHomeScreen();
        lensScreen = buildLensScreen();
        resultScreen = buildResultScreen();
        FrameLayout.LayoutParams full = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        rootFrame.addView(homeScreen, full);
        rootFrame.addView(lensScreen, full);
        rootFrame.addView(resultScreen, full);
        lensScreen.setVisibility(View.GONE);
        resultScreen.setVisibility(View.GONE);
        setContentView(rootFrame);
        refreshLanguageBars();

        handleTestHooks(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleTestHooks(intent);
    }

    // ---------------------------------------------------------------- 首页

    private View buildHomeScreen() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.COLOR_BG);
        root.setPadding(Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 20), Ui.dp(this, 12));

        LinearLayout titleRow = Ui.row(this);
        TextView title = Ui.text(this, "LocalLens 翻译", 20, Ui.COLOR_TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleRow.addView(title);
        View spacer = new View(this);
        titleRow.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1));
        TextView offline = Ui.text(this, "离线 · 本机推理", 12, Ui.COLOR_MUTED);
        titleRow.addView(offline);
        root.addView(titleRow, Ui.matchWrap());

        // 输入区
        LinearLayout inputCard = Ui.column(this);
        inputCard.setBackground(Ui.rounded(Ui.COLOR_PANEL, 16, this));
        inputCard.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 4));
        inputEdit = new EditText(this);
        inputEdit.setHint("翻译文字");
        inputEdit.setTextSize(22);
        inputEdit.setTextColor(Ui.COLOR_TEXT);
        inputEdit.setHintTextColor(Ui.COLOR_MUTED);
        inputEdit.setBackgroundColor(Color.TRANSPARENT);
        inputEdit.setGravity(Gravity.TOP);
        inputEdit.setMinHeight(Ui.dp(this, 48));
        inputCard.addView(inputEdit, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        LinearLayout inputTools = Ui.row(this);
        Button pasteBtn = Ui.textButton(this, "粘贴");
        pasteBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pasteFromClipboard(); }
        });
        Button clearBtn = Ui.textButton(this, "清空");
        clearBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                inputEdit.setText("");
                outputText.setText("");
                homeStatus.setText("");
            }
        });
        autoChip = Ui.chip(this, "自动检测语言", true);
        autoChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                autoDetect = !autoDetect;
                Ui.styleChip(MainActivity.this, autoChip, autoDetect);
                homeStatus.setText(autoDetect ? "已开启自动判语" : "手动方向：用 ⇄ 交换");
            }
        });
        inputTools.addView(pasteBtn);
        inputTools.addView(clearBtn);
        View sp2 = new View(this);
        inputTools.addView(sp2, new LinearLayout.LayoutParams(0, 1, 1));
        inputTools.addView(autoChip);
        inputCard.addView(inputTools, Ui.matchWrap());
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.1f);
        inputLp.topMargin = Ui.dp(this, 12);
        root.addView(inputCard, inputLp);

        // 译文区
        LinearLayout outputCard = Ui.column(this);
        outputCard.setBackground(Ui.rounded(Color.rgb(0xE8, 0xF0, 0xFE), 16, this));
        outputCard.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 4));
        ScrollView outputScroll = new ScrollView(this);
        outputText = Ui.text(this, "", 22, Ui.COLOR_TEXT);
        outputText.setTextIsSelectable(true);
        outputText.setMinHeight(Ui.dp(this, 40));
        outputScroll.addView(outputText);
        outputCard.addView(outputScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        LinearLayout outputTools = Ui.row(this);
        homeStatus = Ui.text(this, "", 12, Ui.COLOR_MUTED);
        outputTools.addView(homeStatus, Ui.weight(1));
        Button copyBtn = Ui.textButton(this, "复制译文");
        copyBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                copyToClipboard(outputText.getText().toString(), "译文已复制");
            }
        });
        outputTools.addView(copyBtn);
        outputCard.addView(outputTools, Ui.matchWrap());
        LinearLayout.LayoutParams outputLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        outputLp.topMargin = Ui.dp(this, 10);
        root.addView(outputCard, outputLp);

        // 语言条
        homeSrcLabel = Ui.text(this, "", 17, Ui.COLOR_TEXT);
        homeDstLabel = Ui.text(this, "", 17, Ui.COLOR_TEXT);
        root.addView(buildLanguageBar(homeSrcLabel, homeDstLabel), Ui.matchWrap());

        // 底部三入口：实时翻译 | 大圆翻译按钮 | 相机
        LinearLayout bottom = Ui.row(this);
        bottom.setGravity(Gravity.CENTER);
        bottom.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 4));
        bottom.addView(buildEntryButton("实时翻译", new View.OnClickListener() {
            @Override public void onClick(View v) { openLens(true); }
        }), Ui.weight(1));
        Button translateBtn = new Button(this);
        translateBtn.setText("翻译");
        translateBtn.setTextSize(18);
        translateBtn.setTextColor(Color.WHITE);
        translateBtn.setBackground(Ui.oval(Ui.COLOR_ACCENT));
        translateBtn.setAllCaps(false);
        translateBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doTranslate(); }
        });
        int circle = Ui.dp(this, 76);
        bottom.addView(translateBtn, new LinearLayout.LayoutParams(circle, circle));
        bottom.addView(buildEntryButton("相机", new View.OnClickListener() {
            @Override public void onClick(View v) { openLens(false); }
        }), Ui.weight(1));
        root.addView(bottom, Ui.matchWrap());
        return root;
    }

    /** 底部入口（小圆点图标 + 文字），只放已实现功能。 */
    private View buildEntryButton(String label, View.OnClickListener listener) {
        LinearLayout col = Ui.column(this);
        col.setGravity(Gravity.CENTER);
        col.setClickable(true);
        col.setOnClickListener(listener);
        View dot = new View(this);
        dot.setBackground(Ui.oval(Ui.COLOR_PANEL));
        int dotSize = Ui.dp(this, 44);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dotSize, dotSize);
        dotLp.gravity = Gravity.CENTER_HORIZONTAL;
        col.addView(dot, dotLp);
        TextView tv = Ui.text(this, label, 14, Ui.COLOR_TEXT);
        tv.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tvLp = Ui.matchWrap();
        tvLp.topMargin = Ui.dp(this, 4);
        col.addView(tv, tvLp);
        col.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
        return col;
    }

    /** 语言条：源语言 ⇄ 目标语言，点 ⇄ 交换方向（转手动）。 */
    private View buildLanguageBar(TextView srcLabel, TextView dstLabel) {
        LinearLayout bar = Ui.row(this);
        bar.setGravity(Gravity.CENTER);
        srcLabel.setGravity(Gravity.CENTER);
        dstLabel.setGravity(Gravity.CENTER);
        bar.addView(srcLabel, Ui.weight(1));
        Button swap = new Button(this);
        swap.setText("⇄");
        swap.setTextSize(18);
        swap.setTextColor(Ui.COLOR_ACCENT);
        swap.setBackground(Ui.oval(Ui.COLOR_PANEL));
        swap.setAllCaps(false);
        swap.setPadding(0, 0, 0, 0);
        int size = Ui.dp(this, 44);
        swap.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { swapDirection(); }
        });
        bar.addView(swap, new LinearLayout.LayoutParams(size, size));
        bar.addView(dstLabel, Ui.weight(1));
        bar.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6));
        return bar;
    }

    private void refreshLanguageBars() {
        String src = direction == TranslateEngine.Direction.EN_ZH ? "英语" : "中文（简体）";
        String dst = direction == TranslateEngine.Direction.EN_ZH ? "中文（简体）" : "英语";
        if (homeSrcLabel != null) homeSrcLabel.setText(src);
        if (homeDstLabel != null) homeDstLabel.setText(dst);
        if (lensSrcLabel != null) lensSrcLabel.setText(src);
        if (lensDstLabel != null) lensDstLabel.setText(dst);
    }

    private void swapDirection() {
        direction = direction == TranslateEngine.Direction.EN_ZH
                ? TranslateEngine.Direction.ZH_EN : TranslateEngine.Direction.EN_ZH;
        autoDetect = false;
        if (autoChip != null) Ui.styleChip(this, autoChip, false);
        String in = inputEdit.getText().toString();
        String out = outputText.getText().toString();
        if (!out.isEmpty()) {
            inputEdit.setText(out);
            outputText.setText(in);
        }
        refreshLanguageBars();
    }

    private void pasteFromClipboard() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null && cm.hasPrimaryClip()
                && cm.getPrimaryClip().getItemCount() > 0) {
            CharSequence text = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
            if (text != null && text.length() > 0) {
                inputEdit.setText(text);
                inputEdit.setSelection(text.length());
                return;
            }
        }
        Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show();
    }

    private void copyToClipboard(String text, String toast) {
        if (text == null || text.isEmpty()) {
            Toast.makeText(this, "没有可复制的内容", Toast.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("LocalLens", text));
            Toast.makeText(this, toast, Toast.LENGTH_SHORT).show();
        }
    }

    /** 首页翻译：自动判语或手动方向，后台线程推理，状态显示耗时。 */
    private void doTranslate() {
        final String text = inputEdit.getText().toString().trim();
        if (text.isEmpty()) {
            homeStatus.setText("请输入要翻译的文字");
            return;
        }
        if (autoDetect) {
            direction = TranslateEngine.detectDirection(text);
            refreshLanguageBars();
        }
        final TranslateEngine.Direction dir = direction;
        homeStatus.setText("翻译中…（首次需加载模型）");
        inferenceExecutor.execute(new Runnable() {
            @Override public void run() {
                try {
                    final TranslateEngine.Result r = translateEngine.translate(text, dir);
                    mainHandler.post(new Runnable() {
                        @Override public void run() {
                            outputText.setText(r.text);
                            homeStatus.setText("完成 · " + r.elapsedMs + " ms"
                                    + (r.segments > 1 ? " · " + r.segments + " 段" : "")
                                    + " · 离线");
                            Log.i(TAG, "LOCALLENS_TEST translate_result dir=" + dir.id
                                    + " ms=" + r.elapsedMs + " text=" + r.text);
                        }
                    });
                } catch (final Exception e) {
                    Log.e(TAG, "翻译失败", e);
                    mainHandler.post(new Runnable() {
                        @Override public void run() {
                            homeStatus.setText("翻译失败：" + e.getMessage());
                            Log.i(TAG, "LOCALLENS_TEST translate_error " + e);
                        }
                    });
                }
            }
        });
    }

    // ---------------------------------------------------------------- 镜头页

    private View buildLensScreen() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        previewView = new TextureView(this);
        root.addView(previewView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        lensOverlay = new OverlayView(this);
        root.addView(lensOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 顶部：返回 + 标题 + 方向
        LinearLayout top = Ui.row(this);
        top.setBackgroundColor(Color.argb(0x99, 0, 0, 0));
        top.setPadding(Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 16), Ui.dp(this, 10));
        Button back = new Button(this);
        back.setText("‹ 返回");
        back.setTextColor(Color.WHITE);
        back.setBackgroundColor(Color.TRANSPARENT);
        back.setAllCaps(false);
        back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { closeLens(); }
        });
        top.addView(back);
        lensTitle = Ui.text(this, "实时翻译", 17, Color.WHITE);
        lensTitle.setTypeface(Typeface.DEFAULT_BOLD);
        top.addView(lensTitle, Ui.weight(1));
        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        topLp.gravity = Gravity.TOP;
        root.addView(top, topLp);

        // 底部控制面板
        LinearLayout panel = Ui.column(this);
        panel.setBackgroundColor(Color.argb(0xCC, 0x11, 0x11, 0x11));
        panel.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 12));

        LinearLayout modeRow = Ui.row(this);
        modeRow.setGravity(Gravity.CENTER);
        realtimeModeChip = Ui.chip(this, "实时翻译", true);
        cameraModeChip = Ui.chip(this, "拍照翻译", false);
        realtimeModeChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setLensMode(true); }
        });
        cameraModeChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setLensMode(false); }
        });
        modeRow.addView(realtimeModeChip);
        View msp = new View(this);
        modeRow.addView(msp, new LinearLayout.LayoutParams(Ui.dp(this, 8), 1));
        modeRow.addView(cameraModeChip);
        panel.addView(modeRow, Ui.matchWrap());

        lensStatus = Ui.text(this, "", 12, Color.rgb(0xCC, 0xCC, 0xCC));
        lensStatus.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams statusLp = Ui.matchWrap();
        statusLp.topMargin = Ui.dp(this, 6);
        panel.addView(lensStatus, statusLp);

        // 语言条（深色面板上白字）
        lensSrcLabel = Ui.text(this, "", 16, Color.WHITE);
        lensDstLabel = Ui.text(this, "", 16, Color.WHITE);
        panel.addView(buildLanguageBar(lensSrcLabel, lensDstLabel), Ui.matchWrap());

        // 控制行：相册 | 快门 | 暂停/继续
        LinearLayout controls = Ui.row(this);
        controls.setGravity(Gravity.CENTER);
        Button albumBtn = new Button(this);
        albumBtn.setText("相册");
        albumBtn.setTextColor(Color.WHITE);
        albumBtn.setBackground(Ui.rounded(Color.rgb(0x33, 0x33, 0x33), 20, this));
        albumBtn.setAllCaps(false);
        albumBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pickImage(); }
        });
        controls.addView(albumBtn, Ui.weight(1));
        Button shutter = new Button(this);
        shutter.setText("拍照");
        shutter.setTextSize(15);
        shutter.setTextColor(Ui.COLOR_TEXT);
        shutter.setBackground(Ui.oval(Color.WHITE));
        shutter.setAllCaps(false);
        shutter.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { capturePhoto(); }
        });
        int shutterSize = Ui.dp(this, 72);
        LinearLayout.LayoutParams shutterLp =
                new LinearLayout.LayoutParams(shutterSize, shutterSize);
        shutterLp.leftMargin = Ui.dp(this, 16);
        shutterLp.rightMargin = Ui.dp(this, 16);
        controls.addView(shutter, shutterLp);
        pauseButton = new Button(this);
        pauseButton.setText("暂停");
        pauseButton.setTextColor(Color.WHITE);
        pauseButton.setBackground(Ui.rounded(Color.rgb(0x33, 0x33, 0x33), 20, this));
        pauseButton.setAllCaps(false);
        pauseButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                realtimePaused = !realtimePaused;
                pauseButton.setText(realtimePaused ? "继续" : "暂停");
                lensStatus.setText(realtimePaused ? "实时分析已暂停" : "实时分析中…");
            }
        });
        controls.addView(pauseButton, Ui.weight(1));
        panel.addView(controls, Ui.matchWrap());

        // 叠加显示切换：仅译文 / 原文+译文
        LinearLayout toggleRow = Ui.row(this);
        toggleRow.setGravity(Gravity.CENTER);
        lensOnlyChip = Ui.chip(this, "仅译文", true);
        lensBothChip = Ui.chip(this, "原文+译文", false);
        lensOnlyChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setShowOriginal(false); }
        });
        lensBothChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setShowOriginal(true); }
        });
        toggleRow.addView(lensOnlyChip);
        View tsp = new View(this);
        toggleRow.addView(tsp, new LinearLayout.LayoutParams(Ui.dp(this, 8), 1));
        toggleRow.addView(lensBothChip);
        LinearLayout.LayoutParams toggleLp = Ui.matchWrap();
        toggleLp.topMargin = Ui.dp(this, 8);
        panel.addView(toggleRow, toggleLp);

        FrameLayout.LayoutParams panelLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        panelLp.gravity = Gravity.BOTTOM;
        root.addView(panel, panelLp);
        return root;
    }

    private void setShowOriginal(boolean show) {
        showOriginal = show;
        Ui.styleChip(this, lensOnlyChip, !show);
        Ui.styleChip(this, lensBothChip, show);
        Ui.styleChip(this, resultOnlyChip, !show);
        Ui.styleChip(this, resultBothChip, show);
        lensOverlay.setShowOriginal(show);
        resultOverlay.setShowOriginal(show);
    }

    private void setLensMode(boolean realtime) {
        realtimeMode = realtime;
        Ui.styleChip(this, realtimeModeChip, realtime);
        Ui.styleChip(this, cameraModeChip, !realtime);
        lensTitle.setText(realtime ? "实时翻译" : "相机翻译");
        pauseButton.setEnabled(realtime);
        if (!realtime) {
            lensOverlay.clear();
            lastOcrSignature = "";
            lensStatus.setText("对准文字后点拍照，或从相册选图");
        } else {
            lensStatus.setText(realtimePaused ? "实时分析已暂停" : "实时分析中…");
            scheduleRealtime();
        }
    }

    private void openLens(boolean realtime) {
        homeScreen.setVisibility(View.GONE);
        resultScreen.setVisibility(View.GONE);
        lensScreen.setVisibility(View.VISIBLE);
        lensVisible = true;
        setLensMode(realtime);
        if (checkSelfPermission(Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED) {
            startCamera();
        } else {
            lensStatus.setText("需要相机权限才能使用镜头翻译；也可从相册选图");
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        }
    }

    private void startCamera() {
        if (cameraController == null) {
            cameraController = new CameraController(this, previewView,
                    new CameraController.Listener() {
                        @Override public void onCameraError(final String message) {
                            mainHandler.post(new Runnable() {
                                @Override public void run() {
                                    lensStatus.setText(message + "；可从相册选图");
                                }
                            });
                        }
                        @Override public void onCameraOpened() {
                            mainHandler.post(new Runnable() {
                                @Override public void run() { scheduleRealtime(); }
                            });
                        }
                    });
        }
        cameraController.open();
    }

    private void closeLens() {
        lensVisible = false;
        mainHandler.removeCallbacks(realtimeRunnable);
        if (cameraController != null) cameraController.close();
        lensOverlay.clear();
        lastOcrSignature = "";
        lensScreen.setVisibility(View.GONE);
        homeScreen.setVisibility(View.VISIBLE);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CAMERA) {
            if (grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                if (lensVisible) startCamera();
            } else {
                lensStatus.setText("相机权限被拒绝；可从相册选图翻译");
            }
        }
    }

    /** 实时分析循环：限频 + 忙碌跳过 + 结果去重缓存。 */
    private final Runnable realtimeRunnable = new Runnable() {
        @Override public void run() {
            if (!lensVisible || !realtimeMode || realtimePaused) return;
            if (!analysisBusy && cameraController != null && cameraController.isOpen()) {
                Bitmap frame = cameraController.captureFrame();
                if (frame != null) {
                    analysisBusy = true;
                    analyzeFrame(frame);
                }
            }
            mainHandler.postDelayed(this, REALTIME_INTERVAL_MS);
        }
    };

    private void scheduleRealtime() {
        mainHandler.removeCallbacks(realtimeRunnable);
        if (lensVisible && realtimeMode && !realtimePaused) {
            mainHandler.postDelayed(realtimeRunnable, REALTIME_INTERVAL_MS);
        }
    }

    /** 实时单帧：OCR → 逐行翻译（缓存）→ 叠加。签名相同则不重绘。 */
    private void analyzeFrame(final Bitmap frame) {
        inferenceExecutor.execute(new Runnable() {
            @Override public void run() {
                long t0 = System.currentTimeMillis();
                try {
                    Bitmap scaled = scaleLongSide(frame, 960);
                    OcrEngine.Result ocr = ocrEngine.recognize(scaled);
                    StringBuilder sig = new StringBuilder();
                    for (OcrEngine.Line line : ocr.lines) sig.append(line.text).append('|');
                    if (sig.toString().equals(lastOcrSignature)) {
                        if (scaled != frame) scaled.recycle();
                        frame.recycle();
                        analysisBusy = false;
                        return; // 画面文字未变，去重跳过
                    }
                    lastOcrSignature = sig.toString();
                    TranslateEngine.Direction dir = resolveDirection(ocr);
                    List<OverlayView.Item> items = new ArrayList<>();
                    int limit = Math.min(ocr.lines.size(), 8);
                    for (int i = 0; i < limit; i++) {
                        OcrEngine.Line line = ocr.lines.get(i);
                        String translated = translateCached(line.text, dir);
                        items.add(new OverlayView.Item(line.box, line.text, translated));
                    }
                    final List<OverlayView.Item> finalItems = items;
                    final int srcW = scaled.getWidth();
                    final int srcH = scaled.getHeight();
                    final long elapsed = System.currentTimeMillis() - t0;
                    final int lineCount = ocr.lines.size();
                    mainHandler.post(new Runnable() {
                        @Override public void run() {
                            if (lensVisible && realtimeMode) {
                                lensOverlay.setItems(finalItems, srcW, srcH, false);
                                lensOverlay.setShowOriginal(showOriginal);
                                lensStatus.setText("识别 " + lineCount + " 行 · 本帧 "
                                        + elapsed + " ms · 离线");
                            }
                        }
                    });
                    if (scaled != frame) scaled.recycle();
                } catch (final Exception e) {
                    Log.e(TAG, "实时分析失败", e);
                    mainHandler.post(new Runnable() {
                        @Override public void run() {
                            lensStatus.setText("分析失败：" + e.getMessage());
                        }
                    });
                } finally {
                    frame.recycle();
                    analysisBusy = false;
                }
            }
        });
    }

    private void capturePhoto() {
        if (cameraController == null || !cameraController.isOpen()) {
            lensStatus.setText("相机未就绪；可从相册选图");
            return;
        }
        Bitmap frame = cameraController.captureFrame();
        if (frame == null) {
            lensStatus.setText("拍照失败：无预览画面");
            return;
        }
        showResult(frame, true);
    }

    private void pickImage() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        startActivityForResult(intent, REQ_PICK_IMAGE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_IMAGE && resultCode == RESULT_OK && data != null) {
            Uri uri = data.getData();
            if (uri == null) return;
            try {
                Bitmap bitmap = decodeSampled(uri, 2048);
                if (bitmap != null) {
                    showResult(bitmap, lensVisible);
                } else {
                    Toast.makeText(this, "图片读取失败", Toast.LENGTH_SHORT).show();
                }
            } catch (Exception e) {
                Toast.makeText(this, "图片读取失败：" + e.getMessage(),
                        Toast.LENGTH_SHORT).show();
            }
        }
    }

    private Bitmap decodeSampled(Uri uri, int maxSide) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            BitmapFactory.decodeStream(in, null, bounds);
        }
        int sample = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) {
            sample *= 2;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            return BitmapFactory.decodeStream(in, null, opts);
        }
    }

    // ---------------------------------------------------------------- 结果页

    private View buildResultScreen() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.COLOR_BG);

        LinearLayout top = Ui.row(this);
        top.setPadding(Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 6));
        Button back = Ui.textButton(this, "‹ 返回");
        back.setTextColor(Ui.COLOR_TEXT);
        back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { closeResult(); }
        });
        top.addView(back);
        TextView title = Ui.text(this, "识别结果", 17, Ui.COLOR_TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        top.addView(title, Ui.weight(1));
        Button copyAll = Ui.textButton(this, "复制全部译文");
        copyAll.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                StringBuilder sb = new StringBuilder();
                for (OverlayView.Item it : resultItems) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(it.translated);
                }
                copyToClipboard(sb.toString(), "全部译文已复制");
            }
        });
        top.addView(copyAll);
        root.addView(top, Ui.matchWrap());

        FrameLayout imageFrame = new FrameLayout(this);
        imageFrame.setBackgroundColor(Color.BLACK);
        resultImage = new ImageView(this);
        resultImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
        imageFrame.addView(resultImage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        resultOverlay = new OverlayView(this);
        imageFrame.addView(resultOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(imageFrame, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.2f));

        LinearLayout toggleRow = Ui.row(this);
        toggleRow.setGravity(Gravity.CENTER);
        toggleRow.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 4));
        resultOnlyChip = Ui.chip(this, "仅译文", true);
        resultBothChip = Ui.chip(this, "原文+译文", false);
        resultOnlyChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setShowOriginal(false); }
        });
        resultBothChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setShowOriginal(true); }
        });
        toggleRow.addView(resultOnlyChip);
        View tsp = new View(this);
        toggleRow.addView(tsp, new LinearLayout.LayoutParams(Ui.dp(this, 8), 1));
        toggleRow.addView(resultBothChip);
        root.addView(toggleRow, Ui.matchWrap());

        resultStatus = Ui.text(this, "", 12, Ui.COLOR_MUTED);
        resultStatus.setGravity(Gravity.CENTER);
        root.addView(resultStatus, Ui.matchWrap());

        ScrollView scroll = new ScrollView(this);
        resultList = Ui.column(this);
        resultList.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 16));
        scroll.addView(resultList);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        return root;
    }

    /** 展示结果页并异步 OCR+翻译。 */
    private void showResult(final Bitmap bitmap, boolean fromLens) {
        resultFromLens = fromLens;
        if (resultBitmap != null && resultBitmap != bitmap) resultBitmap.recycle();
        resultBitmap = bitmap;
        homeScreen.setVisibility(View.GONE);
        lensScreen.setVisibility(View.GONE);
        resultScreen.setVisibility(View.VISIBLE);
        boolean wasLensVisible = lensVisible;
        lensVisible = false;
        mainHandler.removeCallbacks(realtimeRunnable);
        if (cameraController != null) cameraController.close();
        resultImage.setImageBitmap(bitmap);
        resultOverlay.clear();
        resultList.removeAllViews();
        resultItems = new ArrayList<>();
        resultStatus.setText("识别中…（首次需加载模型）");
        Log.i(TAG, "结果页 图片=" + bitmap.getWidth() + "x" + bitmap.getHeight()
                + " fromLens=" + wasLensVisible);

        inferenceExecutor.execute(new Runnable() {
            @Override public void run() {
                long t0 = System.currentTimeMillis();
                try {
                    OcrEngine.Result ocr = ocrEngine.recognize(bitmap);
                    for (OcrEngine.Line line : ocr.lines) {
                        Log.i(TAG, "LOCALLENS_TEST ocr_text box=" + line.box
                                + " det=" + line.detScore + " rec=" + line.recConf
                                + " text=" + line.text);
                    }
                    TranslateEngine.Direction dir = resolveDirection(ocr);
                    final List<OverlayView.Item> items = new ArrayList<>();
                    for (OcrEngine.Line line : ocr.lines) {
                        String translated = translateCached(line.text, dir);
                        items.add(new OverlayView.Item(line.box, line.text, translated));
                        Log.i(TAG, "LOCALLENS_TEST ocr_line box=" + line.box
                                + " det=" + line.detScore + " rec=" + line.recConf
                                + " text=" + line.text + " translated=" + translated);
                    }
                    final long totalMs = System.currentTimeMillis() - t0;
                    final long detMs = ocr.detMs;
                    final long recMs = ocr.recMs;
                    final TranslateEngine.Direction finalDir = dir;
                    mainHandler.post(new Runnable() {
                        @Override public void run() {
                            resultItems = items;
                            resultOverlay.setItems(items, bitmap.getWidth(),
                                    bitmap.getHeight(), true);
                            resultOverlay.setShowOriginal(showOriginal);
                            rebuildResultList();
                            resultStatus.setText(items.isEmpty()
                                    ? "未识别到文字"
                                    : "识别 " + items.size() + " 行 · OCR det " + detMs
                                            + " ms / rec " + recMs + " ms · 总 "
                                            + totalMs + " ms · 离线");
                            Log.i(TAG, "LOCALLENS_TEST ocr_done dir=" + finalDir.id
                                    + " lines=" + items.size() + " det_ms=" + detMs
                                    + " rec_ms=" + recMs + " total_ms=" + totalMs);
                        }
                    });
                } catch (final Exception e) {
                    Log.e(TAG, "OCR/翻译失败", e);
                    mainHandler.post(new Runnable() {
                        @Override public void run() {
                            resultStatus.setText("识别失败：" + e.getMessage());
                            Log.i(TAG, "LOCALLENS_TEST ocr_error " + e);
                        }
                    });
                }
            }
        });
    }

    private void rebuildResultList() {
        resultList.removeAllViews();
        for (int i = 0; i < resultItems.size(); i++) {
            final int index = i;
            final OverlayView.Item item = resultItems.get(i);
            LinearLayout row = Ui.column(this);
            row.setBackground(Ui.rounded(Ui.COLOR_PANEL, 12, this));
            row.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 10));
            row.setClickable(true);
            TextView original = Ui.text(this, item.original, 13, Ui.COLOR_MUTED);
            TextView translated = Ui.text(this, item.translated, 17, Ui.COLOR_TEXT);
            row.addView(original, Ui.matchWrap());
            row.addView(translated, Ui.matchWrap());
            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    resultOverlay.setHighlightIndex(index);
                    copyToClipboard(item.translated, "已复制该条译文");
                }
            });
            LinearLayout.LayoutParams lp = Ui.matchWrap();
            lp.bottomMargin = Ui.dp(this, 8);
            resultList.addView(row, lp);
        }
    }

    private void closeResult() {
        resultScreen.setVisibility(View.GONE);
        if (resultFromLens) {
            openLens(realtimeMode);
        } else {
            homeScreen.setVisibility(View.VISIBLE);
        }
    }

    // ---------------------------------------------------------------- 共用逻辑

    /** OCR 方向：自动判语时按识别文本整体判定，否则用语言条方向。 */
    private TranslateEngine.Direction resolveDirection(OcrEngine.Result ocr) {
        if (!autoDetect) return direction;
        StringBuilder sb = new StringBuilder();
        for (OcrEngine.Line line : ocr.lines) sb.append(line.text);
        TranslateEngine.Direction dir = TranslateEngine.detectDirection(sb.toString());
        if (dir != direction) {
            direction = dir;
            mainHandler.post(new Runnable() {
                @Override public void run() { refreshLanguageBars(); }
            });
        }
        return dir;
    }

    private String translateCached(String text, TranslateEngine.Direction dir)
            throws Exception {
        String key = dir.id + "\n" + text;
        String cached = translationCache.get(key);
        if (cached != null) return cached;
        String translated = translateEngine.translate(text, dir).text;
        translationCache.put(key, translated);
        return translated;
    }

    private static Bitmap scaleLongSide(Bitmap bitmap, int maxSide) {
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        int longest = Math.max(w, h);
        if (longest <= maxSide) return bitmap;
        float scale = (float) maxSide / longest;
        return Bitmap.createScaledBitmap(bitmap,
                Math.round(w * scale), Math.round(h * scale), true);
    }

    // ---------------------------------------------------------------- 生命周期

    @Override
    protected void onPause() {
        super.onPause();
        mainHandler.removeCallbacks(realtimeRunnable);
        if (cameraController != null) cameraController.close();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (lensVisible
                && checkSelfPermission(Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED) {
            startCamera();
            scheduleRealtime();
        }
    }

    @Override
    public void onBackPressed() {
        if (resultScreen.getVisibility() == View.VISIBLE) {
            closeResult();
        } else if (lensScreen.getVisibility() == View.VISIBLE) {
            closeLens();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacks(realtimeRunnable);
        if (cameraController != null) cameraController.close();
        inferenceExecutor.shutdownNow();
        translateEngine.close();
        ocrEngine.close();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- 测试钩子

    /** 自动化实测钩子（见类注释）；无 extras 时不做任何事。 */
    private void handleTestHooks(Intent intent) {
        if (intent == null) return;
        String screen = intent.getStringExtra("test_screen");
        if ("lens".equals(screen)) {
            openLens(true);
            return;
        }
        if (intent.getBooleanExtra("test_image", false)) {
            File dir = getExternalFilesDir(null);
            File file = dir != null ? new File(dir, "test_ocr.png") : null;
            if (file != null && file.isFile()) {
                Bitmap bitmap = BitmapFactory.decodeFile(file.getAbsolutePath());
                if (bitmap != null) {
                    Log.i(TAG, "LOCALLENS_TEST test_image loaded " + file);
                    showResult(bitmap, false);
                    return;
                }
            }
            Log.i(TAG, "LOCALLENS_TEST test_image missing " + file);
        }
        String testText = intent.getStringExtra("test_text");
        if (testText != null && !testText.isEmpty()) {
            String testDir = intent.getStringExtra("test_dir");
            if ("zh-en".equals(testDir)) {
                direction = TranslateEngine.Direction.ZH_EN;
                autoDetect = false;
            } else if ("en-zh".equals(testDir)) {
                direction = TranslateEngine.Direction.EN_ZH;
                autoDetect = false;
            }
            Ui.styleChip(this, autoChip, autoDetect);
            refreshLanguageBars();
            inputEdit.setText(testText);
            Log.i(TAG, "LOCALLENS_TEST test_text dir=" + direction.id + " text=" + testText);
            doTranslate();
        }
    }
}
