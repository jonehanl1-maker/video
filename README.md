# SoulMaskCam v3.0 (Modern libxposed API 102)

## v3.0 全面重构亮点
1. **升级到最新现代 libxposed API 102**：彻底移除旧版 API 82、`assets/xposed_init` 和旧 manifest meta-data，改用 `io.github.libxposed:api:102.0.0` + `io.github.libxposed:service:102.0.1` + `META-INF/xposed/*`，在 LSPosed 管理器中直接显示 **API 102** 标签，不再提示“已废弃”。
2. **修复微信与相机完全不生效的两大根因**：
   - 旧版在微信/相机进程里调用 `createPackageContext` 被 Android 11+ 包可见性拦截；v3.0 通过 `moduleApplicationInfo.sourceDir` 直接用 `ZipFile` 读取模块 APK 内的贴图、模型和 `libmediapipe_tasks_vision_jni.so`。
   - 补齐 `Camera1.setPreviewTexture`（微信本地视频预览）+ `onPreviewFrame(NV21)`（微信/QQ 远端推流）+ `Camera2 Surface` + `ImageReader(YUV_420_888)` 全通道 Hook，并改用 `XposedService` 远程配置实时同步。
3. **重做全包圆润 Soul 风格口罩**：改用加宽加深的 U 形下颌轮廓贴图 + 无畸变对称旋转矩形渲染，彻底解决口罩歪斜、尖角遮不住脸颊和下巴的问题。

## 更新步骤（重要）
因为删除了旧版 `assets/xposed_init` 和 `CameraHookEntry.kt`，请**先清空仓库里的旧文件**（或删掉 `app/src/main/assets/xposed_init` 和 `app/src/main/java/com/soulmask/cam/xposed/CameraHookEntry.kt`），再把本压缩包里的 `SoulMaskCam` 内容完整覆盖推送到 GitHub，触发 Actions 编译安装即可。安装后先打开一次 SoulMaskCam 确认左上角显示「API 102 已连接」，再强行停止微信/相机测试。
