using NAudio.CoreAudioApi;
using NAudio.Wave;
using System;
using System.Threading;
using System.Threading.Tasks;

namespace AudioShare
{
    public class AudioManager
    {
        public static event EventHandler<AudioFrameEventArgs> AudioAvailable;
        public static event EventHandler Stoped;
        public static event EventHandler<int> OnVolumeNotification;

        private static WasapiCapture _capture;
        private const int LowLatencyCaptureMs = 20;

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
            if (_capture != null)
            {
                _capture.DataAvailable -= SendAudioData;
                _capture.RecordingStopped -= RecordingStopped;
            }
            _capture?.Dispose();
            _capture = null;
            Stoped?.Invoke(null, null);
            if (_device != null)
            {
                _device.AudioEndpointVolume.OnVolumeNotification -= OnVolumeChange;
            }
            if(device == null && sampleRate == 0)
            {
                _device?.Dispose();
            }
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
            _capture = CreateCapture(device, sampleRate, channelCount, LowLatencyCaptureMs);
            _currentFormat = _capture.WaveFormat;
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

        public static bool StartCapture()
        {
            if (_capture == null) return false;
            if (_capture.CaptureState != CaptureState.Stopped) return true;
            try
            {
                _capture.StartRecording();
                return true;
            }
            catch (Exception shortBufferError)
            {
                Logger.Info("Low-latency WASAPI init failed; retrying standard buffer: " + shortBufferError.Message);
                var failed = _capture;
                failed.DataAvailable -= SendAudioData;
                failed.RecordingStopped -= RecordingStopped;
                try { failed.Dispose(); }
                catch (Exception e) { Logger.Debug("WASAPI cleanup failed: " + e.Message); }
                _capture = null;
                try
                {
                    _capture = CreateCapture(_device, _sampleRate, _currentFormat.Channels, 100);
                    _capture.StartRecording();
                    return true;
                }
                catch (Exception retryError)
                {
                    Logger.Error("WASAPI fallback failed: " + retryError.Message);
                    try { _capture?.Dispose(); } catch (Exception ignored) { Logger.Debug(ignored.Message); }
                    _capture = null;
                    return false;
                }
            }
        }

        private static void RecordingStopped(object sender, StoppedEventArgs args)
        {
            if (!ReferenceEquals(sender, _capture)) return;
            if (args.Exception != null)
            {
                Logger.Error("WASAPI capture stopped unexpectedly: " + args.Exception.Message);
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

        private static CancellationTokenSource SetRemoteVolumeCancel = null;
        private static async void OnVolumeChange(AudioVolumeNotificationData data)
        {
            SetRemoteVolumeCancel?.Cancel();
            SetRemoteVolumeCancel = new CancellationTokenSource();
            CancellationToken token = SetRemoteVolumeCancel.Token;
            await Task.Delay(200);
            if (token.IsCancellationRequested) return;
            OnVolumeNotification?.Invoke(null, data.Muted ? 0 : (int)(data.MasterVolume * 100));
        }

        private static int GetChannelCount(MMDevice device)
        {
            try
            {
                int channels = device?.AudioClient?.MixFormat?.Channels ?? 2;
                if (channels <= 0) channels = 2;
                if (channels > 8) channels = 8;
                return channels;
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
            var channelRoles = ChannelRoleHelper.EnsureLength(_sourceRoles, format.Channels);
            handlers(null, new AudioFrameEventArgs(e.Buffer, e.BytesRecorded, format, channelRoles));
        }
    }
}
