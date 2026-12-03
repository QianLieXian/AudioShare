using Microsoft.Toolkit.Uwp.Notifications;
using System;
using System.Collections.ObjectModel;
using System.ComponentModel;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading.Tasks;
using System.Threading;
using System.Windows;
using System.Windows.Threading;
using NamePair = System.Collections.Generic.KeyValuePair<AudioShare.AudioChannel, string>;

namespace AudioShare
{
    public class Speaker : INotifyPropertyChanged, IDisposable
    {
        enum Command
        {
            None = 0,
            AudioData = 1,
            Volume = 2,
            SyncTime = 3,
            Stop = 4,
            RealtimeAudio = PcmProtocol.RealtimeCommand
        }
        public event PropertyChangedEventHandler PropertyChanged;
        public event EventHandler<Speaker> Remove;
        public event EventHandler<ConnectStatus> ConnectStatusChanged;
        private static readonly ObservableCollection<NamePair> _channels = new ObservableCollection<NamePair>();
        private static readonly byte[] TCP_HEAD = Encoding.ASCII.GetBytes("picapico-audio-share");
        private static readonly string REMOTE_SOCKET = "localabstract:picapico-audio-share";

        static Speaker()
        {
            RebuildChannelNames();
        }
        private TcpClient tcpClient = null;
        private readonly SharpAdbClient.AdbClient adbClient = Utils.CreateAdbClient();
        private readonly SemaphoreSlim connectGate = new SemaphoreSlim(1, 1);
        private CancellationTokenSource connectionCancellation;
        private RealtimePcmSender sender;
        private string ownedAdbSerial;
        private int ownedAdbPort;
        private int volumeSequence;
        private int negotiatedRate;
        private WirePcmMode negotiatedMode;
        private AudioChannel negotiatedChannel;
        private string _remoteIP = string.Empty;
        private int _remotePort = -1;
        private readonly bool _isUSB = false;
        private readonly string _name = string.Empty;
        private string _id = string.Empty;
        private bool _disposed = false;
        private string activeProtocol = string.Empty;
        public string ActiveProtocol => activeProtocol;
        public PcmModePreference? ActiveRequestedMode { get; private set; }
        public PcmModePreference ModePreference { get; set; }
        public bool PreferLegacyProtocol
        {
            get => ModePreference == PcmModePreference.Legacy;
            set
            {
                if (value) ModePreference = PcmModePreference.Legacy;
                else if (ModePreference == PcmModePreference.Legacy) ModePreference = PcmModePreference.Auto;
            }
        }
        public bool IsAdbTransport => _isUSB;
        private bool IsWirelessAdb => _isUSB && !string.IsNullOrEmpty(_id) && (_id.IndexOf(':') >= 0
            || _id.IndexOf("_adb-tls-connect", StringComparison.OrdinalIgnoreCase) >= 0
            || _id.IndexOf("_adb-tls-pairing", StringComparison.OrdinalIgnoreCase) >= 0);
        public int DeviceSdk { get; private set; }
        public string ReceiverTitle => _isUSB ? _name : _id;
        private string receiverPathLabel = string.Empty;
        public string ReceiverPathLabel
        {
            get => receiverPathLabel;
            set
            {
                if (receiverPathLabel == value) return;
                receiverPathLabel = value ?? string.Empty;
                OnPropertyChanged(nameof(ReceiverPathLabel));
            }
        }

        public void SetDetectedSdk(int sdk)
        {
            if (sdk < 1 || DeviceSdk == sdk) return;
            DeviceSdk = sdk;
            OnPropertyChanged(nameof(DeviceSdk));
        }
        private readonly Dispatcher _dispatcher;

        public string Id => _id;

