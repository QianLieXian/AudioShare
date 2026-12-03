using NAudio.CoreAudioApi;
using NAudio.Wave;
using System;
using System.Threading;

namespace AudioShare
{
    public class AudioManager
    {
        public static event EventHandler<AudioFrameEventArgs> AudioAvailable;
        public static event EventHandler Stoped;
        public static event EventHandler<int> OnVolumeNotification;
        public static event EventHandler CaptureBufferChanged;

        private static WasapiCapture _capture;
        private static int _requestedBufferMilliseconds;
        private static int _captureProducedAudio;
        public static int RequestedBufferMilliseconds => Volatile.Read(ref _requestedBufferMilliseconds);

        // NAudio's convenience WasapiLoopbackCapture always requests 100 ms and
        // polls that buffer. Explicit short polling also works on pre-1703 Windows,
        // whose loopback clients cannot rely on render event callbacks.
        private sealed class CompactLoopbackCapture : WasapiCapture
        {
            internal CompactLoopbackCapture(MMDevice device, int milliseconds)
                : base(device, false, milliseconds) { }

            protected override AudioClientStreamFlags GetAudioClientStreamFlags()
                => AudioClientStreamFlags.Loopback | base.GetAudioClientStreamFlags();
        }
        private static MMDevice _device;
        private static int _sampleRate;
        private static WaveFormat _currentFormat;
        private static ChannelRole[] _sourceRoles = ChannelRoleHelper.GetDefaultRoles(2);

        private AudioManager() { }

        public static int SampleRate => _sampleRate;
        public static WaveFormat CurrentFormat => _currentFormat;
        public static ChannelRole[] SourceRoles => _sourceRoles;

        public static void SetDevice(MMDevice device, int sampleRate)
        {
            Logger.Info("set device start");
            ReleaseCapture();
            Stoped?.Invoke(null, null);
            if (_device != null)
            {
                _device.AudioEndpointVolume.OnVolumeNotification -= OnVolumeChange;
            }
            if(device == null && sampleRate == 0)
            {
                _device?.Dispose();
            }
            VolumeTimer.Change(Timeout.Infinite, Timeout.Infinite);
            _device = device;
            OnVolumeNotification?.Invoke(null, (int)((_device?.AudioEndpointVolume.MasterVolumeLevelScalar ?? 0) * 100));
            _sampleRate = sampleRate;
            if (_device == null)
            {
                _capture = null;
                _currentFormat = null;
                _sourceRoles = ChannelRoleHelper.GetDefaultRoles(2);
                return;
            }
            int channelCount = GetChannelCount(device);
            // Prepare the format before opening the audio engine; creating the WASAPI
            // client itself may fail and is part of the same bounded fallback path.
            _currentFormat = new WaveFormat(sampleRate, 16, channelCount);
            _sourceRoles = ChannelRoleHelper.GetDefaultRoles(channelCount);
            _device.AudioEndpointVolume.OnVolumeNotification += OnVolumeChange;
            Logger.Info("set device end");
        }

        private static WasapiCapture CreateCapture(MMDevice device, int sampleRate, int channels, int bufferMs)
        {
            var capture = new CompactLoopbackCapture(device, bufferMs);
            capture.WaveFormat = new WaveFormat(sampleRate, 16, channels);
            capture.DataAvailable += SendAudioData;
            capture.RecordingStopped += RecordingStopped;
            return capture;
        }

        private static void ReleaseCapture()
        {
            var old = _capture;
            _capture = null;
            SetRequestedBuffer(0);
            if (old == null) return;
            old.DataAvailable -= SendAudioData;
            old.RecordingStopped -= RecordingStopped;
            try { old.Dispose(); }
            catch (Exception ex) { Logger.Error("WASAPI cleanup failed: " + ex.Message); }
        }

        private static void SetRequestedBuffer(int milliseconds)
        {
            if (Interlocked.Exchange(ref _requestedBufferMilliseconds, milliseconds) != milliseconds)
                CaptureBufferChanged?.Invoke(null, EventArgs.Empty);
        }

