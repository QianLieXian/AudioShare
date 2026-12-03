# AudioShare - Real time sharing of Windows audio to Android devices

[![image](https://img.shields.io/github/v/release/QianLieXian/AudioShare.svg?label=latest)](https://github.com/QianLieXian/AudioShare/releases)

English | [简体中文](./README.md)

AudioShare is an application that allows you to transfer real-time sound from your Windows computer to Android devices for playback. It supports multiple Android devices to connect simultaneously and can play different sounds according to different channels. You can connect your device through a USB data cable or Wi Fi network.

## Features

+ Real time transmission: Real time transmission of sound from Windows computers to Android devices with low latency and high sound quality.
+ Multi device support: Supports multiple Android devices to connect simultaneously, and can play different sounds according to different channels.
+ Two connection methods: supports USB data cable and Wi Fi network connection.
+ Remote control: supports remote control of playing cloud music, using the Musiche project, and supports NetEase Cloud, QQ, and Migu music playback.
+ Multi machine interconnection: supports synchronous playback of multiple devices during remote playback, which can be disabled or enabled in the settings interface.
+ Multi-channel & output APIs: pick Mono/2.1/4.0/5.1/7.1 layouts on Windows with automatic down/up mixing, and switch between AudioTrack, OpenSL ES or AudioTrack with a low-latency request on Android depending on hardware and latency needs.

## User Guide

### Windows

1. Extract the Windows ZIP from [Releases](https://github.com/QianLieXian/AudioShare/releases/latest) and manually install the APK on your phone.
2. Open AudioShare on your phone and PC.
3. For USB ADB, use a data-capable cable, enable USB debugging, and authorize your PC on the phone. For wireless ADB, pair and connect with ADB first. Use Android Platform-Tools or a Windows bundle with ADB.
4. For direct LAN, use the address and port shown on the phone. No ADB is required. Use a trusted private network and do not expose the receiver to the Internet.
5. PC protocol and Android output preferences apply on the next connection. Reconnect and verify what is active before comparing results.
![image](./images/windows.png)
![image](./images/windows-wifi.png)

### Android Device

1. Requires Android 5.0 (API 21) or later. If an older receiver occupies port 8088, stop it and reopen the new app.
2. On low-end devices start with 48 kHz, stereo, and Auto protocol (prefers PCM v2). Compare phone output APIs one at a time. A low-latency request is not a guarantee; try normal AudioTrack if you hear gaps or distortion.
3. Web music controls are off by default. They can be enabled without changing USB, wireless ADB, or direct LAN streaming.
![image](./images/android.png)

## Advanced

### Phicomm R1 atmosphere light

1. Authorize the app to obtain Android root privileges.
2. It takes effect after restarting the app.
3. Multiple devices can synchronize atmosphere lighting effect.

### Remote control for playing cloud music

1. Turn on web music controls and open the address shown in the app, usually port 8080 (8090 on Phicomm R1).
2. Open the remote management page and select to log in to NetEase Cloud, QQ, or Migu Music accounts in the settings interface to view personal playlists.
3. Detailed introduction can be found in [Musiche project](https://github.com/HeHang0/Musiche).

### Multi interconnection

1. Install the AudioShare app on multiple Android devices.
2. After opening the AudioShare application on all devices, it will automatically discover local area network devices and connect them
3. Configure the web music synchronization feature in web settings.
![image](./images/remote.png)

### Download

+ [Release](https://github.com/QianLieXian/AudioShare/releases/latest)
