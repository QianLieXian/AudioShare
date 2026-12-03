# AudioShare - 将 Windows 音频实时分享到安卓设备

[![image](https://img.shields.io/github/v/release/QianLieXian/AudioShare.svg?label=latest)](https://github.com/QianLieXian/AudioShare/releases)

[English](./README.en.md) | 简体中文

AudioShare 是一款可以让您将 Windows 电脑的声音实时传输到安卓设备播放的应用。它支持多台安卓设备同时连接，并可以根据不同声道播放不同的声音。您可以通过 USB 数据线或 Wi-Fi 网络连接您的设备。

## 功能特色

+ 实时传输: 将 Windows 电脑的声音实时传输到安卓设备，延迟低，音质高。
+ 多设备支持: 支持多台安卓设备同时连接，可根据不同声道播放不同的声音。
+ 两种连接方式: 支持 USB 数据线和 Wi-Fi 网络连接。
+ 远程控制: 支持远程控制播放云端音乐，使用 Musiche 项目，支持网易云、QQ、咪咕音乐播放。
+ 多机互联: 支持远程播放时多设备同步播放，可在设置界面禁用或开启。
+ 多声道与可选输出 API: Windows 端可选择 Mono/2.1/4.0/5.1/7.1 等布局并支持上下混；Android 端可在 AudioTrack/OpenSL ES/AudioTrack（请求低延迟）之间切换，以匹配不同硬件和延迟需求。

## 使用教程

### Windows 端

1. 从 [Releases](https://github.com/QianLieXian/AudioShare/releases/latest) 下载并解压 Windows 版，再将 APK 手动安装到手机。
2. 打开手机上的 AudioShare，再打开 Windows 客户端。
3. USB ADB 使用支持数据的线缆，并在手机上打开 USB 调试、确认电脑授权。无线 ADB 先用 ADB 配对并连接设备。使用 ADB 时需提供 Platform-Tools 或使用带 ADB 的 Windows 包。
4. 同一局域网可直接使用手机界面显示的 IP 和端口，不需要 ADB。只在受信任的私有网络使用，不要把接收端口映射到公网。
5. PC 协议和手机输出设置在下次连接时应用。重新连接后核对两端显示的实际协议和输出，不要边播放边切换就记为另一组成绩。
![image](./images/windows.png)
![image](./images/windows-wifi.png)

### Android 端

1. 安卓最低支持 Android 5.0（API 21）。如果 8088 已被旧客户端占用，请先停止旧客户端并重新打开新版。
2. 老设备先试 48 kHz、立体声、自动协议（优先 PCM v2），然后只切换手机输出做对比。低延迟是向系统发出的请求，不保证系统接受；如果出现爆音、掉音或重连，改试普通 AudioTrack。
3. 网页音乐控制默认关闭。使用时可在手机界面开启，不影响 USB/无线 ADB 或直接 LAN 串流。
![image](./images/android.png)

## 高级功能

### 斐讯R1氛围灯

1. 授权app获取Android root权限。
2. 重启app后生效。
3. 可多设备同步氛围灯效果。

### 远程控制播放云端音乐

1. 开启网页音乐控制并访问界面显示的地址，首选端口是 8080（斐讯 R1 为 8090）。
2. 打开远程管理页面可在设置界面选择登录网易云、QQ、咪咕音乐账号来查看个人歌单。
3. 详细介绍可见[Musiche项目](https://github.com/HeHang0/Musiche)。

### 多机互联

1. 在多个安卓设备上安装 AudioShare 应用。
2. 在所有设备上打开 AudioShare 应用后会自动发现局域网设备并连接
3. 网页音乐的多机同步可在网页设置中调整。
![image](./images/remote.png)

### 下载

+ [最新版本](https://github.com/QianLieXian/AudioShare/releases/latest)
