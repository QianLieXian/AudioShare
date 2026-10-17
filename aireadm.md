# AudioShare：ColorOS 12.1 无声问题与 GPT Work 调试交接

日期：2026-10-17。项目基线：2f053ba。此文件供下载到本地后，让 GPT Work 接手真机调试。

## 已知现象和判断边界

- OPPO Reno 4 Pro，ColorOS 12.1 / Android 12：PC 和手机均显示连接正常，但没有声音。
- OPPO Reno 10 Pro，新版 ColorOS：原程序正常。
- 当前环境没有连接这两台真机，**不能宣称已验证 Reno 4 Pro 恢复声音**。代码中的确定性缺陷已经修复；厂商音频路由、焦点和 OpenSL ES HAL 差异仍须对照测试。
- “连接成功”“PCM 已写入”分别只能证明握手完成、引擎接收了数据，都不能单独证明扬声器已出声。

## 此次修复及代码入口

1. `android/app/src/main/java/com/picapico/audioshare/TcpService.java`
   - 移除连接时 `setVolume(0)`。原来依赖后续 PC 音量指令恢复音量；指令被取消或失败时可持续无声。
   - 服务自行初始化 AudioManager，不再依赖 Activity 绑定之后才可播放/调音量。
   - 新安装默认采用兼容性更好的 AudioTrack；保留用户已保存的输出 API。旧安装若选了 OpenSL，**须手动改为 AudioTrack 并重新连接**。
   - 请求媒体音频焦点。焦点被拒绝则结束会话并记录原因；失去焦点时断开会话，用户可在通话/其他播放结束后重连。
   - 单线程读取并完整写出 PCM，避免异步写入时缓冲区被下一包覆盖，也不再因主线程未及时复位 busy 标记而丢包。
   - 初始化失败、断流、异常和正常结束统一清理引擎、socket、前台通知、唤醒锁及播放状态。
   - 原子占用播放会话，防止 USB/Wi-Fi 同时进入播放；停止服务时关闭当前 socket，取消发现定时器。
   - 握手读取 5 秒超时，音频流读取 30 秒超时；心跳为 5 秒，防止半开连接一直占住播放状态。
   - 音量范围限制为 0–100，非零值向上换算手机音量档位；移除定时器强行取消用户静音的行为。
   - UI 状态回调回到主线程；通知点击打开 MainActivity。
2. `audio/PcmStream.java`、`audio/AudioTrackEngine.java`
   - 单个左/右/中置声道统一使用 Android 标准 mono 输出掩码。PC 已经选取/混好对应单声道样本，不修改 PCM 数据或其声道数。
   - 校验采样率、掩码、负长度、2 MiB 包上限和 PCM 帧对齐；拒绝不完整报头。
   - 检查 AudioTrack 初始化状态，完整处理短写/零写/负错误码。
3. `audio/NativeOpenSLEngine.java`、`cpp/opensl_player.cpp`
   - 检查 native 开始播放和注册回调的返回值。
   - 软件队列容量与硬件的四个槽一致，等待回调最多 2 秒；JNI 检查数组边界。
   - 原生库不可用或引擎初始化/启动失败时尝试 AudioTrack；写入中途失败结束会话，切换 API 后可重连。
4. `windows/Model.cs`、`windows/Speaker.cs`
   - 每台设备连接后立即同步音量，再执行全局防抖。原来多台设备状态变化会取消其他设备的音量同步。
   - 发送长度头和 PCM 内容时用同一异步锁，防止心跳插入包中间导致协议失步。
   - 握手 EOF/10 秒未就绪不再当成成功；对端 EOF 正确断开，旧连接的读循环不能关闭新连接。
   - 只填 IP 时默认端口由 80 改为协议默认的 8088。
   - 自动安装改用覆盖安装，移除先卸载再安装的操作；检查安装结果，失败时保留现有应用数据。
5. 界面第三个 API 实际使用低延迟 AudioTrack，原名称“AAudio”具有误导性，已改为 AudioTrack（低延迟），保留旧的偏好键兼容设置。切换 API 时提示需要重连。
6. `android/settings.gradle`：JitPack 地址使用 `https://jitpack.io`，修复当前环境访问 www 域名时的依赖拉取失败。

## 给 GPT Work 的接手指令

