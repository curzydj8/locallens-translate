# 离线验证

## 设计保证（四层）

1. **无网络权限**：`app/AndroidManifest.xml` 只声明
   `android.permission.CAMERA`。不声明 `INTERNET`、
   `ACCESS_NETWORK_STATE` 或任何网络相关权限。Android 权限模型下，
   无 INTERNET 权限的进程无法创建网络 socket，这是系统级硬保证，
   不依赖代码自觉。
2. **不合并 ORT AAR 的 manifest**：ONNX Runtime Android AAR 自带 manifest
   含 INTERNET/ACCESS_NETWORK_STATE 权限与 `TelemetryInitializer` provider。
   手动构建只取其 `classes.jar` 与 `jni/<abi>/*.so`（见 `build.sh`），
   该 manifest 从未进入 APK——这是不用 Gradle manifest merger 的直接收益，
   也不存在合并后剥离的残留风险。
3. **遥测显式关闭**：翻译与 OCR 引擎初始化时调用
   `OrtEnvironment.setTelemetry(false)`（双保险；即使如此，
   无网络权限也使任何外联不可能）。
4. **无联网代码路径**：应用源码无任何网络 API 调用（无 HttpURLConnection、
   Socket、WebView、下载器）；全部模型打包在 APK assets 内，
   首次使用复制到 `filesDir`，不下载、不更新、不上报。
   相册选图走系统 `ACTION_OPEN_DOCUMENT`，只读用户所选文件。

## 验证证据

构建产物权限清单（`aapt2 dump permissions`，两 ABI 一致）：

```
package: com.locallens.translate
uses-permission: name='android.permission.CAMERA'
```

模拟器实测在断网状态下完成：`svc wifi disable` + `svc data disable` 后
`dumpsys connectivity` 显示 `Active default network: none`，
在此状态下安装、启动、文字翻译与 OCR 翻译均正常工作
（明细见 `TEST_REPORT.md`）。飞行模式广播因 shell 权限被系统拒绝，
故以 wifi/data 关闭 + 无活动网络作为等价断网条件；且应用本身无
INTERNET 权限，联网与否不影响其任何功能。

源码网络 API 扫描（应在仓库根目录复现，结果为空）：

```bash
grep -rnE 'HttpURLConnection|java\.net\.Socket|WebView|OkHttp|Retrofit' app/src/ || echo "无网络 API"
```

## 边界说明

- 相机权限仅用于镜头预览；拒绝授权时文字翻译与相册选图仍可用。
- 应用不请求存储权限；相册经系统选择器授权单文件读取。
- 模型文件复制到应用私有 `filesDir`，`allowBackup=false`。
- debug 签名包仅供测试；正式发布换签名不改变上述离线性质。
