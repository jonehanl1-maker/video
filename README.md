# SoulMaskCam (Android 实时美颜 + Soul 风格猫耳/口罩 AR + LSPosed 模块)

集成了**独立实时预览控制 App** 与 **LSPosed Camera2 Surface Hook 模块**：
- **实时美颜 Shader（OpenGL ES 2.0）**：保边磨皮（保护眼镜、眉毛、眼睛边缘不糊）+ 柔和美白提亮 + 红润气色滑块。
- **实时 AR 贴纸（MediaPipe 478 点人脸追踪）**：
  - 黑色毛绒白内耳猫耳（自动跟随头部旋转与距离缩放）
  - Soul 风格黑色缝线口罩（绑定鼻梁、双颊、下颌轮廓网格，转头张嘴自然贴合）
- **LSPosed 实时配置同步**：采用 LSPosed New XSharedPreferences（API 93+），在 App 内调好开关和美颜强度即可供勾选的视频通话软件读取。

## 一键云端编译 APK（无需本地装 Android Studio）

1. 在 GitHub 新建一个仓库，把解压后的整个 `SoulMaskCam` 文件夹上传上去。
2. 打开仓库顶部的 **Actions** 页面，运行 **Build SoulMaskCam APK** 工作流（会自动下载官方 3.6MB `face_landmarker.task` 人脸模型并编译）。
3. 编译完成后，在工作流底部 **Artifacts** 下载 `SoulMaskCam-debug-apk`，解压安装 `app-debug.apk`。

## 本地 Android Studio 编译（可选）

1. 先下载 MediaPipe 人脸模型放到 `app/src/main/assets/face_landmarker.task`：
   ```bash
   curl -fSL -o app/src/main/assets/face_landmarker.task \
     "https://storage.googleapis.com/mediapipe-models/face_landmarker/face_landmarker/float16/1/face_landmarker.task"
   ```
2. 用 Android Studio 打开 `SoulMaskCam` 目录，等待 Gradle 同步后点击 **Build → Build APK(s)**。

## LSPosed 启用与调试说明

1. 安装 `app-debug.apk` 后，先直接打开 **SoulMaskCam** App 授相机权限，实时预览并调好猫耳、口罩和美颜强度。
2. 打开 **LSPosed 管理器 → 模块 → SoulMaskCam**：
   - 开启模块开关
   - 在作用域中勾选你要生效的视频 App（如微信、QQ、Telegram 等），然后**强行停止**目标 App 再重新打开。
3. 排查日志：`adb logcat -s SoulMaskCam LSPosed-Bridge`

> **兼容性提示**：目前模块通过 Hook Camera2 的 GPU `Surface` 实现低延迟渲染；若某些特定版本微信/视频软件在通话推流时改走 CPU `ImageReader`（NV21/YUV_420_888 字节回调）而非 GPU Surface，会出现“本地预览有效果但对方画面无效果”的情况——如果遇到这种现象，抓一段 `logcat -s SoulMaskCam` 给我，我可以帮你补齐对应版本的 YUV/NV21 回调 Hook。