请先阅读此文件和当前代码改动，验证构建结果，然后在用户 Windows 电脑上用 ADB 对照测试 Reno 4 Pro 与 Reno 10 Pro。目标是用日志证据定位并修复旧 ColorOS 无声。不要把网络握手成功当作修复成功，不要自动卸载应用、清空数据、root 或改动系统安全设置。优先使用下方脚本，保留每次测试的设备型号、版本、输出 API、连接方式、采样率、声道、音量和是否真正听到声音。

### 1. 构建与安装

Android 需要 JDK 17/21、SDK 34、NDK、CMake。Windows 本地终端：

```powershell
cd android
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest
cd ..
adb devices -l
adb -s PHONE_SERIAL install -r .\android\app\build\outputs\apk\debug\app-debug.apk
adb -s PHONE_SERIAL shell am start -n com.picapico.audioshare/.MainActivity
```

使用实际输出文件名。如遇 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`，说明已装 APK 签名不同，先停下保留现有数据，使用匹配签名构建，或由用户明确选择后续安装方式。不要直接卸载。debug APK 保留原版本号 1.7.9，不能只靠版本号判断是否安装了修复版，请看新的 `PCM start/progress` 日志。

先手动打开手机应用，选择 **AudioTrack**，手机媒体音量约 20%，PC 选择 **Stereo / 48000 Hz**。关闭当前 AudioShare PC 连接后运行测试音。先测手机扬声器，再测耳机/蓝牙；记录当时实际输出设备，避免声音被路由到其他设备。

### 2. 绕过 Windows 采集的测试音

电脑安装 Python 3.10+。此工具只使用标准库，输出 3 秒、440 Hz、10% PCM 幅度的测试音，不修改手机系统音量。

Wi-Fi：

```powershell
python .\tools\pcm_probe.py PHONE_IP --port 8088
```

端口以手机界面实际显示值为准。USB（与应用使用同一个 localabstract socket）：

```powershell
adb -s PHONE_SERIAL forward tcp:18088 localabstract:picapico-audio-share
python .\tools\pcm_probe.py 127.0.0.1 --port 18088
adb -s PHONE_SERIAL forward --remove tcp:18088
```

依次补测 `--rate 44100`、`--mask 4`、`--mask 8`、`--mask 16`。每次结束等待手机断开，再开始下一次。不要与 Windows 客户端同时连接。

- 测试音正常、PC 实际声音异常：重点检查 Windows 的捕获设备、静音、采样率、PCM 数据、转换和发送。
- 两台设备测试音都正常：接着验证原 PC 客户端和修改后 PC 客户端，区分 Android 修复与 PC 音量同步修复的影响。
- Reno 4 Pro 测试音无声、Reno 10 Pro 正常：重点看音频焦点、媒体音量、输出路由和两种输出引擎的差异。
- AudioTrack 正常、OpenSL 无声：保持 AudioTrack 可用，不要宣称 OpenSL 已兼容该 HAL。

### 3. 收集日志

在无声或正常播放**正在发生时**，另开 PowerShell：

```powershell
.\tools\collect-audio-diagnostics.ps1 -Serial PHONE_SERIAL
```

脚本仅读取设备信息、包信息、音频状态和最近日志，保存到本地 `audio-diagnostics`，不清空 logcat、不上传数据。不需要 root。若 PowerShell 禁止脚本执行，可直接执行脚本内对应的 ADB 只读命令。两台手机分别收集，标记 API 与实际听音结果。`dumpsys audio` 可能包含其他应用的播放记录，分享前可检查文件内容。

持续查看本项目日志：

```powershell
adb -s PHONE_SERIAL logcat -v threadtime AudioShareService:V AudioTrackEngine:V AudioShareOpenSL:V AudioTrack:V AndroidRuntime:E "*:S"
```

### 4. 如何解释新增日志

| 证据 | 下一步 |
| --- | --- |
| `PCM start` | 核对 model/sdk/api/rate/mask/channels/buffer 是否符合本次测试 |
| `audio focus request: 1` | 音频焦点请求成功；仍需确认路由和实际声音 |
| `Audio focus denied` | 检查通话、其他应用/系统音频焦点；不要绕过系统策略 |
| `play audio ready to read` | 引擎已初始化/启动；核对实际 engine 和 mediaVolume |
| `PCM progress receivedBytes` 持续增加 | 手机收到 PCM |
| `writtenBytes` 持续增加，`peak > 0`，`mediaVolume > 0` 仍无声 | 数据与写入通路有证据，检查 dumpsys 的轨道状态、路由、焦点、音量与 HAL；不能凭此宣称扬声器正常 |
| `peak=0` | 该次采样的 PCM 包为静音；连续记录并比较测试音与 Windows 数据 |
| `Audio write failed` / `Buffer queue stalled` | 记录错误码/API，改用 AudioTrack 重连对照 |
| `Invalid PCM...` | 检查 PC 协议及发送并发，禁止忽略错误后继续使用错位字节流 |
| `receivedBytes` 不增长 | 检查 PC 捕获、连接、发送；排除只有心跳的情况 |
| `play audio ended` | 应释放状态，手机回到未连接，随后应能重连 |

`PCM progress` 第一包和之后最多约每 10 秒输出一次，peak 是当前包峰值，不是完整时段统计。

### 5. 回归验收

- 两台手机分别通过 USB/Wi-Fi 播放测试音、音乐和视频；AudioTrack 为基准，再单独对比 OpenSL。
- Stereo、Mono、Left、Right；44100 / 48000 Hz。单声道选择改变的是 PC 提供的数据，不应导致只右声道无声。
- PC 静音和恢复、低音量 1–5%、手机手动静音、多台手机同时连接，不能意外把设备永久留在零音量，也不能定时强行解除用户静音。
- 连续断开重连至少 10 次；结束 PC、断网、锁屏和恢复；空闲仅心跳持续 1 分钟后继续播放；不应假连接或卡死在播放状态。
- 初始化失败后能重连；USB/Wi-Fi 竞争同一手机时不出现两个播放器争用引擎。
- 电话/其他应用抢占焦点后应释放当前会话；结束后手动重连可恢复。
- 切换 API 后断开重连，再用日志核对实际 engine；旧配置保留 OpenSL 时务必手动切换验证。
- 耳机/蓝牙输出单独测试并记录，不将路由差异归为协议问题。

## 尚需后续工作的事项

- 本次没有做多声道到立体声的 Android 端自动重采样/下混。手机 HAL 不支持 PC 所选多声道布局时应改选 Stereo，不能只改声道掩码而继续播放原有多声道字节。
- OpenSL 已成功初始化但厂商静默输出的情形，尚无真机证据支持通用自动检测/切换；应使用 AudioTrack 对照。
- 项目 ABI 当前仍只包含 armeabi-v7a；本次保留现有发布配置。需要支持仅 64 位设备时另行构建 arm64-v8a 并验证。
- Windows 自动安装已移除先卸载操作，签名不匹配时安装失败并记录结果，不自动清除数据。版本号未升级，自动安装路径不会区分同版本修复构建；本次使用手动安装。
- Windows 播放、WASAPI 和 WPF 界面仍需在真实 Windows 上验证；Linux 环境不能代替听音测试。

## 本次验证结果

- Android：`:app:assembleDebug :app:testDebugUnitTest :app:lintDebug` 成功，包含修改后的 Java 与 OpenSL ES 原生库。7 项新增 PCM 回归测试全部通过（连同原有示例共 8 项），零失败。
- Lint：0 error，24 warnings，主要涉及现有代码/依赖、资源和版本提示，未作为本轮顺手升级依赖的理由。
- Windows：.NET SDK 8 交叉编译 `net6.0-windows10.0.17763.0` 成功，0 error；随后成功发布自包含 Windows x64 单文件 EXE。目标仍沿用项目现有 .NET 6，构建有停止支持提示，未改动目标框架。
- 测试音工具：Python 语法检查和本地模拟接收端测试通过，验证四种 mono/left/right/stereo 掩码的握手、包长度与非零 PCM。没有用模拟器结果代替真机听音。
- `git diff --check` 通过。
- 真机播放、ColorOS 音频策略、Windows WASAPI 采集及 WPF 运行未在此环境验证。

## 下载包内容与本地使用

完整 ZIP 中 `AudioShare.exe` 是 Windows x64 测试构建，`AudioShare.apk` 是 Android debug 构建，`source/` 包含修改后的源码和工具，`validation/` 包含构建/检查日志及测试结果。解压后先阅读本文件，将本文件与源码目录交给 GPT Work 即可继续。EXE/APK 沿用原版本号，建议用单独文件夹保存，避免混淆旧构建。

本包未附 ADB；USB 调试使用本地 Android platform-tools，或已有同版本 ADB 组件。Android debug 签名可能与已安装 APK 不同，仍遵守上文保留数据的安装方式。

重新发布 Windows 版（本地 Windows PowerShell）：

```powershell
dotnet publish .\windows\AudioShare.csproj -c Release -f net6.0-windows10.0.17763.0 -r win-x64 --self-contained true -p:PublishSingleFile=true -o .\artifacts\windows
```

