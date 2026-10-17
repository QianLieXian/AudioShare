# Windows USB 刷新与闪退修复（2026-10-17）

本次修复解决 Windows 客户端启用 USB 后持续刷新、ADB 启动失败时程序闪退的问题。已在用户电脑上识别并连接 OPPO 手机，用户确认问题解决。此结果仅针对本次 USB 故障，不代表所有 ColorOS 设备的音频输出都已完成验证。

## 使用方法

下载本次 Release 的 `AudioShare-USB-fixed-win-x64.zip`，完整解压到同一个文件夹，运行 `AudioShare-win-x64.exe`。压缩包内含 Windows x64 自包含程序、Android 调试 APK 和 Google 官方 ADB 配套文件，无需另装 .NET。

手机上的 AudioShare 已能正常使用时，无需重新安装 APK。附带 APK 沿用上一版 ColorOS 调试包；签名不同时请保留现有应用和数据，不要直接卸载。

## 修复内容

- Windows 日志显示，ADB 无法绑定本地默认端口 5037，客户端继续访问该端口产生未处理异常。
- 程序内所有 ADB 命令和协议客户端统一使用本地端口 **15037**，避免本次默认端口受限的问题。
- 刷新流程防止重复进入，捕获异常并在结束时恢复刷新状态；设备枚举移出界面线程。
- 命令执行同时读取输出与错误输出，检查退出码，并设置 20 秒超时；手机属性查询设置 10 秒取消超时。
- 优先查找程序目录中的 ADB，发布包附带官方 Platform-Tools 37.0.1 的 ADB 文件及许可证说明。

## 手动排查

在解压后的目录打开 PowerShell：

```powershell
.\adb.exe -P 15037 devices -l
```

其他 ADB 工具如果使用默认端口，会连接另一个服务。使用 `aireadm.md` 中的手动 ADB 命令或诊断脚本时，需要将 ADB 命令统一加上 `-P 15037`，以查看本程序使用的服务。

刷新失败时，错误日志保存在 `%LOCALAPPDATA%\AudioShare\logs\usb-refresh.log`，不自动上传。

ADB 来源：[Google Android SDK Platform-Tools](https://developer.android.com/tools/releases/platform-tools)。请保留压缩包中的 `ADB-NOTICE.txt`。
