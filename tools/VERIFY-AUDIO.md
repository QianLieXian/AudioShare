# AudioShare verification

## Reproducible checks

1. **Protocols and malformed input:** `python -m unittest discover -s tools -p 'test_pcm_probe.py' -v`; run the .NET sender harness with `dotnet run --project tools/pcm-sender-tests/PcmSender.Tests.csproj`. Android tests cover bounded queues, framing, invalid lengths, inflation limits, and G.711. For an end-to-end test of the .NET encoder and Java decoder, append `-- --emit-fixtures /absolute/path/wire` to the sender harness and run Gradle with `-Daudioshare.wireFixtures=/absolute/path/wire`.
2. **Android:** use SDK 36, Build Tools 36.0.0, NDK 28.2.13676358, CMake 3.22.1 and JDK 17 or newer. From `android/`, run `./gradlew :app:testReleaseUnitTest :app:lintRelease`; sign with the same private project key on each release. Set `AUDIOSHARE_KEYSTORE`, `AUDIOSHARE_KEYSTORE_PASSWORD`, `AUDIOSHARE_KEY_ALIAS`, and `AUDIOSHARE_KEY_PASSWORD` before running `./gradlew :app:assembleRelease`. Never put the keystore or credentials in source, CI logs, or downloadable release assets.
3. **Windows:** run `dotnet run --project tools/adb-discovery-tests/AdbDiscoveryTests.csproj`; publish with `.NET 10`: `dotnet publish windows/AudioShare.csproj -c Release -f net10.0-windows10.0.19041.0 -r win-x64 --self-contained true -p:PublishSingleFile=true`. Legacy build: `dotnet build windows/AudioShare.csproj -c Release -f net462 -p:LangVersion=latest`.
4. **Artifacts:** verify package ID, signature, ABIs, and 16 KiB ELF/ZIP alignment. Verify the Windows ZIPs and SHA-256 checksums against the published files.
5. **Real devices:** execute the matrix below. Passing a protocol probe confirms the receiver handshake and packet transport, not that sound was heard.

The signed Android APK uses `com.picapico.audioshare.official`. It installs alongside old versions, but only one receiver should run because listeners share ports. Initial settings do not migrate automatically. Disable the original receiver before starting the new one. Do not expose any receiver port to the internet.

## Stable release gate

- Keep Android, Windows x64 (including ADB and the .NET runtime) and legacy Windows packages on the same reviewed Git commit. Extract the resulting ZIP and confirm its executables are the files built from that commit.
- Before creating a stable tag, compare the package ID, version code and signing certificate of the new APK against the previous stable APK with `aapt dump badging` and `apksigner verify --print-certs`. A same-package update must have a higher version code and a compatible signer. If the signing key is unavailable, do not re-sign under the same package ID or substitute the debug APK. An explicitly approved new ID installs separately and does not migrate application settings.
- Publish checksums with the matching binary assets and verify the downloaded files from the public release. The Git tag alone does not mean the binaries are published.

## Route and protocol matrix

- **USB ADB:** data-capable cable plus explicit authorization. A charge-only cable will not expose a wired ADB device. No changes to debugging permissions are made by AudioShare.
- **Wireless ADB:** Android 11+ pairing is handled by Android and official Platform-Tools. AudioShare uses only authorized and connected devices. Older authorized TCP ADB devices can negotiate compatible modes.
- **Direct LAN:** use the IP shown in the Android receiver, with no ADB needed. Use a trusted private network. These streaming protocols do not encrypt audio.
- **Automatic protocol choice:** compatible mode remains available on all routes. Auto prefers raw PCM v2 on all routes to avoid codec work on low-performance receivers, with legacy PCM fallback. Automatic mode never selects lossy audio. Manual choices include legacy PCM, low-latency PCM, lossless Deflate with raw fallback, and G.711 µ-law bandwidth-saving audio.
- **Probe:** `python tools/pcm_probe.py HOST --protocol MODE`; valid MODE values are `legacy`, `v2`, `lossless`, `bandwidth`. Repeat over direct LAN, `adb forward tcp:18888 tcp:8088` (TCP listener), and `adb forward tcp:18888 localabstract:picapico-audio-share` (ADB listener). `python tools/pcm_receiver_smoke.py 127.0.0.1 --port 18888 --idle` checks each format and reconnect after idle timeout.

## Device checks

Test Windows 10/11 x64 and Android API 21, 26, 30, 35 and the latest available API, including ARM64-only and vendor-restricted models. Try mono/stereo, 44.1/48 kHz, USB unplug, Wi-Fi loss, host output changes, old/new version combinations, background/resume, large fonts, dark mode, and high-contrast mode.

For end-to-end latency record a reference click from the PC and the phone output into two channels of the same recorder. Hold the output device, sample rate and selected profile constant between versions. Measure cold start separately from warmed-up playback. Report median, p95 and audible dropouts from at least 20 clicks per route. Do not use packet duration or queue size as a substitute for actual latency.

## Latency triage

- Start with stereo 48 kHz, PCM v2, the phone speaker (not Bluetooth), and one receiver. Reconnect after changing the PC protocol or Android output; verify the active labels. For 44.1 kHz use a separate controlled comparison.
- Change one variable at a time: AudioTrack vs OpenSL ES vs AudioTrack requesting low latency on the same route, then USB ADB vs wireless ADB vs direct LAN with the same backend. Include reconnect, a minute of continuous playback, and resume after an interruption.
- Run `tools/collect-audio-diagnostics.ps1` against the matching Android package after the comparison. The Android queue and AudioTrack counters observe stages in the receiver; a WASAPI buffer request is not a latency measurement. Neither can see time spent before network receipt or end-to-end speaker latency.
- Compare Android 5.0/API 21 legacy compatibility, Android 8+ performance-mode fallback, and Android 15+ audio focus. Try notification audio, phone calls, background/foreground transitions, and switching audio route both with and without an active stream. Look for missing audio, playback lag growth, incorrect active labels, partial writes, or an old stream that does not close.

### Receiver task-removal regression (Android)

On a test device, keep an audible PCM stream running (one sender only). Swipe
the AudioShare task away in Recents without force-stopping the app. The stream
and its AudioShare foreground notification should both remain active. Verify
the service with `adb shell dumpsys activity services com.picapico.audioshare.official`
and look for `isForeground=true`; use the installed application's package ID
if it is not the stable APK. Then disconnect the sender: the notification
should disappear and the service should no longer be foreground. Repeat the
swipe with no PCM session: it must not promote the idle listener or leave a
PCM notification behind. A device vendor may stop the service independently;
record that behavior separately from app lifecycle failures.
