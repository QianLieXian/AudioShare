using Microsoft.Toolkit.Uwp.Notifications;
using NAudio.CoreAudioApi;
using System;
using System.Collections.Generic;
using System.Collections.ObjectModel;
using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Threading;
using DeviceState = NAudio.CoreAudioApi.DeviceState;
using NamePair = System.Collections.Generic.KeyValuePair<string, string>;
using SampleRatePair = System.Collections.Generic.KeyValuePair<int, string>;
using PathPair = System.Collections.Generic.KeyValuePair<AudioShare.ConnectionPath, string>;
using ProtocolPair = System.Collections.Generic.KeyValuePair<AudioShare.PcmModePreference, string>;

namespace AudioShare
{
    public class Model : INotifyPropertyChanged
    {
        public event PropertyChangedEventHandler PropertyChanged;
        private readonly Settings _settings = Settings.Load();

        private readonly Dispatcher _dispatcher;
        private readonly DispatcherTimer _deviceTimer;
        private volatile bool _shutdown;
        private const int MaxLanDevices = 64;
        private const string NewLanAddress = "IP:8088";
        private UdpClient _udpListener;
        public Model()
        {
            _dispatcher = Dispatcher.CurrentDispatcher;
            AudioManager.OnVolumeNotification += OnVolumeChanged;
            AudioManager.CaptureBufferChanged += OnCaptureBufferChanged;
            ToastNotificationManagerCompat.OnActivated += OnToastActivated;
            _ = ListenForReceiversAsync();
            _deviceTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(5) };
            _deviceTimer.Tick += (sender, args) =>
            {
                if (SelectedPath != ConnectionPath.Lan && AudioEnabled)
                    _ = RefreshSpeakers();
            };
            _deviceTimer.Start();
        }

        private void OnToastActivated(ToastNotificationActivatedEventArgsCompat e)
        {
            _ = _dispatcher.InvokeAsync(() =>
            {
                if (_shutdown) return;
                var speaker = Speakers.FirstOrDefault(m => m.UnConnected && m.Id == e.Argument);
                if (speaker != null) _ = speaker.Connect();
            });
        }

        private async Task ListenForReceiversAsync()
        {
            for (int i = 58261; i < 58271; i++)
            {
                try
                {
                    _udpListener = new UdpClient(i);
                    break;
                }
                catch (SocketException)
                {
                    // Another instance may already be using this port.
                }
            }
            if (_udpListener == null) return;
            try
            {
                while (!_shutdown)
                {
                    var result = await _udpListener.ReceiveAsync().ConfigureAwait(false);
                    if (!LanDiscoveryAnnouncement.TryReadAudioPort(result.Buffer, out int port))
                        continue;
                    await _dispatcher.InvokeAsync(() =>
                    {
                        if (!_shutdown)
                            AddIPSpeaker(result.RemoteEndPoint.Address, port);
                    });
                }
            }
            catch (ObjectDisposedException)
            {
                // Application shutdown disposes the pending ReceiveAsync.
            }
            catch (Exception ex)
            {
                if (!_shutdown) Logger.Error("Discovery stopped: " + ex.Message);
            }
        }

        private void OnCaptureBufferChanged(object sender, EventArgs e)
        {
            _ = _dispatcher.InvokeAsync(() =>
            {
                if (!_shutdown) OnPropertyChanged(nameof(CaptureLabel));
            });
        }

        private void OnVolumeChanged(object sender, int volume)
        {
            _ = _dispatcher.InvokeAsync(() =>
            {
                if (!_shutdown && VolumeFollowSystem) Volume = volume;
            });
        }