        public string Display
        {
            get => _isUSB ? $"{_name} [{_id}]" : _id;
            set
            {
                if (_id == value) return;
                _id = value;
                OnPropertyChanged(nameof(Id));
                OnPropertyChanged(nameof(ReceiverTitle));
            }
        }
        public bool IdReadOnly => _isUSB || _connectStatus != ConnectStatus.UnConnected;
        public bool RemoveVisible => !_isUSB;
        public bool ChannelEnabled => _connectStatus == ConnectStatus.UnConnected;
        public bool ConnectEnabled => !_disposed && _channel != AudioChannel.None &&
            _connectStatus == ConnectStatus.UnConnected && connectGate.CurrentCount > 0;
        private ConnectStatus _connectStatus = ConnectStatus.UnConnected;
        public bool Connected => _connectStatus == ConnectStatus.Connected;
        public bool Connecting => _connectStatus == ConnectStatus.Connecting;
        public bool UnConnected => _connectStatus != ConnectStatus.Connected;
        public ObservableCollection<NamePair> Channels => _channels;
        private AudioChannel _channel = AudioChannel.None;
        public NamePair ChannelSelected
        {
            get => _channels.FirstOrDefault(m => m.Key == _channel);
            set
            {
                var target = NormalizeChannel(value.Key);
                _channel = target;
                OnPropertyChanged(nameof(ConnectEnabled));
            }
        }

        public Speaker(Dispatcher dispatcher, string id, string name, AudioChannel channel, bool isUSB)
        {
            _id = id;
            _name = name;
            _channel = NormalizeChannel(channel);
            _isUSB = isUSB;
            _dispatcher = dispatcher;
        }

        public Speaker(Dispatcher dispatcher, string id) : this(dispatcher, id, AudioChannel.None)
        {
        }

        public Speaker(Dispatcher dispatcher, string id, AudioChannel channel) : this(dispatcher, id, string.Empty, channel, false)
        {
        }

        public Speaker(Dispatcher dispatcher, string id, string name) : this(dispatcher, id, name, AudioChannel.None)
        {
        }

        public Speaker(Dispatcher dispatcher, string id, string name, AudioChannel channel) : this(dispatcher, id, name, channel, true)
        {
        }

        private void SetConnectStatus(ConnectStatus connectStatus, bool toast = false)
        {
            if (_connectStatus == connectStatus) return;
            _connectStatus = connectStatus;
            OnPropertyChanged(nameof(Connected));
            OnPropertyChanged(nameof(Connecting));
            OnPropertyChanged(nameof(UnConnected));
            OnPropertyChanged(nameof(IdReadOnly));
            OnPropertyChanged(nameof(RemoveVisible));
            OnPropertyChanged(nameof(ChannelEnabled));
            OnPropertyChanged(nameof(ConnectEnabled));
            if (toast && connectStatus == ConnectStatus.UnConnected && !_disposed)
            {
                try
                {
                    var builder = new ToastContentBuilder()
                        .AddText($"{Display} {Languages.Language.GetLanguageText("disconnected")}")
                        .AddButton(Languages.Language.GetLanguageText("reconnecte"), ToastActivationType.Foreground, _id);
                    builder.SetToastDuration(ToastDuration.Long);
                    builder.Show();
                }
                catch (Exception e) { Logger.Debug("disconnect notification unavailable: " + e.Message); }
            }
            ConnectStatusChanged?.Invoke(this, connectStatus);
        }

        private void SetActiveProtocol(string protocol)
        {
            activeProtocol = protocol;
            OnPropertyChanged(nameof(ActiveProtocol));
        }

        public RelayCommand ConnectCommand => new RelayCommand(Connect, CanConnect);

        public RelayCommand DisConnectCommand => new RelayCommand(DisConnect, CanDisConnect);

        public RelayCommand RemoveCommand => new RelayCommand(RemoveSpeaker, CanRemoveSpeaker);

        public void SetVolume(int volume)
        {
            int sequence = Interlocked.Increment(ref volumeSequence);
            _ = SendLatestVolume(sequence, Math.Max(0, Math.Min(100, volume)));
        }

        public void SyncTime()
        {
            _ = RequestTcp(Command.SyncTime);
        }

        public void Dispose()
        {
            _disposed = true;
            _ = DisConnect();
        }

        private void Connect(object sender)
        {
            _ = Connect();
        }

