# SoulMaskCam v2.0

## v2.0 修复内容
1. **修复贴纸上下颠倒与位置互换**：修正 `glReadPixels` 垂直翻转与 OpenGL NDC Y 轴坐标映射（`1f - ny * 2f`），现在猫耳固定在头顶、黑色缝线口罩贴合鼻梁与下巴。
2. **新增微信/QQ 视频通话专用 Hook**：补齐 **Camera1 `onPreviewFrame(NV21)`** 和 **Camera2 `ImageReader(YUV_420_888)`** 实时内存帧处理（微信视频通话主要走这两个通道而非纯 GPU Surface）。
3. **修复跨进程 MediaPipe 原生库加载**：设置 `extractNativeLibs="true"` 并在目标进程启动追踪器前显式从模块目录加载 `libmediapipe_tasks_vision_jni.so`，避免在微信进程内报 `UnsatisfiedLinkError`。
4. **优化猫耳贴图与 12 点保边美颜 Shader**。

## 替换更新方法
将本压缩包内 `SoulMaskCam` 中的文件直接覆盖到你的 GitHub 仓库并推送，Actions 会自动构建 `SoulMaskCam-v2-debug-apk`。覆盖安装后，**强行停止微信**再发起视频通话测试。