        private readonly List<MMDevice> _audioDevices = new List<MMDevice>();
        public ObservableCollection<NamePair> AudioDevices { get; private set; } = new ObservableCollection<NamePair>();
        public ObservableCollection<Speaker> Speakers { get; private set; } = new ObservableCollection<Speaker>();
        public ObservableCollection<SampleRatePair> SampleRates => new ObservableCollection<SampleRatePair>()
        {
            new SampleRatePair(192000, "192kHz"),
            new SampleRatePair(176400, "176.4kHz"),
            new SampleRatePair(96000, "96kHz"),
            new SampleRatePair(48000, "48kHz"),
            new SampleRatePair(44100, "44.1kHz"),
            new SampleRatePair(16000, "16kHz"),
            new SampleRatePair(8000, "8kHz"),
        };
        public ImageSource Icon => Utils.AppIcon;
        public string Title => Languages.Language.GetLanguageText("title") + " " + Utils.VersionName;
        public void UpdateTitle()
        {
            OnPropertyChanged(nameof(Title));
            OnPropertyChanged(nameof(ConnectionPaths));
            OnPropertyChanged(nameof(PathMode));
            OnPropertyChanged(nameof(DiscoveryStatus));
            OnPropertyChanged(nameof(AutoConnectCaption));
            OnPropertyChanged(nameof(SessionLabel));
            OnPropertyChanged(nameof(RouteHint));
            OnPropertyChanged(nameof(ProtocolModes));
            OnPropertyChanged(nameof(ProtocolMode));
            OnPropertyChanged(nameof(ProtocolHint));
            OnPropertyChanged(nameof(CaptureLabel));
        }
        public bool IsStartup
        {
            get => IsStartupEnabled();
            set
            {
                try { SetStartup(value); }
                catch (Exception ex) { Logger.Error("Startup setting: " + ex.Message); }
            }
        }
        private int _connectedCount = 0;
        public bool Connected => _connectedCount > 0;
        public bool AudioEnabled => _connectedCount <= 0 && _connectingCount <= 0 && !_autoConnecting;
        public bool UnConnected => _connectedCount <= 0;
        public string SessionLabel => Connected ? string.Format(Text("stateActive"), _connectedCount) :
            _connectingCount > 0 || _autoConnecting ? Text("stateConnecting") : Text("stateIdle");
        public int ConnectedCount
        {
            get => _connectedCount;
            set
            {
                _connectedCount = value;
                OnPropertyChanged(nameof(ConnectedCount));
                OnPropertyChanged(nameof(Connected));
                OnPropertyChanged(nameof(SessionLabel));
                OnPropertyChanged(nameof(CaptureLabel));
                OnPropertyChanged(nameof(HasProtocolPending));
                OnPropertyChanged(nameof(UnConnected));
                OnPropertyChanged(nameof(AudioEnabled));
            }
        }
        private int _connectingCount = 0;
        public int ConnectingCount
        {
            get => _connectingCount;
            set
            {
                _connectingCount = value;
                OnPropertyChanged(nameof(AudioEnabled));
                OnPropertyChanged(nameof(ProtocolEditable));
                OnPropertyChanged(nameof(SessionLabel));
            }
        }
        public NamePair AudioSelected
        {
            get => AudioDevices.FirstOrDefault(m => m.Key == _settings.AudioId);
            set
            {
                _settings.AudioId = value.Key;
                var mDevice = _audioDevices.FirstOrDefault(m => m.ID == _settings.AudioId);
                if (VolumeFollowSystem)
                {
                    try
                    {
                        Volume = mDevice.AudioEndpointVolume.Mute ? 0 : (int)(mDevice.AudioEndpointVolume.MasterVolumeLevelScalar * 100);
                    }
                    catch (Exception)
                    {
                    }
                }
                Stop();
                AudioManager.SetDevice(mDevice, _settings.SampleRate);
                OnPropertyChanged(nameof(AudioSelected));
            }
        }
        public SampleRatePair SampleRate
        {
            get => SampleRates.FirstOrDefault(m => m.Key == _settings.SampleRate);
            set
            {
                if (value.Key <= 0 || _settings.SampleRate == value.Key) return;
                _settings.SampleRate = value.Key;
                var mDevice = _audioDevices.FirstOrDefault(m => m.ID == _settings.AudioId);
                Stop();
                AudioManager.SetDevice(mDevice, _settings.SampleRate);
            }
        }
        public int Volume
        {
            get => _settings.Volume;
            set
            {
                value = Math.Max(0, Math.Min(100, value));
                if (_settings.Volume == value) return;
                _settings.Volume = value;
                OnPropertyChanged(nameof(Volume));
                foreach (var speaker in Speakers)
                {
                    if (speaker.Connected)
                    {
                        speaker.SetVolume(value);
                    }
                }
            }
        }
        private bool _adbLoading;
        public bool AdbLoading
        {
            get => _adbLoading;
            private set
            {
                if (_adbLoading == value) return;
                _adbLoading = value;
                OnPropertyChanged(nameof(AdbLoading));
                CommandManager.InvalidateRequerySuggested();
            }
        }