        public async Task Connect(bool retry=false)
        {
            if (!_dispatcher.CheckAccess())
            {
                await (await _dispatcher.InvokeAsync(() => Connect(retry)));
                return;
            }
            if (_disposed || _channel == AudioChannel.None || Connected || !await connectGate.WaitAsync(0)) return;
            var requestedMode = ModePreference;
            var lifetime = new CancellationTokenSource();
            connectionCancellation = lifetime;
            var token = lifetime.Token;
            SetConnectStatus(ConnectStatus.Connecting);
            try
            {
                if (_isUSB)
                {
                    // Both a physical USB serial and an already paired Wi-Fi ADB serial
                    // are transported through the same device-scoped local forward.
                    await PrepareAdbEndpoint(token);
                    if (!await TryConnectProtocols(requestedMode, token)) throw new IOException("ADB receiver did not respond");
                }
                else
                {
                    // A manual LAN address never probes port 5555 or installs via ADB.
                    if (!TryParseLanAddress(_id, out _remoteIP, out _remotePort))
                        throw new IOException("Invalid LAN receiver address");
                    if (!await TryConnectProtocols(requestedMode, token)) throw new IOException("LAN receiver did not respond");
                }
                token.ThrowIfCancellationRequested();
                var sessionClient = tcpClient;
                if (negotiatedRate != AudioManager.SampleRate || negotiatedChannel != _channel)
                    throw new IOException("Audio format changed during receiver handshake; reconnect to apply it");
                var preset = ChannelPresetCatalog.Get(negotiatedChannel);
                var frameSender = new RealtimePcmSender(sessionClient.GetStream(), negotiatedRate,
                    preset.Roles.Length * 2, token, sessionClient.Close, negotiatedMode);
                Volatile.Write(ref sender, frameSender);
                AudioManager.AudioAvailable += OnAudioAvailable;
                AudioManager.Stoped += OnAudioStoped;
                if (!AudioManager.StartCapture()) throw new IOException("Windows audio capture failed to start");
                ActiveRequestedMode = requestedMode;
                SetConnectStatus(ConnectStatus.Connected);
                _ = MonitorSession(sessionClient, frameSender, lifetime, negotiatedMode);
            }
            catch (OperationCanceledException) { await DisConnect(); }
            catch (Exception ex)
            {
                Logger.Error("connect error: " + ex.Message);
                await DisConnect();
            }
            finally
            {
                if (!ReferenceEquals(connectionCancellation, lifetime)) lifetime.Dispose();
                connectGate.Release();
                OnPropertyChanged(nameof(ConnectEnabled));
                System.Windows.Input.CommandManager.InvalidateRequerySuggested();
            }
        }

        private async Task<bool> TryConnectProtocols(PcmModePreference requestedMode, CancellationToken token)
        {
            await RequestTcp(Command.Stop, force: true, cancellation: token);
            // ADB launches older receivers asynchronously; a ready/closed response after
            // the first connection is independently checked on each version attempt.
            var candidates = PcmProtocol.Candidates(requestedMode);
            foreach (var mode in candidates)
            {
                for (int attempt = 0; attempt < (_isUSB ? 2 : 1); attempt++)
                {
                    token.ThrowIfCancellationRequested();
                    TcpClient candidate = null;
                    try
                    {
                        var captureRate = AudioManager.SampleRate;
                        var selectedChannel = _channel;
                        var preset = ChannelPresetCatalog.Get(selectedChannel);
                        if (preset == null || captureRate < 4000 || captureRate > 192000)
                            throw new InvalidOperationException("No usable Windows capture format");
                        candidate = await ConnectTcp(_remoteIP, _remotePort, 2000, token);
                        int chunk = PcmProtocol.PacketBytes(captureRate, preset.Roles.Length * 2);
                        try { candidate.SendBufferSize = Math.Max(1024, chunk * 2); }
                        catch (SocketException) { /* Keep OS default. */ }
                        var buffer = BuildRequest((Command)mode, 8);
                        PcmProtocol.WriteInt(buffer, TCP_HEAD.Length + 1, captureRate);
                        PcmProtocol.WriteInt(buffer, TCP_HEAD.Length + 5, preset.AndroidChannelMask);
                        var stream = candidate.GetStream();
                        await WithTimeout(stream.WriteAsync(buffer, 0, buffer.Length, token), 1000, token);
                        var ready = new byte[1];
                        var read = stream.ReadAsync(ready, 0, ready.Length, token);
                        await WithTimeout(read, 2750, token);
                        if (await read != 1 || ready[0] != PcmProtocol.ReadyByte(mode))
                            throw new IOException("Receiver did not acknowledge protocol");
                        token.ThrowIfCancellationRequested();
                        tcpClient = candidate;
                        negotiatedRate = captureRate;
                        negotiatedMode = mode;
                        negotiatedChannel = selectedChannel;
                        candidate = null;
                        SetActiveProtocol(PcmProtocol.Label(mode));
                        return true;
                    }
                    catch (Exception ex) when (!(ex is OperationCanceledException))
                    {
                        Logger.Debug($"{PcmProtocol.Label(mode)} unavailable: {ex.Message}");
                    }
                    finally { candidate?.Close(); }
                    if (_isUSB && attempt == 0) await Task.Delay(150, token);
                }
            }
            return false;
        }

