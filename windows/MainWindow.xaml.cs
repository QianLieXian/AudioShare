using Microsoft.Win32;
using PicaPico;
using System;
using System.ComponentModel;
using System.Diagnostics;
using System.IO.Pipes;
using System.Linq;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Media;
using Wpf.Ui.Appearance;
using Wpf.Ui.Controls;
using NotifyIcon = System.Windows.Forms.NotifyIcon;

namespace AudioShare
{
    /// <summary>
    /// Interaction logic for MainWindow.xaml
    /// </summary>
    public partial class MainWindow : UiWindow
    {

        private NotifyIcon notifyIcon;
        private ResourceDictionary zhRD;
        private ResourceDictionary enRD;
        private readonly Model _model;
        private NamedPipeServerStream _activationPipe;
        private bool _exiting;
        private bool _loaded;

        public MainWindow()
        {
            InitializeComponent();
            _model = new Model();
            InitWindowBackdropType();
            InitLanguage();
            DataContext = _model;
            Loaded += MainWindow_Loaded;
            Closing += MainWindow_Closing;
            InitNotify();
            _ = ListenForActivationAsync();
        }

        private void InitWindowBackdropType()
        {
            if (Utils.IsMicaTabbedSupported)
            {
                WindowBackdropType = BackgroundType.Tabbed;
            }
            else if (Utils.IsMicaSupported)
            {
                WindowBackdropType = BackgroundType.Mica;
            }
            else if (Utils.IsAcrylicSupported && _model.Acrylic)
            {
                WindowStyle = WindowStyle.None;
                AllowsTransparency = true;
                DragHelper.Visibility = Visibility.Visible;
                WindowBackdropType = BackgroundType.Acrylic;
                DragHelper.PreviewMouseLeftButtonDown += DragWindow;
                Activated += WindowActivated;
                Deactivated += WindowDeactivated;
            }
            else
            {
                WindowBackdropType = BackgroundType.Auto;
            }
            ThemeListener.ThemeChanged += ApplyTheme;
            ApplyTheme(ThemeListener.IsDarkMode);
        }

        private void WindowActivated(object sender, EventArgs e)
        {
            WinBackground.Background = ThemeListener.IsDarkMode ? _blackBackgroundA : _whiteBackgroundA;
        }

        private void WindowDeactivated(object sender, EventArgs e)
        {
            WinBackground.Background = ThemeListener.IsDarkMode ? _blackBackground : _whiteBackground;
        }

        private readonly Brush _blackBackgroundA = new SolidColorBrush(Color.FromArgb(0xA0, 0x1F, 0x1F, 0x1F));
        private readonly Brush _whiteBackgroundA = new SolidColorBrush(Color.FromArgb(0xA0, 0xFF, 0xFF, 0xFF));
        private readonly Brush _blackBackground = new SolidColorBrush(Color.FromRgb(0x1F, 0x1F, 0x1F));
        private readonly Brush _whiteBackground = new SolidColorBrush(Color.FromRgb(0xFF, 0xFF, 0xFF));
        private void ApplyTheme(bool isDark)
        {
            Theme.Apply(
              isDark ? ThemeType.Dark : ThemeType.Light,
              WindowBackdropType,
              true,
              false
            );
            if (WindowBackdropType == BackgroundType.Acrylic)
            {
                if (IsActive) WindowActivated(null, null);
                else WindowDeactivated(null, null);
            }
            else
            {
                WinBackground.Background = Brushes.Transparent;
            }
        }

        private void DragWindow(object sender, System.Windows.Input.MouseButtonEventArgs e)
        {
            if (WindowStyle == WindowStyle.None)
            {
                DragMove();
            }
        }

        private async Task ListenForActivationAsync()
        {
            while (!_exiting)
            {
                try
                {
                    using (var pipe = new NamedPipeServerStream("_AUDIO_SHARE_PIPE", PipeDirection.InOut,
                        1, PipeTransmissionMode.Byte, PipeOptions.Asynchronous))
                    {
                        _activationPipe = pipe;
                        await pipe.WaitForConnectionAsync();
                        if (!_exiting) await Dispatcher.InvokeAsync(ShowWindow);
                    }
                }
                catch (Exception ex)
                {
                    if (_exiting) break;
                    Logger.Error("Window activation pipe: " + ex.Message);
                    // A busy or unavailable pipe must not recursively retry on the UI thread.
                    await Task.Delay(500);
                }
                finally
                {
                    _activationPipe = null;
                }
            }
        }

