# AudioShare

**Play your Windows audio on Android in real time.** AudioShare captures digital playback rather than recording your speakers. Connect over USB, wireless ADB, or your local network, and route channels to one or more receivers.

[简体中文](./README.md) · [Latest stable release](https://github.com/QianLieXian/AudioShare/releases/latest)

## Download 1.8.1 stable

| Download | Use it for |
| --- | --- |
| [Windows x64, with ADB and .NET](https://github.com/QianLieXian/AudioShare/releases/download/audio-1.8.1/AudioShare-1.8.1-Windows-x64-WithADB.zip) | Recommended. Extract the entire ZIP and run `AudioShare.exe`. There is no separate ADB or .NET installation. |
| [Android APK](https://github.com/QianLieXian/AudioShare/releases/download/audio-1.8.1/AudioShare-1.8.1-Android.apk) | Android 5.0 (API 21) or later. |
| [Windows Legacy](https://github.com/QianLieXian/AudioShare/releases/download/audio-1.8.1/AudioShare-1.8.1-Windows-Legacy.zip) | Compatibility build. Requires .NET Framework 4.6.2 or later and a compatible ADB installation if you use ADB. |

[Release notes and SHA-256 checksums](https://github.com/QianLieXian/AudioShare/releases/tag/audio-1.8.1)

> **Upgrading from 1.8.0:** The 1.8.1 APK uses a new signing key and package ID, `com.picapico.audioshare.official`. It installs alongside 1.8.0 rather than replacing it, and does not migrate settings. Force-stop the old receiver before opening 1.8.1 so they do not compete for the same ports.

## Connect

Open AudioShare on Android first, then open the Windows client.

| Connection | Setup |
| --- | --- |
| **USB ADB** | Use a data-capable cable, enable USB debugging, and approve this PC on the phone. Select the phone in Windows. If Windows does not detect it, check the cable and the manufacturer's USB driver. |
| **Wireless ADB** | On Android 11 or later, enable Wireless debugging and pair and connect through ADB first. Then select the phone in Windows. The pairing port and connection port can differ. |
| **Direct LAN** | Put both devices on the same trusted network. If discovery misses the phone, add the address and port shown in the Android app. No debugging is required. Do not expose the receiver port to the internet. |

With the connection path set to Auto, Windows tries authorized USB ADB, then connected wireless ADB, then LAN receivers.

![Windows 1.8.1 connection and protocol settings diagram](./images/windows-1.8.1.svg)
*Illustration based on the Windows 1.8.1 interface, not a screenshot.*

![AudioShare 1.8.1 Android receiver and audio output settings](./images/android-1.8.1.png)
*Screenshot of the official Android 1.8.1 APK on an Android 5.0 emulator.*

## Latency, volume and sound quality

**Start with 48 kHz stereo and PCM v2.** On Android 8.0 and later, try AudioTrack with a low-latency request. Try OpenSL ES if that option is missing, the OS does not grant it, or you hear clicks or gaps. If playback still stutters, try regular AudioTrack. **Disconnect and reconnect** after changing the protocol or output setting. Check the live protocol and actual output shown by the apps.

| Setting | Effect on the sound |
| --- | --- |
| **AudioTrack / OpenSL ES / AudioTrack with a low-latency request** | These are Android playback paths, not codecs. They differ in buffering and system processing. Some audio effects may not apply on a low-latency path. A volume difference does not by itself indicate lost audio data. |
| **PCM v2 / PCM v3 Deflate** | v2 sends uncompressed 16-bit PCM; v3 compresses PCM losslessly. Auto protocol prefers v2 and falls back to legacy PCM when needed. |
| **G.711 µ-law** | A lossy, bandwidth-saving option that you select manually. Prefer v2 or v3 when sound quality matters. |

AudioShare captures digital audio from the Windows playback path. Lossless transport preserves the PCM passed to the encoder; it does not make playback bit-perfect relative to the original file. System mixing, resampling, and device effects may still change what you hear. To compare outputs, use the same speaker or headphones, turn off EQ, Dolby or loudness effects, and match the perceived volume before listening to the same passage.

## Other features

- Connect multiple Android receivers and route different channels to different devices.
- Web music controls are off by default. To use Musiche, turn them on in the Android app and open the address it shows. Web music synchronization is separate from Windows audio streaming. [Musiche project](https://github.com/HeHang0/Musiche)
- Phicomm R1 lighting is a device-specific advanced feature. Ordinary Windows audio streaming does not require root.
- [Previous USB issue notes](./USB_FIX.md) · [Build, protocol and latency verification](./tools/VERIFY-AUDIO.md)
