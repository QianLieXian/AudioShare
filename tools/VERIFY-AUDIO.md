# AudioShare 1.8.0 verification

## Reproducible checks

1. **Protocols and malformed input:** `python -m unittest discover -s tools -p 'test_pcm_probe.py' -v`; run the .NET sender harness with `dotnet run --project tools/pcm-sender-tests/PcmSender.Tests.csproj`. Android tests cover bounded queues, framing, invalid lengths, inflation limits, and G.711.
2. **Android:** use SDK 36, Build Tools 36.0.0, NDK 28.2.13676358, CMake 3.22.1 and JDK 17 or newer. From `android/`, run `./gradlew :app:testReleaseUnitTest :app:lintRelease`; sign with the same private project key on each release. Set `AUDIOSHARE_KEYSTORE`, `AUDIOSHARE_KEYSTORE_PASSWORD`, `AUDIOSHARE_KEY_ALIAS`, and `AUDIOSHARE_KEY_PASSWORD` before running `./gradlew :app:assembleRelease`. Never put the keystore or credentials in source, CI logs, or downloadable release assets.
3. **Windows:** run `dotnet run --project tools/adb-discovery-tests/AdbDiscoveryTests.csproj`; publish with `.NET 10`: `dotnet publish windows/AudioShare.csproj -c Release -f net10.0-windows10.0.19041.0 -r win-x64 --self-contained true -p:PublishSingleFile=true`. Legacy build: `dotnet build windows/AudioShare.csproj -c Release -f net462 -p:LangVersion=latest`.
4. **Artifacts:** verify package ID, signature, ABIs, and 16 KiB ELF/ZIP alignment. Verify the Windows ZIPs and SHA-256 checksums against the published files.
5. **Real devices:** execute the matrix below. Passing a protocol probe confirms the receiver handshake and packet transport, not that sound was heard.

The signed Android APK uses `com.picapico.audioshare.stable`. It installs alongside old versions, but only one receiver should run because listeners share ports. Initial settings do not migrate automatically. Disable the original receiver before starting the new one. Do not expose any receiver port to the internet.

## Route and protocol matrix

- **USB ADB:** data-capable cable plus explicit authorization. A charge-only cable will not expose a wired ADB device. No changes to debugging permissions are made by AudioShare.
- **Wireless ADB:** Android 11+ pairing is handled by Android and official Platform-Tools. AudioShare uses only authorized and connected devices. Older authorized TCP ADB devices can negotiate compatible modes.
- **Direct LAN:** use the IP shown in the Android receiver, with no ADB needed. Use a trusted private network. These streaming protocols do not encrypt audio.
- **Automatic protocol choice:** compatible mode remains available on all routes. Auto can prefer lossless on eligible wireless ADB, and low-latency PCM on USB/LAN. Automatic mode never selects lossy audio. Manual choices include legacy PCM, low-latency PCM, lossless Deflate with raw fallback, and G.711 µ-law bandwidth-saving audio.
- **Probe:** `python tools/pcm_probe.py HOST --protocol MODE`; valid MODE values are `legacy`, `v2`, `lossless`, `bandwidth`. Repeat over local ADB forward to the receiver and directly over LAN.

## Device checks

Test Windows 10/11 x64 and Android API 21, 26, 30, 35 and the latest available API, including ARM64-only and vendor-restricted models. Try mono/stereo, 44.1/48 kHz, USB unplug, Wi-Fi loss, host output changes, old/new version combinations, background/resume, large fonts, dark mode, and high-contrast mode.

For end-to-end latency record a reference click from the PC and the phone output into two channels of the same recorder. Hold the output device, sample rate and selected profile constant between versions. Measure cold start separately from warmed-up playback. Report median, p95 and audible dropouts from at least 20 clicks per route. Do not use packet duration or queue size as a substitute for actual latency.
