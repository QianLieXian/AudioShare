# AudioShare 1.8.0 preview verification

## Build and automated checks

1. **Protocol fixtures:** `python -m unittest discover -s tools -p 'test_pcm_probe.py' -v` and `dotnet run --project tools/pcm-sender-tests/PcmSender.Tests.csproj`.
2. **Android:** with SDK 36, Build Tools 36.0.0, NDK 28.2.13676358, CMake 3.22.1 and JDK 17 or later, run `./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug -PaudioSharePreview=true` from `android/`.
3. **Windows:** run `dotnet run --project tools/adb-discovery-tests/AdbDiscoveryTests.csproj`, build both target frameworks in `windows/AudioShare.csproj`; publish the modern x64 target with `dotnet publish windows/AudioShare.csproj -c Release -f net6.0-windows10.0.17763.0 -r win-x64 --self-contained true -p:PublishSingleFile=true`. Test the output on actual Windows before approving a stable release.
4. **Artifacts:** verify architecture and APK manifest, signature and ABIs, then verify SHA-256 against the published checksum file.
5. **Device matrix:** use the cases below. A green build or a successful protocol probe is not proof of sound output, sync or end-to-end latency.

The preview APK uses a separate Android application ID. It can coexist with a previous release, but the apps cannot both bind the same listener port. Stop the existing receiver before starting the preview. Do not treat the preview as an in-place update or a production-signing artifact.

## Device checks

- Windows 10/11 x64, Android 5–7 legacy output, Android 8–10, Android 11–14, Android 15+ including the latest available Android version. Include one ARM64-only device and one device with vendor restrictions. Compile SDK/min SDK alone do not establish that a phone was tested.
- Compare **USB debugging authorized**, **USB charge-only/offline/unauthorized**, **Android 11+ wireless debugging paired/unpaired**, and **LAN without any ADB available**. Repeat after unplug, reconnect, sleep, or network loss. Verify the shown route and that manual selection does not silently switch routes.
- Test new PC/new Android, old PC/new Android, and new PC/old Android. Probe both modes before measuring audio:
  `python tools/pcm_probe.py HOST --protocol v2` and
  `python tools/pcm_probe.py HOST --protocol legacy`.
  With an authorized device, the same probe can use a local ADB forward to the receiver port.
- Test music, silence, notification bursts, 44.1/48 kHz, stereo/mono and changing active audio devices. Screen rotation, background/resume, dark mode and large fonts must not stop playback or freeze controls.
- For end-to-end latency, record a reference click from the PC and the phone output into two channels of the same recorder, or use a single recording with a separately audible reference click. Keep the output device, sample rate, buffer choice and phone unchanged between versions. Measure cold start separately from warmed-up playback. Report median, p95 and audible dropouts for at least 20 clicks per connection route. Do not report packet duration or queue limits as end-to-end milliseconds.
