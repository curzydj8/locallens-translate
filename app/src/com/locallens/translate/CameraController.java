package com.locallens.translate;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Size;
import android.view.Display;
import android.view.Surface;
import android.view.TextureView;
import android.view.WindowManager;

import java.util.Collections;

/**
 * Camera2 后置相机控制器：TextureView 预览。
 * 实时分析帧与拍照均取 TextureView 当前画面位图（所见即所得，方向已由预览变换处理），
 * 避免 YUV 转换与旋转拼装；代价是拍照分辨率等于预览分辨率。
 * 退出/暂停时必须 close() 释放相机。
 */
public final class CameraController {
    private static final String TAG = "LocalLens";

    public interface Listener {
        void onCameraError(String message);
        void onCameraOpened();
    }

    private final Context appContext;
    private final TextureView textureView;
    private final Listener listener;
    private HandlerThread thread;
    private Handler handler;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private Size previewSize = new Size(1280, 720);
    private int sensorOrientation = 90;
    private boolean opening = false;
    private boolean cameraOpening = false;

    public CameraController(Context context, TextureView textureView, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.textureView = textureView;
        this.listener = listener;
    }

    /** 打开相机（需已持有 CAMERA 权限）。TextureView 未就绪时等其可用回调。 */
    public void open() {
        if (camera != null || opening) return;
        opening = true;
        thread = new HandlerThread("locallens-camera");
        thread.start();
        handler = new Handler(thread.getLooper());
        // 始终挂监听：即使 TextureView 已可用，旋转/尺寸变化也要重算变换
        textureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture surface, int w, int h) {
                applyTransform(w, h);
                openCamera();
            }
            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) {
                applyTransform(w, h);
            }
            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture s) {
                return true;
            }
            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture s) {}
        });
        if (textureView.isAvailable()) {
            applyTransform(textureView.getWidth(), textureView.getHeight());
            openCamera();
        }
    }

    @SuppressLint("MissingPermission") // 调用方已确认权限
    private void openCamera() {
        if (camera != null || cameraOpening) return;
        cameraOpening = true;
        try {
            CameraManager manager = (CameraManager)
                    appContext.getSystemService(Context.CAMERA_SERVICE);
            String cameraId = null;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics cc = manager.getCameraCharacteristics(id);
                Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    cameraId = id;
                    Integer so = cc.get(CameraCharacteristics.SENSOR_ORIENTATION);
                    if (so != null) sensorOrientation = so;
                    previewSize = choosePreviewSize(cc);
                    break;
                }
            }
            if (cameraId == null && manager.getCameraIdList().length > 0) {
                cameraId = manager.getCameraIdList()[0];
            }
            if (cameraId == null) {
                opening = false;
                    cameraOpening = false;
                listener.onCameraError("未找到可用相机");
                return;
            }
            Log.i(TAG, "打开相机 id=" + cameraId + " 预览=" + previewSize
                    + " sensorOrientation=" + sensorOrientation);
            manager.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice device) {
                    camera = device;
                    opening = false;
                    cameraOpening = false;
                    startPreview();
                    listener.onCameraOpened();
                }
                @Override
                public void onDisconnected(CameraDevice device) {
                    device.close();
                    camera = null;
                    opening = false;
                    cameraOpening = false;
                }
                @Override
                public void onError(CameraDevice device, int error) {
                    device.close();
                    camera = null;
                    opening = false;
                    cameraOpening = false;
                    listener.onCameraError("相机打开失败，错误码 " + error);
                }
            }, handler);
        } catch (CameraAccessException | SecurityException e) {
            opening = false;
                    cameraOpening = false;
            listener.onCameraError("相机不可用：" + e.getMessage());
        }
    }

    /** 选不超过 1280x720 的最大预览尺寸（兼顾 OCR 清晰度与性能）。 */
    private Size choosePreviewSize(CameraCharacteristics cc) {
        try {
            android.hardware.camera2.params.StreamConfigurationMap map = cc.get(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) return new Size(1280, 720);
            Size best = null;
            for (Size s : map.getOutputSizes(SurfaceTexture.class)) {
                if (s.getWidth() <= 1280 && s.getHeight() <= 720) {
                    if (best == null
                            || (long) s.getWidth() * s.getHeight()
                            > (long) best.getWidth() * best.getHeight()) {
                        best = s;
                    }
                }
            }
            return best != null ? best : new Size(1280, 720);
        } catch (Exception e) {
            return new Size(1280, 720);
        }
    }

    private void startPreview() {
        if (camera == null) return;
        SurfaceTexture st = textureView.getSurfaceTexture();
        if (st == null) return;
        st.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
        Surface surface = new Surface(st);
        try {
            camera.createCaptureSession(Collections.singletonList(surface),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession s) {
                            session = s;
                            try {
                                CaptureRequest.Builder builder = camera.createCaptureRequest(
                                        CameraDevice.TEMPLATE_PREVIEW);
                                builder.addTarget(surface);
                                builder.set(CaptureRequest.CONTROL_AF_MODE,
                                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                                s.setRepeatingRequest(builder.build(), null, handler);
                            } catch (CameraAccessException e) {
                                listener.onCameraError("预览启动失败：" + e.getMessage());
                            }
                        }
                        @Override
                        public void onConfigureFailed(CameraCaptureSession s) {
                            listener.onCameraError("相机预览配置失败");
                        }
                    }, handler);
            applyTransform(textureView.getWidth(), textureView.getHeight());
        } catch (CameraAccessException e) {
            listener.onCameraError("预览启动失败：" + e.getMessage());
        }
    }

    /**
     * 预览变换：按 Android 官方 Camera2Basic configureTransform 标准实现。
     * Camera2/TextureView 预览缓冲已按传感器方向呈现，竖屏（ROTATION_0）
     * 不得再 postRotate(90)——旧实现多转一次导致真机预览向右转 90 度
     * （模拟器虚拟相机方向不同，未暴露）。只按 display rotation 修正：
     * 90/270 交换宽高 + postRotate(90*(rotation-2))；180 转 180；
     * 0/180 另做等比裁切缩放铺满全屏视图（官方示例为 AutoFit 视图，
     * 本应用 TextureView 全屏，故补各向异性缩放恢复宽高比、居中裁切）。
     */
    private void applyTransform(int viewW, int viewH) {
        if (viewW == 0 || viewH == 0) return;
        int rotation = currentDisplayRotation();
        Matrix matrix = new Matrix();
        RectF viewRect = new RectF(0, 0, viewW, viewH);
        float cx = viewRect.centerX();
        float cy = viewRect.centerY();
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            RectF bufferRect = new RectF(0, 0,
                    previewSize.getHeight(), previewSize.getWidth());
            bufferRect.offset(cx - bufferRect.centerX(), cy - bufferRect.centerY());
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL);
            float scale = Math.max((float) viewH / previewSize.getHeight(),
                    (float) viewW / previewSize.getWidth());
            matrix.postScale(scale, scale, cx, cy);
            matrix.postRotate(90 * (rotation - 2), cx, cy);
        } else {
            // ROTATION_0 / ROTATION_180：不旋转（180 除外），仅缩放裁切。
            // 有效画面宽高比：传感器 90/270 时缓冲横向、呈现为竖向，宽高互换。
            boolean swapped = sensorOrientation == 90 || sensorOrientation == 270;
            float effW = swapped ? previewSize.getHeight() : previewSize.getWidth();
            float effH = swapped ? previewSize.getWidth() : previewSize.getHeight();
            float effAspect = effW / effH;
            float viewAspect = (float) viewW / viewH;
            float sx = 1f;
            float sy = 1f;
            if (effAspect > viewAspect) {
                sx = effAspect / viewAspect; // 裁左右
            } else {
                sy = viewAspect / effAspect; // 裁上下
            }
            matrix.postScale(sx, sy, cx, cy);
            if (rotation == Surface.ROTATION_180) {
                matrix.postRotate(180, cx, cy);
            }
        }
        textureView.setTransform(matrix);
        Log.i(TAG, "applyTransform view=" + viewW + "x" + viewH
                + " rotation=" + rotation + " sensor=" + sensorOrientation);
    }

    /** 当前 display rotation（Surface.ROTATION_*）。优先 TextureView 所在 Display。 */
    private int currentDisplayRotation() {
        try {
            Display display = textureView.getDisplay();
            if (display == null) {
                WindowManager wm = (WindowManager)
                        appContext.getSystemService(Context.WINDOW_SERVICE);
                if (wm != null) display = wm.getDefaultDisplay();
            }
            if (display != null) return display.getRotation();
        } catch (Exception e) {
            Log.w(TAG, "取 display rotation 失败，按 ROTATION_0", e);
        }
        return Surface.ROTATION_0;
    }

    /**
     * 取当前预览画面位图（实时分析/拍照共用）。无画面时返回 null。
     * TextureView.getBitmap() 经硬件层 copyInto，包含 setTransform 变换
     * （AOSP 实现先 applyTransformMatrix 再拷贝），故取图方向/裁切与
     * 预览所见一致；位图尺寸等于视图尺寸，OCR 框坐标即视图坐标，
     * OverlayView FILL 映射（同尺寸 scale=1）与预览对齐，无需额外旋转。
     */
    public Bitmap captureFrame() {
        if (!textureView.isAvailable()) return null;
        try {
            return textureView.getBitmap();
        } catch (Exception e) {
            Log.w(TAG, "取预览帧失败", e);
            return null;
        }
    }

    public boolean isOpen() {
        return camera != null;
    }

    /** 释放相机与线程（离开镜头页/退出时调用）。 */
    public void close() {
        try { if (session != null) session.close(); } catch (Exception ignored) {}
        try { if (camera != null) camera.close(); } catch (Exception ignored) {}
        session = null;
        camera = null;
        opening = false;
                    cameraOpening = false;
        if (thread != null) {
            thread.quitSafely();
            thread = null;
            handler = null;
        }
    }
}