        public IReadOnlyList<PathPair> ConnectionPaths => new[]
        {
            new PathPair(ConnectionPath.Auto, Text("pathAuto")),
            new PathPair(ConnectionPath.UsbAdb, Text("pathUsb")),
            new PathPair(ConnectionPath.WirelessAdb, Text("pathWireless")),
            new PathPair(ConnectionPath.Lan, Text("pathLan"))
        };

        public PathPair PathMode
        {
            get => ConnectionPaths.FirstOrDefault(path => path.Key == SelectedPath);
            set
            {
                if (string.IsNullOrEmpty(value.Value) || _settings.ConnectionPath == value.Key) return;
                ResetSpeakerSetting();
                _settings.ConnectionPath = value.Key;
                OnPropertyChanged(nameof(PathMode));
                OnPropertyChanged(nameof(RouteHint));
                OnPropertyChanged(nameof(AddIPSpeakerVisible));
                OnPropertyChanged(nameof(AutoConnectVisible));
                SaveSettings();
                UpdateSpeakerList();
                _ = RefreshSpeakers();
            }
        }

        private ConnectionPath SelectedPath =>
            Enum.IsDefined(typeof(ConnectionPath), _settings.ConnectionPath) ? _settings.ConnectionPath : ConnectionPath.Auto;
        private bool IncludesLan => SelectedPath == ConnectionPath.Auto || SelectedPath == ConnectionPath.Lan;
        public bool AddIPSpeakerVisible => IncludesLan;
        public bool AutoConnectVisible => SelectedPath == ConnectionPath.Auto;

        public string RouteHint => Text(SelectedPath == ConnectionPath.UsbAdb ? "routeUsbHint" :
            SelectedPath == ConnectionPath.WirelessAdb ? "routeWifiHint" :
            SelectedPath == ConnectionPath.Lan ? "routeLanHint" : "routeAutoHint");

        public IReadOnlyList<ProtocolPair> ProtocolModes => new[]
        {
            new ProtocolPair(PcmModePreference.Auto, Text("modeAuto")),
            new ProtocolPair(PcmModePreference.Realtime, Text("modeRealtime")),
            new ProtocolPair(PcmModePreference.Lossless, Text("modeLossless")),
            new ProtocolPair(PcmModePreference.LowBandwidth, Text("modeBandwidth")),
            new ProtocolPair(PcmModePreference.Legacy, Text("modeLegacy"))
        };

        private PcmModePreference SelectedProtocol => _settings.ProtocolMode.HasValue &&
            Enum.IsDefined(typeof(PcmModePreference), _settings.ProtocolMode.Value) ? _settings.ProtocolMode.Value :
            _settings.PreferLegacyProtocol ? PcmModePreference.Legacy : PcmModePreference.Auto;

        public ProtocolPair ProtocolMode
        {
            get => ProtocolModes.FirstOrDefault(pair => pair.Key == SelectedProtocol);
            set
            {
                if (!ProtocolEditable || string.IsNullOrEmpty(value.Value) || value.Key == SelectedProtocol) return;
                _settings.ProtocolMode = value.Key;
                _settings.PreferLegacyProtocol = value.Key == PcmModePreference.Legacy;
                foreach (var speaker in Speakers) speaker.ModePreference = value.Key;
                OnPropertyChanged(nameof(ProtocolMode));
                OnPropertyChanged(nameof(ProtocolHint));
                OnPropertyChanged(nameof(HasProtocolPending));
                SaveSettings();
            }
        }

        public bool ProtocolEditable => !_autoConnecting && _connectingCount == 0;
        public bool HasProtocolPending => Speakers.Any(speaker =>
            speaker.Connected && speaker.ActiveRequestedMode.HasValue && speaker.ActiveRequestedMode.Value != SelectedProtocol);
        public string CaptureLabel
        {
            get
            {
                int requested = AudioManager.RequestedBufferMilliseconds;
                return Connected && requested > 0 ? string.Format(Text("captureLive"), requested) : Text("captureStandby");
            }
        }