        private void InitLanguage()
        {
            zhRD = Application.Current.Resources.MergedDictionaries.First(m => m.Source?.OriginalString.Contains("zh-cn") ?? false);
            enRD = Application.Current.Resources.MergedDictionaries.First(m => m.Source?.OriginalString.Contains("en-us") ?? false);
            bool isChinese = System.Globalization.CultureInfo.InstalledUICulture.Name.ToLower().Contains("zh");
            Languages.Language.SetLanguage(isChinese ? zhRD : enRD);
            Application.Current.Resources.MergedDictionaries.Remove(isChinese ? enRD : zhRD);
            Speaker.RefreshChannelNames();
            SystemEvents.UserPreferenceChanged += OnUserPreferenceChanged;
        }

        private void OnUserPreferenceChanged(object sender, UserPreferenceChangedEventArgs e)
        {
            if (e.Category == UserPreferenceCategory.Locale)
            {
                _ = Dispatcher.InvokeAsync(() =>
                {
                    if (_exiting) return;
                    SetLanguage(System.Globalization.CultureInfo.InstalledUICulture.Name.StartsWith("zh", StringComparison.OrdinalIgnoreCase));
                    _model.UpdateTitle();
                });
            }
        }

        private void SetLanguage(bool isChinese)
        {
            var currentRD = isChinese ? zhRD : enRD;
            Languages.Language.SetLanguage(currentRD);
            if (!Application.Current.Resources.MergedDictionaries.Contains(currentRD))
                Application.Current.Resources.MergedDictionaries.Add(currentRD);
            Application.Current.Resources.MergedDictionaries.Remove(isChinese ? enRD : zhRD);
            Speaker.RefreshChannelNames();
        }

        string GetExePath()
        {
            Process currentProcess = Process.GetCurrentProcess();
            return currentProcess.MainModule?.FileName ?? string.Empty;
        }

        private void InitNotify()
        {
            notifyIcon = new NotifyIcon()
            {
                Text = "Audio Share",
                Icon = System.Drawing.Icon.ExtractAssociatedIcon(GetExePath())
            };
            notifyIcon.Click += OnNotifyIconClick;
            notifyIcon.Visible = true;
        }

        private void OnNotifyIconClick(object sender, EventArgs e)
        {
            ShowWindow();
        }

        private void ShowWindow()
        {
            Show();
            WindowState = WindowState.Normal;
            Activate();
            Topmost = true;
            Topmost = false;
        }

        private void MainWindow_Closing(object sender, CancelEventArgs e)
        {
            if (_exiting) return;
            e.Cancel = true;
            WindowState = WindowState.Minimized;
            Hide();
        }

        private async void MainWindow_Loaded(object sender, RoutedEventArgs e)
        {
            if (_loaded) return;
            _loaded = true;
#if DEBUG
#else
            WindowState = WindowState.Minimized;
#endif
            try { _model.RefreshAudios(); }
            catch (Exception ex) { Logger.Error("Audio device discovery: " + ex.Message); }
            await _model.RefreshSpeakers();
            if (_exiting) return;
#if DEBUG
#else
            if (_model.AutoConnectVisible)
            {
                if (_model.HasConfiguredReceivers)
                    await _model.ConnectPreferredAsync(allowUnconfigured: false);
            }
            else
            {
                var tasks = _model.Speakers.Where(speaker => speaker.UnConnected &&
                    speaker.ChannelSelected.Key != AudioChannel.None).Select(speaker => speaker.Connect()).ToList();
                await Task.WhenAll(tasks);
            }
            if (_exiting) return;
            if (_model.Speakers.Any(m => m.Connected))
            {
                Hide();
            }
            else
            {
                ShowWindow();
            }
#endif
        }

        private void Exit(object sender, RoutedEventArgs e)
        {
            if (_exiting) return;
            _exiting = true;
            SystemEvents.UserPreferenceChanged -= OnUserPreferenceChanged;
            ThemeListener.ThemeChanged -= ApplyTheme;
            _activationPipe?.Dispose();
            notifyIcon?.Dispose();
            _model.ResetSpeakerSetting();
            _model.Shutdown();
            try { Settings.Load().Save(); }
            catch (Exception ex) { Logger.Error("Save settings on exit: " + ex.Message); }
            Application.Current.Shutdown();
        }
    }
}
