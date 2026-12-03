# AudioShare

**把 Windows 正在播放的声音，实时送到安卓。** 不用麦克风录电脑喇叭，可以通过 USB、无线 ADB 或局域网连接，也可同时向多个接收器分配声道。

[English](./README.en.md) · [最新正式版](https://github.com/QianLieXian/AudioShare/releases/latest)

## 下载 1.8.1 正式版

| 下载 | 用途 |
| --- | --- |
| [Windows x64（自带 ADB 和 .NET）](https://github.com/QianLieXian/AudioShare/releases/download/audio-1.8.1/AudioShare-1.8.1-Windows-x64-WithADB.zip) | 推荐。完整解压后运行 `AudioShare.exe`，不用另外安装 .NET 或 ADB。 |
| [Android APK](https://github.com/QianLieXian/AudioShare/releases/download/audio-1.8.1/AudioShare-1.8.1-Android.apk) | Android 5.0（API 21）及以上。 |
| [Windows Legacy](https://github.com/QianLieXian/AudioShare/releases/download/audio-1.8.1/AudioShare-1.8.1-Windows-Legacy.zip) | 兼容构建，需要 .NET Framework 4.6.2 或更高版本；如需 ADB，要另配与系统匹配的版本。 |

[发布说明与 SHA-256 校验文件](https://github.com/QianLieXian/AudioShare/releases/tag/audio-1.8.1)

> **从 1.8.0 升级：** 1.8.1 安卓版使用新签名和包名 `com.picapico.audioshare.official`。两版可并装，但新版不能覆盖旧版，设置也不会自动迁移。先强行停止旧版，再打开新版，避免两个接收器争用端口。

## 连接步骤

先打开手机上的 AudioShare，再打开 Windows 端。

| 连接方式 | 怎么连 |
| --- | --- |
| **USB ADB** | 用支持数据传输的 USB 线，打开手机的 USB 调试并允许此电脑连接。在 Windows 端选中手机。若系统根本识别不到设备，先检查线缆和厂商 USB 驱动。 |
| **无线 ADB** | 在 Android 11 及以上开启「无线调试」，先用 ADB 配对并连接，再从 Windows 端选手机。配对端口与连接端口可能不同。 |
| **直接用局域网** | 两端连同一个受信任的局域网。没自动找到手机时，手动添加安卓界面显示的 IP 和端口。不需要开启 USB 调试，也不要把接收端口暴露到公网。 |

连接方式选「自动」时，Windows 依次尝试已授权的 USB ADB、已连接的无线 ADB、局域网接收器。

![Windows 1.8.1 连接与协议设置示意](./images/windows-1.8.1.svg)
*Windows 端设置示意，按 1.8.1 界面整理，非实机截图。*

![AudioShare 1.8.1 的安卓接收器与音频输出设置](./images/android-1.8.1.png)
*安卓 1.8.1 正式 APK，Android 5.0 模拟器截图。*

## 延迟、音量与音质怎么选

**建议从 48 kHz、立体声、PCM v2 开始。** 在 Android 8.0 及以上，可先试「AudioTrack（请求低延迟）」。旧系统没有这项，或手机未启用低延迟、听到爆音或断续时，试 OpenSL ES；还不稳就回到普通 AudioTrack。改协议或输出后**断开再连接**，以界面显示的实际协议和输出为准。

| 设置 | 对声音有什么影响 |
| --- | --- |
| **普通 AudioTrack / OpenSL ES / AudioTrack（请求低延迟）** | 这是安卓播放方式，不是压缩格式。主要区别在缓冲和系统输出路径；较低延迟模式可能不经过同样的音效处理。切换后更响或更轻，不等于音频数据损失。 |
| **PCM v2 / PCM v3 Deflate** | v2 传未压缩的 16-bit PCM，v3 对 PCM 做无损压缩。自动协议优先 v2，不兼容时回退到旧版 PCM。 |
| **G.711 µ-law** | 有损省带宽模式，需要手动选择。链路带宽紧张时才值得试；追求音质就选 PCM v2 或 v3。 |

AudioShare 从 Windows 的播放链路捕获数字音频。这里的「无损」指线上压缩不会破坏送入编码器的 PCM，不代表原文件到手机扬声器全程逐位一致：系统混音、重采样和手机音效仍可能改变最终听感。比较三种输出时固定同一扬声器或耳机，关掉 EQ、杜比或响度增强，把音量调到同样响，再用同一段音频对比。

## 其他功能

- 支持多台安卓接收器和不同声道布局；可按设备分配声道。
- 网页音乐控制默认关闭。需要 Musiche 网页功能时，在安卓端开启，访问界面显示的地址。网页音乐的多机设置与 Windows 串流是两回事。[Musiche 项目](https://github.com/HeHang0/Musiche)
- 斐讯 R1 的氛围灯是特定设备的高级功能；普通 Windows 串流不需要 root。
- [旧版 USB 故障记录](./USB_FIX.md) · [构建、协议和延迟验证](./tools/VERIFY-AUDIO.md)