        public string ProtocolHint => Text(SelectedProtocol == PcmModePreference.Legacy ? "modeLegacyHint" :
            SelectedProtocol == PcmModePreference.Realtime ? "modeRealtimeHint" :
            SelectedProtocol == PcmModePreference.Lossless ? "modeLosslessHint" :
            SelectedProtocol == PcmModePreference.LowBandwidth ? "modeBandwidthHint" : "modeAutoHint");

        private string _discoveryStatusKey = "discoveryReady";
        private object[] _discoveryStatusArgs = new object[0];
        public string DiscoveryStatus => string.Format(Text(_discoveryStatusKey), _discoveryStatusArgs);

        private void SetDiscoveryStatus(string key, params object[] args)
        {
            _discoveryStatusKey = key;
            _discoveryStatusArgs = args;
            OnPropertyChanged(nameof(DiscoveryStatus));
        }

        private static string Text(string key) => Languages.Language.GetLanguageText(key);

        public bool VolumeFollowSystem
        {
            get => _settings.VolumeFollowSystem;
            set
            {
                _settings.VolumeFollowSystem = value;
                if (value)
                {
                    var mDevice = _audioDevices.FirstOrDefault(m => m.ID == _settings.AudioId);
                    if (VolumeFollowSystem)
                    {
                        try
                        {
                            Volume = mDevice.AudioEndpointVolume.Mute ? 0 : (int)(mDevice.AudioEndpointVolume.MasterVolumeLevelScalar * 100);
                        }
                        catch (Exception)
                        {
                        }
                    }
                }
                OnPropertyChanged(nameof(VolumeCustom));
            }
        }
        public bool VolumeCustom => !_settings.VolumeFollowSystem;

        public bool AcrylicVisible => Utils.IsAcrylicSupported;

        public bool Acrylic
        {
            get => _settings.Acrylic;
            set
            {
                _settings.Acrylic = value;
                OnPropertyChanged(nameof(Acrylic));
                SaveSettings();
            }
        }

        public RelayCommand RefreshAudiosCommand => new RelayCommand(RefreshAudios, CanRefreshAudios);

        public RelayCommand RefreshSpeakersCommand => new RelayCommand(RefreshSpeakers, CanRefreshSpeakers);

        public RelayCommand AddIPSpeakerCommand => new RelayCommand(AddIPSpeaker, CanAddIPSpeaker);

        public void RefreshAudios()
        {
            RefreshAudios(null);
        }

        public void Stop()
        {
            foreach (var speaker in Speakers)
            {
                _ = speaker.DisconnectAsync();
            }
        }

        private bool _refreshingSpeakers;
        private bool _autoConnecting;
        private bool _cancelAuto;
        private Speaker _autoSpeaker;
        private List<AdbDeviceInfo> _adbDevices = new List<AdbDeviceInfo>();
        private readonly Dictionary<string, KeyValuePair<int, DateTime>> _receiverSdks =
            new Dictionary<string, KeyValuePair<int, DateTime>>(StringComparer.Ordinal);
        public bool CanConnectManually => !_autoConnecting;
        public bool HasConfiguredReceivers => Speakers.Any(x => x.ChannelSelected.Key != AudioChannel.None && x.Id != NewLanAddress);
        public string AutoConnectCaption => Text(_autoConnecting ? "cancelConnect" : "autoConnect");
        public RelayCommand ConnectPreferredCommand => new RelayCommand(sender =>
        {
            if (_autoConnecting)
            {
                _cancelAuto = true;
                if (_autoSpeaker != null) _ = _autoSpeaker.DisconnectAsync();
            }
            else _ = ConnectPreferredAsync();
        }, _ => _autoConnecting || (AudioEnabled && !_refreshingSpeakers &&
            Speakers.Any(x => x.Id != NewLanAddress) && AutoConnectVisible));

