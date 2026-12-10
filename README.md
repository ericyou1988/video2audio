# 视频提取音频（video2audio）

选一个手机里的视频，点一下，把它**最原始的音频轨**导出成 WAV 文件存回手机。

- 纯本地，**零上传**，无任何网络请求
- **零权限**（用系统文件选择器，不申请存储权限）
- **零第三方依赖**（只用系统 API：`MediaExtractor` + `MediaCodec`）
- **无损**：保留原始采样率 / 声道 / 位深，不做重采样、不压缩、不转码

## 用法

1. 打开 App → **选择视频**
2. 确认音频信息（编码、采样率、声道、预估大小）
3. **导出音频** → 选择保存位置 → 等待进度条
4. 完成后可**打开**或**分享**

> 音频解码远比实时快：30 分钟视频的音频通常几十秒到一分钟导出完。

## 构建

```bash
./gradlew assembleRelease
# 产物：app/build/outputs/apk/release/app-release.apk
```

GitHub Actions 会自动构建并产出 APK（见 `.github/workflows/build.yml`）。

## 技术要点

| 环节 | 实现 |
|---|---|
| 找音频轨 | `MediaExtractor` 遍历轨道，取第一条 `audio/` |
| 解码 PCM | `MediaCodec.createDecoderByType(mime)` 硬件解码 |
| 写 WAV | 流式写临时文件，结束回填 RIFF/data 头 |
| 保存 | SAF（`ACTION_CREATE_DOCUMENT`），用户选位置 |
| 后台 | 前台服务 + 通知栏进度 + 可取消 |

## 借鉴来源

核心解码思路借鉴自 [wquguru/cicada](https://github.com/wquguru/cicada)（Apache-2.0）的 `FileSource.kt`。
**借鉴但不照搬**：已去除 Cicada 为语音识别做的 16kHz 重采样 / 单声道下混 / 倍速节流，
本应用保留原始音频格式（保真）。

## License

Apache-2.0