        private async Task MonitorSession(TcpClient client, RealtimePcmSender frameSender, CancellationTokenSource lifetime, WirePcmMode mode)
        {
            var token = lifetime.Token;
            // Deflate and G.711 run on the transport worker even when the first
            // capture arrives before the sender has entered its asynchronous wait.
            Task send = Task.Run(() => frameSender.Run());
            Task read = DrainPeer(client, mode, token);
            try
            {
                // Reading the status stream also detects receiver closure when capture is silent.
                await (await Task.WhenAny(send, read));
            }
            catch (OperationCanceledException) when (token.IsCancellationRequested) { }
            catch (Exception e) { Logger.Info("PCM connection ended: " + e.Message); }
            finally
            {
                if (ReferenceEquals(client, tcpClient)) await DisConnect(true);
                RealtimePcmSender.ObserveFault(send);
                RealtimePcmSender.ObserveFault(read);
                lifetime.Dispose();
            }
        }

        private static async Task DrainPeer(TcpClient client, WirePcmMode mode, CancellationToken token)
        {
            await PeerReadWatchdog.DrainAsync(client.GetStream(),
                mode == WirePcmMode.Legacy ? TimeSpan.Zero : PeerReadWatchdog.ModernHeartbeatTimeout, token)
                .ConfigureAwait(false);
        }

        private void OnAudioStoped(object source, EventArgs args) => _ = DisConnect();

        private void OnAudioAvailable(object source, AudioFrameEventArgs frame)
        {
            var current = Volatile.Read(ref sender);
            var preset = ChannelPresetCatalog.Get(_channel);
            if (current == null || preset == null) return;
            try
            {
                current.Offer(ChannelLayoutConverter.Convert(frame, preset));
            }
            catch (Exception ex) { Logger.Error("PCM conversion failed: " + ex.Message); }
        }

        private static bool TryParseLanAddress(string address, out string host, out int port)
        {
            host = string.Empty;
            port = 8088;
            if (string.IsNullOrWhiteSpace(address)) return false;
            var value = address.Trim();
            if (IPAddress.TryParse(value, out var wholeAddress))
            {
                host = wholeAddress.ToString();
                return true;
            }

            if (value[0] == '[')
            {
                int closing = value.IndexOf(']');
                if (closing < 2) return false;
                host = value.Substring(1, closing - 1);
                if (!IPAddress.TryParse(host, out var ipv6) || ipv6.AddressFamily != AddressFamily.InterNetworkV6)
                    return false;
                if (closing == value.Length - 1) return true;
                if (value[closing + 1] != ':') return false;
                return int.TryParse(value.Substring(closing + 2), out port) && port > 0 && port <= 65535;
            }
            int split = value.IndexOf(':');
            if (split != value.LastIndexOf(':')) return false;
            host = split < 0 ? value : value.Substring(0, split);
            if (Uri.CheckHostName(host) == UriHostNameType.Unknown) return false;
            return split < 0 || (int.TryParse(value.Substring(split + 1), out port) && port > 0 && port <= 65535);
        }