        public async Task RefreshSpeakers()
        {
            if (_shutdown || _refreshingSpeakers) return;
            _refreshingSpeakers = true;
            try
            {
                ResetSpeakerSetting();
                if (SelectedPath == ConnectionPath.Lan)
                {
                    SetDiscoveryStatus("discoveryLan");
                    UpdateSpeakerList();
                    return;
                }
                string adbPath = await Task.Run(() => Utils.FindAdbPath());
                if (_shutdown) return;
                if (string.IsNullOrWhiteSpace(adbPath))
                {
                    _adbDevices.Clear();
                    SetDiscoveryStatus(SelectedPath == ConnectionPath.Lan ? "discoveryLan" : "discoveryNoAdb");
                    UpdateSpeakerList();
                    return;
                }
                AdbLoading = true;
                var devices = await AdbDeviceDiscovery.ScanAsync(adbPath, Utils.AdbServerPort);
                if (_shutdown) return;
                _adbDevices = devices;
                var onlineSerials = new HashSet<string>(devices.Where(x => x.State == "device").Select(x => x.Serial), StringComparer.Ordinal);
                foreach (var expired in _receiverSdks.Keys.Where(serial => !onlineSerials.Contains(serial)).ToList())
                    _receiverSdks.Remove(expired);
                var candidates = AdbDeviceDiscovery.OrderedOnline(devices, SelectedPath)
                    .Where(x => !_receiverSdks.TryGetValue(x.Serial, out var cache) || cache.Value < DateTime.UtcNow)
                    .Take(8).ToArray();
                if (candidates.Length > 0 && SelectedPath != ConnectionPath.Lan)
                {
                    SetDiscoveryStatus("discoveryProbing");
                    UpdateSpeakerList();
                    // Capability queries are short, parallel and rate-limited; no shell probe for unauthorised devices.
                    for (int i = 0; i < candidates.Length; i += 4)
                    {
                        var batch = candidates.Skip(i).Take(4).ToArray();
                        var levels = await Task.WhenAll(batch.Select(x => AdbDeviceDiscovery.ReadSdkAsync(adbPath, Utils.AdbServerPort, x.Serial)));
                        if (_shutdown) return;
                        for (int j = 0; j < levels.Length; ++j)
                            _receiverSdks[batch[j].Serial] = new KeyValuePair<int, DateTime>(levels[j],
                                DateTime.UtcNow.AddSeconds(levels[j] > 0 ? 300 : 30));
                    }
                }
                if (SelectedPath == ConnectionPath.Lan)
                    SetDiscoveryStatus("discoveryLan");
                else
                {
                    var current = devices.Where(x => AdbDeviceDiscovery.MatchesPath(x, SelectedPath)).ToList();
                    int unsupported = current.Count(x => x.State == "device" && !AdbDeviceDiscovery.CanRunReceiver(SdkFor(x.Serial)));
                    int online = current.Count(x => x.State == "device") - unsupported;
                    int unauthorized = current.Count(x => x.State == "unauthorized" || x.State == "no");
                    SetDiscoveryStatus("discoveryCompatibility", online, unauthorized, unsupported);
                }
                UpdateSpeakerList();
            }
            catch (Exception ex)
            {
                if (!_shutdown)
                {
                    Logger.Error("ADB device refresh: " + ex.Message);
                    SetDiscoveryStatus(SelectedPath == ConnectionPath.Lan ? "discoveryLan" : "discoveryError");
                }
            }
            finally
            {
                _refreshingSpeakers = false;
                AdbLoading = false;
                CommandManager.InvalidateRequerySuggested();
            }
        }

        private Speaker NewSpeaker(string id, string label, AudioChannel channel)
        {
            var speaker = label == null ? new Speaker(_dispatcher, id, channel)
                : new Speaker(_dispatcher, id, label, channel);
            speaker.ModePreference = SelectedProtocol;
            speaker.ReceiverPathLabel = label == null ? Text("pathLan") : string.Empty;
            speaker.Remove += OnRemoveSpeaker;
            speaker.ConnectStatusChanged += OnConnectStatusChanged;
            return speaker;
        }

