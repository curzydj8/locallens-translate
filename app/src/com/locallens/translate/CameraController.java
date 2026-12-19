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
import android.view.Surface;
import android.view.TextureView;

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
        if (textureView.isAvailable()) {
            openCamera();
        } else {
            textureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                @Override
                public void onSurfaceTextureAvailable(SurfaceTexture surface, int w, int h) {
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
        }
    }

    @SuppressLint("MissingPermission") // 调用方已确认权限
    private void openCamera() {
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
                    startPreview();
                    listener.onCameraOpened();
                }
                @Override
                public void onDisconnected(CameraDevice device) {
                    device.close();
                    camera = null;
                    opening = false;
                }
                @Override
                public void onError(CameraDevice device, int error) {
                    device.close();
                    camera = null;
                    opening = false;
                    listener.onCameraError("相机打开失败，错误码 " + error);
                }
            }, handler);
        } catch (CameraAccessException | SecurityException e) {
            opening = false;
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

    /** 竖屏时把横向传感器画面旋转/裁切铺满 TextureView。 */
    private void applyTransform(int viewW, int viewH) {
        if (viewW == 0 || viewH == 0) return;
        Matrix matrix = new Matrix();
        RectF viewRect = new RectF(0, 0, viewW, viewH);
        float cx = viewRect.centerX();
        float cy = viewRect.centerY();
        // 预览缓冲为横向（宽>高）；竖屏视图需交换宽高计算裁切
        boolean portraitView = viewH > viewW;
        float bufferW = portraitView ? previewSize.getHeight() : previewSize.getWidth();
        float bufferH = portraitView ? previewSize.getWidth() : previewSize.getHeight();
        RectF bufferRect = new RectF(0, 0, bufferW, bufferH);
        bufferRect.offset(cx - bufferRect.centerX(), cy - bufferRect.centerY());
        matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL);
        float scale = Math.max((float) viewH / bufferH, (float) viewW / bufferW);
        matrix.postScale(scale, scale, cx, cy);
        if (portraitView) {
            matrix.postRotate(90, cx, cy);
        }
        textureView.setTransform(matrix);
    }

    /** 取当前预览画面位图（实时分析/拍照共用）。无画面时返回 null。 */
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
        if (thread != null) {
            thread.quitSafely();
            thread = null;
            handler = null;
        }
    }
}
