using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Text.RegularExpressions;
using System.Threading.Tasks;

namespace AudioShare
{
    public enum ConnectionPath
    {
        Auto,
        UsbAdb,
        WirelessAdb,
        Lan
    }

    internal sealed class AdbDeviceInfo
    {
        internal string Serial { get; }
        internal string State { get; }
        internal string Label { get; }
        internal bool Wireless { get; }

        internal AdbDeviceInfo(string serial, string state, string label, bool wireless)
        {
            Serial = serial;
            State = state;
            Label = label;
            Wireless = wireless;
        }
    }

    internal static class AdbDeviceDiscovery
    {
        internal const int MinimumSupportedSdk = 21;

        internal static async Task<List<AdbDeviceInfo>> ScanAsync(string adbPath, int port) =>
            Parse(await RunAsync(adbPath, $"-P {port} devices -l", 5000).ConfigureAwait(false));

        internal static Task<int> ReadSdkAsync(string adbPath, int port, string serial)
        {
            if (string.IsNullOrEmpty(serial) || !Regex.IsMatch(serial, @"\A[A-Za-z0-9_.:%\[\]-]{1,255}\z"))
                return Task.FromResult(0);
            return ReadSdkCoreAsync(adbPath, port, serial);
        }

        private static async Task<int> ReadSdkCoreAsync(string adbPath, int port, string serial)
        {
            try
            {
                var result = await RunAsync(adbPath, $"-P {port} -s \"{serial}\" shell getprop ro.build.version.sdk", 1800).ConfigureAwait(false);
                return ParseSdk(result);
            }
            catch (Exception) { return 0; } // Detect, but do not block devices that hide properties.
        }

        internal static int ParseSdk(string text) =>
            int.TryParse(text?.Trim(), out int sdk) && sdk > 0 && sdk <= 1000 ? sdk : 0;

        internal static bool CanRunReceiver(int sdk) => sdk == 0 || sdk >= MinimumSupportedSdk;

        private static Task<string> RunAsync(string adbPath, string args, int timeoutMs)
        {
            // Run process creation and all pipe work off the WPF dispatcher.
            return Task.Run(async () =>
            {
                using (var process = new Process
                {
                    StartInfo = new ProcessStartInfo
                    {
                        FileName = adbPath,
                        Arguments = args,
                        UseShellExecute = false,
                        RedirectStandardOutput = true,
                        RedirectStandardError = true,
                        CreateNoWindow = true
                    },
                    EnableRaisingEvents = true
                })
                {
                    var exited = new TaskCompletionSource<int>(TaskCreationOptions.RunContinuationsAsynchronously);
                    process.Exited += (sender, args) =>
                    {
                        try { exited.TrySetResult(process.ExitCode); }
                        catch (InvalidOperationException) { exited.TrySetCanceled(); }
                    };
                    if (!process.Start()) throw new IOException("Unable to start ADB.");
                    var stdout = process.StandardOutput.ReadToEndAsync();
                    var stderr = process.StandardError.ReadToEndAsync();
                    Task all = Task.WhenAll(exited.Task, stdout, stderr);
                    if (await Task.WhenAny(all, Task.Delay(timeoutMs)).ConfigureAwait(false) != all)
                    {
                        try { process.Kill(); }
                        catch (Exception ex) when (ex is InvalidOperationException || ex is System.ComponentModel.Win32Exception) { }
                        _ = all.ContinueWith(t => { var ignored = t.Exception; }, TaskContinuationOptions.OnlyOnFaulted);
                        throw new TimeoutException("ADB command timed out.");
                    }
                    await all.ConfigureAwait(false);
                    if (await exited.Task.ConfigureAwait(false) != 0)
                        throw new IOException(await stderr.ConfigureAwait(false));
                    return await stdout.ConfigureAwait(false);
                }
            });
        }

        internal static bool MatchesPath(AdbDeviceInfo device, ConnectionPath path)
        {
            switch (path)
            {
                case ConnectionPath.UsbAdb: return !device.Wireless;
                case ConnectionPath.WirelessAdb: return device.Wireless;
                case ConnectionPath.Lan: return false;
                default: return true;
            }
        }

        internal static IEnumerable<AdbDeviceInfo> OrderedOnline(IEnumerable<AdbDeviceInfo> devices, ConnectionPath path)
        {
            return devices.Where(x => x.State == "device" && MatchesPath(x, path))
                .OrderBy(x => x.Wireless).ThenBy(x => x.Label, StringComparer.OrdinalIgnoreCase);
        }

        internal static List<AdbDeviceInfo> Parse(string listing)
        {
            var result = new List<AdbDeviceInfo>();
            var seen = new HashSet<string>(StringComparer.Ordinal);
            using (var lines = new StringReader(listing ?? string.Empty))
            {
                string line;
                bool header = false;
                while ((line = lines.ReadLine()) != null && result.Count < 64)
                {
                    if (!header)
                    {
                        header = line.Trim().Equals("List of devices attached", StringComparison.Ordinal);
                        continue;
                    }
                    var parts = line.Split(new[] { ' ', '\t' }, StringSplitOptions.RemoveEmptyEntries);
                    if (parts.Length < 2 || parts[0].Length > 255 || !seen.Add(parts[0])) continue;
                    var serial = parts[0];
                    var state = parts[1];
                    bool usb = false;
                    string label = serial;
                    for (int i = 2; i < parts.Length; i++)
                    {
                        if (parts[i].StartsWith("usb:", StringComparison.Ordinal)) usb = true;
                        if (parts[i].StartsWith("model:", StringComparison.Ordinal) && parts[i].Length > 6)
                            label = parts[i].Substring(6).Replace('_', ' ');
                    }
                    bool wireless = !usb && (serial.Contains(":") ||
                        serial.IndexOf("._adb", StringComparison.OrdinalIgnoreCase) >= 0 ||
                        serial.StartsWith("emulator-", StringComparison.OrdinalIgnoreCase));
                    result.Add(new AdbDeviceInfo(serial, state, label, wireless));
                }
            }
            return result;
        }
    }
}