        private async Task PrepareAdbEndpoint(CancellationToken token)
        {
            var adbPath = await Task.Run(() => Utils.FindAdbPath(), token);
            if (string.IsNullOrWhiteSpace(adbPath)) throw new IOException("ADB executable not found");
            if (!Regex.IsMatch(_id ?? string.Empty, @"^[A-Za-z0-9_.:%\[\]-]+$"))
                throw new IOException("Invalid ADB serial");
            await Utils.RunCommandAsync(adbPath, "start-server");
            token.ThrowIfCancellationRequested();
            var device = await Task.Run(() => adbClient.GetDevice(_id), token);
            if (device == null) throw new IOException("ADB device is not ready");
            const string original = "com.picapico.audioshare";
            const string official = "com.picapico.audioshare.official";
            const string stable = "com.picapico.audioshare.stable";
            const string preview = "com.picapico.audioshare.preview";
            var info = await Utils.RunAdbShellCommandAsync(adbClient,
                "getprop ro.build.version.sdk; echo OFFICIAL; pm path " + official +
                "; echo STABLE; pm path " + stable + "; echo ORIGINAL; pm path " + original +
                "; echo PREVIEW; pm path " + preview, device);
            token.ThrowIfCancellationRequested();
            var first = info.Split(new[] { '\r', '\n' }, StringSplitOptions.RemoveEmptyEntries).FirstOrDefault();
            if (int.TryParse(first, out int sdk)) SetDetectedSdk(sdk);
            if (DeviceSdk > 0 && DeviceSdk < 21)
                throw new IOException("Android API 21 or newer is required by the receiver");
            bool HasPackage(string marker, string next)
            {
                int start = info.IndexOf(marker, StringComparison.Ordinal);
                if (start < 0) return false;
                int end = next == null ? info.Length : info.IndexOf(next, start, StringComparison.Ordinal);
                return end > start && info.Substring(start, end - start).Contains("package:");
            }
            string package = HasPackage("OFFICIAL", "STABLE") ? official :
                HasPackage("STABLE", "ORIGINAL") ? stable :
                HasPackage("ORIGINAL", "PREVIEW") ? original :
                HasPackage("PREVIEW", null) ? preview : null;
            if (package == null)
                throw new IOException("AudioShare is not installed; install and open the Android receiver before connecting");
            // Preserve existing signed receiver versions; negotiate rather than forcing a reinstall.
            await Utils.RunAdbShellCommandAsync(adbClient,
                "am start -n " + package + "/" + original + ".MainActivity", device);
            token.ThrowIfCancellationRequested();
            var port = await Utils.GetFreePort();
            await Utils.RunCommandAsync(adbPath, $"-s \"{_id}\" forward --no-rebind tcp:{port} {REMOTE_SOCKET}");
            ownedAdbSerial = _id;
            ownedAdbPort = port;
            token.ThrowIfCancellationRequested();
            _remoteIP = "127.0.0.1";
            _remotePort = port;
        }

        private async Task DisConnect(bool toast=false, bool retry=false)
        {
            if (!_dispatcher.CheckAccess())
            {
                await (await _dispatcher.InvokeAsync(() => DisConnect(toast, retry)));
                return;
            }
            var lifetime = connectionCancellation;
            connectionCancellation = null;
            lifetime?.Cancel();
            Interlocked.Exchange(ref sender, null)?.Stop();
            AudioManager.AudioAvailable -= OnAudioAvailable;
            AudioManager.Stoped -= OnAudioStoped;
            AudioManager.StopCaptureIfIdle();
            Interlocked.Exchange(ref tcpClient, null)?.Close();
            string serial = ownedAdbSerial;
            int port = ownedAdbPort;
            ownedAdbSerial = null;
            ownedAdbPort = 0;
            _remoteIP = string.Empty;
            _remotePort = -1;
            SetActiveProtocol(string.Empty);
            ActiveRequestedMode = null;
            SetConnectStatus(ConnectStatus.UnConnected, toast);
            if (port > 0 && !string.IsNullOrEmpty(serial))
            {
                try
                {
                    var adbPath = await Task.Run(() => Utils.FindAdbPath());
                    if (!string.IsNullOrWhiteSpace(adbPath))
                        await Utils.RunCommandAsync(adbPath, $"-s \"{serial}\" forward --remove tcp:{port}");
                }
                catch (Exception e) { Logger.Debug("remove ADB forward failed: " + e.Message); }
            }
        }

        public Task DisconnectAsync() => DisConnect();

        private void DisConnect(object sender)
        {
            _ = DisConnect();
        }

        private void RemoveSpeaker(object sender)
        {
            Remove?.Invoke(null, this);
        }