        public static bool StartCapture() =>
            StartCapture(RequestedBufferMilliseconds > 0 ? RequestedBufferMilliseconds : CaptureBufferPolicy.LowMilliseconds);

        private static bool StartCapture(int initialBufferMilliseconds)
        {
            if (_device == null || _currentFormat == null) return false;
            if (_capture != null && _capture.CaptureState != CaptureState.Stopped) return true;
            for (int bufferMs = initialBufferMilliseconds; bufferMs != 0;
                bufferMs = CaptureBufferPolicy.NextMilliseconds(bufferMs))
            {
                try
                {
                    if (_capture == null)
                    {
                        _capture = CreateCapture(_device, _sampleRate, _currentFormat.Channels, bufferMs);
                        SetRequestedBuffer(bufferMs);
                    }
                    Volatile.Write(ref _captureProducedAudio, 0);
                    _capture.StartRecording();
                    Logger.Info("WASAPI shared loopback started; requested capture buffer: ", bufferMs, "ms");
                    return true;
                }
                catch (Exception ex)
                {
                    Logger.Error("WASAPI failed with a ", bufferMs, "ms capture buffer request: ", ex.Message);
                    ReleaseCapture();
                }
            }
            return false;
        }

        private static void RecordingStopped(object sender, StoppedEventArgs args)
        {
            if (!ReferenceEquals(sender, _capture)) return;
            if (args.Exception != null)
            {
                Logger.Error("WASAPI capture stopped unexpectedly: " + args.Exception.Message);
                var nextBuffer = CaptureBufferPolicy.NextMilliseconds(RequestedBufferMilliseconds);
                bool mayRetry = Volatile.Read(ref _captureProducedAudio) == 0 &&
                    nextBuffer > 0 && AudioAvailable != null;
                ReleaseCapture();
                if (mayRetry && StartCapture(nextBuffer)) return;
                Stoped?.Invoke(null, EventArgs.Empty);
            }
            else if (AudioAvailable != null && !StartCapture())
            {
                Stoped?.Invoke(null, EventArgs.Empty);
            }
        }

        internal static void StopCaptureIfIdle()
        {
            if (AudioAvailable == null) StopCapture();
        }

        public static void StopCapture()
        {
            try
            {
                _capture?.StopRecording();
            }
            catch (Exception)
            {

            }
        }

        private static int _lastVolume;
        private static readonly Timer VolumeTimer = new Timer(_ =>
            OnVolumeNotification?.Invoke(null, Volatile.Read(ref _lastVolume)),
            null, Timeout.Infinite, Timeout.Infinite);

        private static void OnVolumeChange(AudioVolumeNotificationData data)
        {
            Volatile.Write(ref _lastVolume, data.Muted ? 0 : (int)(data.MasterVolume * 100));
            // One reusable timer avoids allocating a task and cancellation source
            // for every notification during a rapid Windows volume-slider drag.
            VolumeTimer.Change(125, Timeout.Infinite);
        }

        private static int GetChannelCount(MMDevice device)
        {
            try
            {
                using (var client = device?.AudioClient)
                {
                    int channels = client?.MixFormat?.Channels ?? 2;
                    if (channels <= 0) channels = 2;
                    if (channels > 8) channels = 8;
                    return channels;
                }
            }
            catch (Exception)
            {
                return 2;
            }
        }

        private static void SendAudioData(object sender, WaveInEventArgs e)
        {
            if (e.BytesRecorded <= 0 || !ReferenceEquals(sender, _capture)) return;
            var format = _currentFormat;
            if (format == null) return;
            var handlers = AudioAvailable;
            if (handlers == null) return;
            Volatile.Write(ref _captureProducedAudio, 1);
            var channelRoles = ChannelRoleHelper.EnsureLength(_sourceRoles, format.Channels);
            handlers(null, new AudioFrameEventArgs(e.Buffer, e.BytesRecorded, format, channelRoles));
        }
    }
}
