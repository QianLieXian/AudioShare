using Microsoft.VisualBasic;
using SharpAdbClient;
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace AudioShare
{
    public static class Utils
    {
        // Keep CLI commands and protocol clients on a separate local ADB server.
        public const int AdbServerPort = 15037;
        public static AdbClient CreateAdbClient() => new AdbClient(new IPEndPoint(IPAddress.Loopback, AdbServerPort), Factories.AdbSocketFactory);
        private static readonly string _versionName = string.Empty;
        public static string VersionName => _versionName;

        static Utils()
        {
            var version = Application.ResourceAssembly.GetName()?.Version;
            if (version == null) return;
            _versionName = $"{version.Major}.{version.Minor}.{version.Build}";
        }

        public static Task<bool> PortIsOpen(int port, int timeout = 1000)
        {
            return PortIsOpen("127.0.0.1", port, timeout);
        }

        public static async Task<bool> PortIsOpen(string host, int port, int timeout = 1000)
        {
            try
            {
                using (TcpClient tcpClient = new TcpClient())
                {
                    tcpClient.ReceiveTimeout = timeout;
                    Task connectTask = tcpClient.ConnectAsync(host, port);
                    if (await Task.WhenAny(connectTask, Task.Delay(TimeSpan.FromMilliseconds(timeout))) != connectTask)
                    {
                        return false;
                    }
                    return true;
                }
            }
            catch (Exception)
            {
                return false;
            }
        }

        public static async Task<int> GetFreePort(int port = 8088)
        {
            try
            {

                TcpListener listener = new TcpListener(IPAddress.Loopback, 0);
                listener.Start();
                port = ((IPEndPoint)listener.LocalEndpoint).Port;
                listener.Stop();
                return port;
            }
            catch (Exception)
            {
                for (; port < 65535; port++)
                {
                    if (!await PortIsOpen(port, 50)) break;
                }
                return port;
            }
        }

        public static async Task<int> RunCommandAsync(string fileName, string arguments)
        {
            var processInfo = new ProcessStartInfo
            {
                FileName = fileName,
                Arguments = Path.GetFileName(fileName).Equals("adb.exe", StringComparison.OrdinalIgnoreCase)
                    ? $"-P {AdbServerPort} {arguments}" : arguments,
                UseShellExecute = false,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                CreateNoWindow = true
            };
            using (Process process = new Process
            {
                StartInfo = processInfo,
                EnableRaisingEvents = true
            })
            {
                var completionSource = new TaskCompletionSource<int>(TaskCreationOptions.RunContinuationsAsynchronously);
                process.Exited += (sender, args) =>
                {
                    completionSource.TrySetResult(process.ExitCode);
                };
                if (process.Start())
                {
                    var output = process.StandardOutput.ReadToEndAsync();
                    var error = process.StandardError.ReadToEndAsync();
                    if (await Task.WhenAny(completionSource.Task, Task.Delay(TimeSpan.FromSeconds(20))) != completionSource.Task)
                    {
                        try { process.Kill(); } catch (InvalidOperationException) { }
                        throw new TimeoutException("ADB 操作超时，请检查 USB 连接后重试。");
                    }
                    int exitCode = await completionSource.Task;
                    await output;
                    string errorText = await error;
                    if (exitCode != 0)
                        throw new InvalidOperationException($"ADB 执行失败 ({exitCode})：{errorText.Trim()}");
                    return exitCode;
                }
                throw new InvalidOperationException("无法启动 ADB。");
            }
        }

        public static async Task<string> RunAdbShellCommandAsync(AdbClient adbClient, string command, DeviceData device)
        {
            var receiver = new ConsoleOutputReceiver();
            using (var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(10)))
                await adbClient.ExecuteRemoteCommandAsync(command, device, receiver, timeout.Token);
            return receiver.ToString() ?? string.Empty;
        }

        public static string GetAdbPath(this IAdbClient client)
        {
            return FindAdbPath();
        }

        public static void RemoveRemoteForward(this IAdbClient client, DeviceData device, string remote)
        {
            if (device == null) return;
            var forwards = client.ListForward(device);
            foreach (var forward in forwards)
            {
                if (forward.SerialNumber == device.Serial && forward.Remote == remote)
                {
                    client.RemoveForward(device, forward.LocalSpec.Port);
                }
            }
        }

        public static DeviceData GetDevice(this IAdbClient client, string serial)
        {
            try
            {
                return client.GetDevices()?.FirstOrDefault(m => m.Serial == serial);
            }
            catch (Exception)
            {
                return null;
            }
        }

        public static async Task PushAsync(this IAdbClient client, DeviceData device, string filePath, string remotePath)
        {
            string adbPath = FindAdbPath();
            if (!string.IsNullOrWhiteSpace(adbPath))
            {
                await RunCommandAsync(adbPath, $"-s {device.Serial} push \"{filePath}\" {remotePath}");
            }
        }

        public static string FindAdbPath()
        {
            var pathDirectories = new List<string>();
            // A fully self-extracting bundle may use a different AppContext
            // base directory. Prefer the ADB shipped beside the executable.
            string executablePath = GetProcessExecutablePath();
            if (!string.IsNullOrWhiteSpace(executablePath))
            {
                string executableDirectory = Path.GetDirectoryName(executablePath);
                if (!string.IsNullOrWhiteSpace(executableDirectory)) pathDirectories.Add(executableDirectory);
            }
            pathDirectories.Add(AppContext.BaseDirectory);
            pathDirectories.AddRange((Environment.GetEnvironmentVariable("PATH") ?? string.Empty)
                .Split(';').Select(p => p.Trim().Trim('"')).Where(p => !string.IsNullOrWhiteSpace(p)));
            foreach (string directory in pathDirectories)
            {
                try
                {
                    string adbPath = Path.Combine(directory, "adb.exe");
                    if (File.Exists(adbPath)) return adbPath;
                }
                catch (ArgumentException) { /* Ignore malformed user PATH entries. */ }
            }
            return null;
        }

        private static string GetProcessExecutablePath()
        {
            try
            {
                using (var process = Process.GetCurrentProcess())
                    return process.MainModule?.FileName;
            }
            catch (Exception ex)
            {
                Logger.Debug("Could not resolve executable path: " + ex.Message);
                return null;
            }
        }

        public static async Task EnsureAdb(string adbPath)
        {
            await RunCommandAsync(adbPath, "start-server");
            await RunCommandAsync(adbPath, "devices");
        }

        private static readonly Lazy<ImageSource> _appIcon = new Lazy<ImageSource>(LoadAppIcon);

        public static ImageSource AppIcon => _appIcon.Value;

        private static ImageSource LoadAppIcon()
        {
            try
            {
                // Assembly.Location is empty for the modern, single-file release.
                string path = GetProcessExecutablePath();
                if (!string.IsNullOrWhiteSpace(path))
                {
                    using (var icon = Icon.ExtractAssociatedIcon(path))
                    {
                        if (icon != null) return ImageFromIcon(icon);
                    }
                }
            }
            catch (Exception ex) { Logger.Debug("Could not load executable icon: " + ex.Message); }
            return ImageFromIcon(SystemIcons.Application);
        }

        private static ImageSource ImageFromIcon(Icon icon)
        {
            var bitmap = Imaging.CreateBitmapSourceFromHIcon(icon.Handle, Int32Rect.Empty, BitmapSizeOptions.FromEmptyOptions());
            bitmap.Freeze();
            return bitmap;
        }

        public static bool IsAcrylicSupported => IsWindowsNT && OSVersion >= new Version(10, 0) && OSVersion < new Version(10, 0, 22523);

        public static bool IsMicaSupported => IsWindowsNT && OSVersion >= new Version(10, 0, 21996);

        public static bool IsMicaTabbedSupported => IsWindowsNT && OSVersion >= new Version(10, 0, 22523);

        public static bool IsWindowsNT => Environment.OSVersion.Platform == PlatformID.Win32NT;

        private static readonly Version _osVersion = GetOSVersion();

        public static Version OSVersion => _osVersion;

        private static Version GetOSVersion()
        {
            var osv = new RTL_OSVERSIONINFOEX();
            osv.dwOSVersionInfoSize = (uint)Marshal.SizeOf(osv);
            _ = RtlGetVersion(out osv);
            return new Version((int)osv.dwMajorVersion, (int)osv.dwMinorVersion, (int)osv.dwBuildNumber);
        }

        [DllImport("ntdll.dll")]
        private static extern int RtlGetVersion(out RTL_OSVERSIONINFOEX lpVersionInformation);

        [StructLayout(LayoutKind.Sequential)]
        private struct RTL_OSVERSIONINFOEX
        {
            internal uint dwOSVersionInfoSize;
            internal uint dwMajorVersion;
            internal uint dwMinorVersion;
            internal uint dwBuildNumber;
            internal uint dwPlatformId;
            [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)]
            internal string szCSDVersion;
        }
    }
}