        private int SdkFor(string serial) => _receiverSdks.TryGetValue(serial, out var value) ? value.Key : 0;
        private string ReceiverPathText(AdbDeviceInfo item) => Text(item.Serial.StartsWith("emulator-", StringComparison.OrdinalIgnoreCase)
            ? "pathEmulator" : item.Wireless ? "pathWireless" : "pathUsb");

        private void UpdateSpeakerList()
        {
            // Preserve selection, text edits and existing streams while polling.
            var existing = Speakers.ToList();
            var desired = new List<Speaker>();
            var adb = AdbDeviceDiscovery.OrderedOnline(_adbDevices, SelectedPath);
            foreach (var item in adb)
            {
                var sdk = SdkFor(item.Serial);
                if (!AdbDeviceDiscovery.CanRunReceiver(sdk)) continue;
                var speaker = existing.FirstOrDefault(x => x.IsAdbTransport && x.Id == item.Serial);
                if (speaker == null)
                {
                    var saved = _settings.AdbDevices.FirstOrDefault(x => x.Id == item.Serial);
                    speaker = NewSpeaker(item.Serial, item.Label, saved?.Channel ?? AudioChannel.None);
                }
                speaker.ReceiverPathLabel = ReceiverPathText(item);
                speaker.SetDetectedSdk(sdk);
                desired.Add(speaker);
            }

            if (IncludesLan)
            {
                var addresses = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
                foreach (var item in _settings.IPDevices.Take(MaxLanDevices))
                {
                    if (string.IsNullOrWhiteSpace(item.Id) || !addresses.Add(item.Id)) continue;
                    desired.Add(existing.FirstOrDefault(x => !x.IsAdbTransport &&
                        string.Equals(x.Id, item.Id, StringComparison.OrdinalIgnoreCase))
                        ?? NewSpeaker(item.Id, null, item.Channel));
                }
            }

            // A failed/offline discovery does not tear down a healthy active socket.
            desired.AddRange(existing.Where(x => (x.Connected || x.Connecting) && !desired.Contains(x)));
            foreach (var speaker in existing.Where(x => !desired.Contains(x)))
            {
                Speakers.Remove(speaker);
                speaker.Remove -= OnRemoveSpeaker;
                speaker.ConnectStatusChanged -= OnConnectStatusChanged;
                speaker.Dispose();
            }
            for (int i = 0; i < desired.Count; i++)
            {
                int current = Speakers.IndexOf(desired[i]);
                if (current < 0) Speakers.Insert(i, desired[i]);
                else if (current != i) Speakers.Move(current, i);
            }
        }

        public async Task ConnectPreferredAsync(bool allowUnconfigured = true)
        {
            if (_shutdown || !AudioEnabled || _refreshingSpeakers || !AutoConnectVisible) return;
            _autoConnecting = true;
            _cancelAuto = false;
            OnPropertyChanged(nameof(AutoConnectCaption));
            OnPropertyChanged(nameof(SessionLabel));
            OnPropertyChanged(nameof(AudioEnabled));
            OnPropertyChanged(nameof(ProtocolEditable));
            OnPropertyChanged(nameof(CanConnectManually));
            CommandManager.InvalidateRequerySuggested();
            try
            {
                // The device list is ranked USB, paired wireless ADB, then direct LAN.
                var candidates = Speakers.Where(x => x.Id != NewLanAddress &&
                    (!x.IsAdbTransport || AdbDeviceDiscovery.CanRunReceiver(SdkFor(x.Id))) &&
                    (allowUnconfigured || x.ChannelSelected.Key != AudioChannel.None)).ToList();
                // Cap each route, not the entire list, so a succession of bad USB entries can't mask LAN fallback.
                var preferred = candidates.GroupBy(speaker => !speaker.IsAdbTransport ? 2 :
                    _adbDevices.Any(device => device.Serial == speaker.Id && device.Wireless) ? 1 : 0)
                    .OrderBy(group => group.Key).SelectMany(group => group.Take(2)).ToList();
                foreach (var speaker in preferred)
                {
                    if (_shutdown || _cancelAuto) break;
                    _autoSpeaker = speaker;
                    if (speaker.ChannelSelected.Key == AudioChannel.None)
                        speaker.ChannelSelected = speaker.Channels.First(x => x.Key == AudioChannel.Stereo);
                    SetDiscoveryStatus("discoveryConnecting", speaker.Display);
                    await speaker.Connect();
                    await _dispatcher.InvokeAsync(() => { });
                    if (!_cancelAuto && speaker.Connected)
                    {
                        SetDiscoveryStatus("discoverySelected", speaker.Display);
                        return;
                    }
                }
                SetDiscoveryStatus(_cancelAuto ? "discoveryCancelled" : "discoveryNoConnection");
            }
            catch (Exception ex)
            {
                Logger.Error("Auto connect: " + ex.Message);
                SetDiscoveryStatus("discoveryNoConnection");
            }
            finally
            {
                _autoSpeaker = null;
                _autoConnecting = false;
                OnPropertyChanged(nameof(AutoConnectCaption));
                OnPropertyChanged(nameof(SessionLabel));
                OnPropertyChanged(nameof(AudioEnabled));
                OnPropertyChanged(nameof(ProtocolEditable));
                OnPropertyChanged(nameof(CanConnectManually));
                CommandManager.InvalidateRequerySuggested();
            }
        }