        private bool CanConnect(object sender)
        {
            return ConnectEnabled;
        }
        private bool CanDisConnect(object sender)
        {
            return true;
        }
        private bool CanRemoveSpeaker(object sender)
        {
            return _connectStatus == ConnectStatus.UnConnected;
        }

        private async Task SendLatestVolume(int sequence, int volume)
        {
            await Task.Delay(35);
            if (Volatile.Read(ref volumeSequence) != sequence) return;
            var bytes = new byte[4];
            PcmProtocol.WriteInt(bytes, 0, volume);
            await RequestTcp(Command.Volume, bytes);
        }

        private async Task RequestTcp(Command command, byte[] data = null, bool force=false,
            CancellationToken cancellation = default(CancellationToken))
        {
            var host = _remoteIP;
            var port = _remotePort;
            if (command == Command.None || string.IsNullOrWhiteSpace(host) || port <= 0 ||
                (!force && !Connected)) return;
            try
            {
                using (var client = await ConnectTcp(host, port, 800, cancellation))
                {
                    var buffer = BuildRequest(command, data?.Length ?? 0);
                    if (data != null) Buffer.BlockCopy(data, 0, buffer, TCP_HEAD.Length + 1, data.Length);
                    var stream = client.GetStream();
                    await WithTimeout(stream.WriteAsync(buffer, 0, buffer.Length, cancellation), 800, cancellation);
                    // Stop waits briefly for the old receiver to release its player.
                    if (command == Command.Stop)
                        await WithTimeout(stream.ReadAsync(new byte[1], 0, 1, cancellation), 800, cancellation);
                }
            }
            catch (Exception) when (!cancellation.IsCancellationRequested) { }
        }

        private static byte[] BuildRequest(Command command, int payloadLength)
        {
            var buffer = new byte[TCP_HEAD.Length + 1 + payloadLength];
            Buffer.BlockCopy(TCP_HEAD, 0, buffer, 0, TCP_HEAD.Length);
            buffer[TCP_HEAD.Length] = (byte)command;
            return buffer;
        }

        private static async Task<TcpClient> ConnectTcp(string host, int port, int milliseconds, CancellationToken token)
        {
            bool hasAddress = IPAddress.TryParse(host, out var address);
            var client = hasAddress ? new TcpClient(address.AddressFamily) : new TcpClient();
            try
            {
                client.NoDelay = true;
                var connect = hasAddress ? client.ConnectAsync(address, port) : client.ConnectAsync(host, port);
                await WithTimeout(connect, milliseconds, token);
                return client;
            }
            catch
            {
                client.Close();
                throw;
            }
        }

        private static async Task WithTimeout(Task operation, int milliseconds, CancellationToken token)
        {
            using (var deadline = CancellationTokenSource.CreateLinkedTokenSource(token))
            {
                if (await Task.WhenAny(operation, Task.Delay(milliseconds, deadline.Token)) != operation)
                {
                    RealtimePcmSender.ObserveFault(operation);
                    token.ThrowIfCancellationRequested();
                    throw new TimeoutException("Socket operation timed out");
                }
                deadline.Cancel();
                await operation;
            }
        }

        private void OnPropertyChanged(string propertyName)
        {
            PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(propertyName));
        }

        private AudioChannel NormalizeChannel(AudioChannel channel)
        {
            if (channel == AudioChannel.None) return channel;
            return ChannelPresetCatalog.Get(channel) != null ? channel : AudioChannel.Stereo;
        }

        private static void RebuildChannelNames()
        {
            void Refresh()
            {
                _channels.Clear();
                foreach (var preset in ChannelPresetCatalog.GetDisplayPairs())
                {
                    _channels.Add(new NamePair(preset.Key, preset.Value));
                }
                string disabled = Languages.Language.GetLanguageText("channelDisabled");
                if (string.IsNullOrWhiteSpace(disabled))
                {
                    disabled = "禁用";
                }
                _channels.Add(new NamePair(AudioChannel.None, disabled));
            }

            var dispatcher = Application.Current?.Dispatcher;
            if (dispatcher == null)
            {
                Refresh();
                return;
            }
            if (dispatcher.CheckAccess())
            {
                Refresh();
            }
            else
            {
                dispatcher.Invoke(Refresh);
            }
        }

        public static void RefreshChannelNames()
        {
            RebuildChannelNames();
        }
    }
}