        private void AddIPSpeaker(object sender)
        {
            if (!IncludesLan) return;
            ResetSpeakerSetting();
            if (_settings.IPDevices.Count >= MaxLanDevices) return;
            // Insert an editable address without assuming a specific home subnet.
            string id = NewLanAddress;
            if (_settings.IPDevices.Any(m => m.Id == id)) return;
            var speaker = NewSpeaker(id, null, AudioChannel.None);
            _settings.IPDevices.Add(new Settings.Device(id, AudioChannel.None));
            Speakers.Add(speaker);
        }

        private void AddIPSpeaker(IPAddress ip, int port)
        {
            string id = ip.AddressFamily == AddressFamily.InterNetworkV6 ? $"[{ip}]:{port}" : $"{ip}:{port}";
            if (_settings.IPDevices.Any(m => m.Id == id) || _settings.IPDevices.Count >= MaxLanDevices) return;
            _settings.IPDevices.Add(new Settings.Device(id, AudioChannel.None));
            if (IncludesLan && !Speakers.Any(x => !x.IsAdbTransport && x.Id == id))
                Speakers.Add(NewSpeaker(id, null, AudioChannel.None));
            CommandManager.InvalidateRequerySuggested();
        }

        private void RefreshSpeakers(object sender)
        {
            _ = RefreshSpeakers();
        }

        public void ResetSpeakerSetting()
        {
            if (IncludesLan && Speakers.Any(speaker => !speaker.IsAdbTransport))
            {
                _settings.IPDevices = Speakers.Where(x => !x.IsAdbTransport && !string.IsNullOrWhiteSpace(x.Id))
                    .GroupBy(x => x.Id, StringComparer.OrdinalIgnoreCase)
                    .Select(g => new Settings.Device(g.Key, g.First().ChannelSelected.Key)).ToList();
            }
            foreach (var speaker in Speakers.Where(x => x.IsAdbTransport))
            {
                var saved = _settings.AdbDevices.FirstOrDefault(x => x.Id == speaker.Id);
                if (saved == null)
                    _settings.AdbDevices.Add(new Settings.Device(speaker.Id, speaker.ChannelSelected.Key));
                else
                    saved.Channel = speaker.ChannelSelected.Key;
            }
        }

        public void Shutdown()
        {
            _shutdown = true;
            _deviceTimer.Stop();
            _udpListener?.Close();
            _setConnectStatusCancel?.Cancel();
            _setConnectStatusCancel?.Dispose();
            AudioManager.OnVolumeNotification -= OnVolumeChanged;
            AudioManager.CaptureBufferChanged -= OnCaptureBufferChanged;
            ToastNotificationManagerCompat.OnActivated -= OnToastActivated;
            foreach (var speaker in Speakers) speaker.Dispose();
            AudioManager.SetDevice(null, _settings.SampleRate);
            foreach (var device in _audioDevices) device.Dispose();
            _audioDevices.Clear();
        }

        private void RefreshAudios(object sender)
        {
            Stop();
            AudioManager.StopCapture();
            AudioManager.SetDevice(null, _settings.SampleRate);
            foreach (var old in _audioDevices) old.Dispose();
            _audioDevices.Clear();
            AudioDevices.Clear();
            using (var enumerator = new MMDeviceEnumerator())
            {
                var devices = enumerator.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active);
                foreach (var device in devices)
                {
                    _audioDevices.Add(device);
                    AudioDevices.Add(new NamePair(device.ID, device.FriendlyName));
                }
            }
            var mDevice = _audioDevices.FirstOrDefault(device => device.ID == _settings.AudioId)
                ?? _audioDevices.FirstOrDefault();
            AudioSelected = new NamePair(mDevice?.ID, mDevice?.FriendlyName);
        }

        private static void SetStartup(bool startup)
        {
            string startupFolderPath = Environment.GetFolderPath(Environment.SpecialFolder.Startup);
            string appPath = Process.GetCurrentProcess()?.MainModule.FileName ?? string.Empty;
            string lnkPath = Path.Combine(startupFolderPath, Path.GetFileNameWithoutExtension(appPath) + ".lnk");
            var exists = File.Exists(lnkPath);
            if (exists && startup) return;
            if (!exists && !startup) return;
            if (startup)
            {
                ShellLink.Shortcut.CreateShortcut(appPath, "startup").WriteToFile(lnkPath);
            }
            else
            {
                File.Delete(lnkPath);
            }
        }

        private static bool IsStartupEnabled()
        {
            string startupFolderPath = Environment.GetFolderPath(Environment.SpecialFolder.Startup);
            string appPath = Process.GetCurrentProcess()?.MainModule.FileName ?? string.Empty;
            string lnkPath = Path.Combine(startupFolderPath, Path.GetFileNameWithoutExtension(appPath) + ".lnk");
            return File.Exists(lnkPath);
        }

        private bool CanRefreshAudios(object sender)
        {
            return AudioEnabled;
        }

        private bool CanRefreshSpeakers(object sender)
        {
            return !_refreshingSpeakers && !_autoConnecting;
        }

        private bool CanAddIPSpeaker(object sender)
        {
            return IncludesLan && _settings.IPDevices.Count < MaxLanDevices;
        }

        private void OnRemoveSpeaker(object sender, Speaker speaker)
        {
            if (speaker == null) return;
            _settings.IPDevices.RemoveAll(x => x.Id == speaker.Id);
            speaker.Remove -= OnRemoveSpeaker;
            speaker.ConnectStatusChanged -= OnConnectStatusChanged;
            speaker.Dispose();
            Speakers.Remove(speaker);
            ResetSpeakerSetting();
            SaveSettings();
        }

        private void SaveSettings()
        {
            try { _settings.Save(); }
            catch (Exception ex) { Logger.Error("Save settings: " + ex.Message); }
        }

        private CancellationTokenSource _setConnectStatusCancel;
        private async void OnConnectStatusChanged(object sender, ConnectStatus status)
        {
            if (_shutdown) return;
            ConnectedCount = Speakers.Count(m => m.Connected);
            ConnectingCount = Speakers.Count(m => m.Connecting);
            CommandManager.InvalidateRequerySuggested();
            if (status == ConnectStatus.Connecting) return;
            if (status == ConnectStatus.Connected && sender is Speaker connectedSpeaker)
            {
                connectedSpeaker.SetVolume(Volume);
            }
            _setConnectStatusCancel?.Cancel();
            _setConnectStatusCancel?.Dispose();
            _setConnectStatusCancel = new CancellationTokenSource();
            CancellationToken token = _setConnectStatusCancel.Token;
            await Task.Delay(200);
            if (_shutdown || token.IsCancellationRequested) return;
            Logger.Info("connect status changed start");
            if (status == ConnectStatus.Connected)
            {
                List<Speaker> allConnected = Speakers.Where(speaker => speaker.Connected).ToList();
                foreach (var speaker in allConnected)
                {
                    if (speaker.Connected) speaker.SyncTime();
                }
                ResetSpeakerSetting();
                SaveSettings();
            }
            Logger.Info("connect status changed end");
        }

        private void OnPropertyChanged(string propertyName)
        {
            PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(propertyName));
        }
    }
}
