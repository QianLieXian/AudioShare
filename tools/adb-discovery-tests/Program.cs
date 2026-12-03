using System;
using System.Linq;
using System.IO;
using System.Diagnostics;
using System.Text;
using AudioShare;

static void Assert(bool condition, string description)
{
    if (!condition) throw new Exception(description);
    Console.WriteLine("PASS " + description);
}

const string fixture = """
    * daemon started successfully
    List of devices attached
    192.168.10.12:5555 device product:OnePlus model:OnePlus_13 device:dodge transport_id:3
    usb2 device usb:4-1 model:Zulu transport_id:4
    usb1 device usb:2-1 model:Alpha_Speaker transport_id:1
    adb-ID._adb-tls-connect._tcp device model:Pixel_9 transport_id:2
    emulator-5554 device model:Virtual_Device transport_id:5
    unauth-0 unauthorized usb:3-1 transport_id:7
    unseen-0 offline
    linux-perm no permissions (user in plugdev group)
    usb1 device usb:2-1 model:Duplicate
    bad-row-only
    """;

var devices = AdbDeviceDiscovery.Parse(fixture.Replace("\n", "\r\n"));
Assert(devices.Count == 8, "list parsing handles daemon lines, duplicate serials, incomplete lines and CRLF");
Assert(devices.Single(x => x.Serial == "usb1").Label == "Alpha Speaker", "human-readable hardware model");
Assert(devices.Single(x => x.Serial == "unauth-0").State == "unauthorized", "unauthorized separate from online");
Assert(devices.Single(x => x.Serial == "linux-perm").State == "no", "host permissions error is not a usable device");
var auto = AdbDeviceDiscovery.OrderedOnline(devices, ConnectionPath.Auto).ToArray();
Assert(auto.Select(x => x.Serial).Take(2).SequenceEqual(new[] {"usb1", "usb2"}), "auto prioritizes wired ADB");
Assert(auto.Select(x => x.Serial).Skip(2).SequenceEqual(new[] {"192.168.10.12:5555", "adb-ID._adb-tls-connect._tcp", "emulator-5554"}), "wireless address and mDNS routes are recognized");
Assert(AdbDeviceDiscovery.OrderedOnline(devices, ConnectionPath.WirelessAdb).Count() == 3, "manual wireless selection hides wired and unauthorized");
Assert(AdbDeviceDiscovery.OrderedOnline(devices, ConnectionPath.UsbAdb).Count() == 2, "manual USB selection hides wireless and unauthorized");
Assert(!AdbDeviceDiscovery.OrderedOnline(devices, ConnectionPath.Lan).Any(), "manual LAN selection ignores ADB");
Assert(AdbDeviceDiscovery.Parse(string.Empty).Count == 0, "empty output is safe");
Assert(AdbDeviceDiscovery.Parse("List of devices attached\n" + string.Join("\n",
    Enumerable.Range(0, 100).Select(i => $"serial{i} device"))).Count == 64, "device list is bounded");

Assert(AdbDeviceDiscovery.ParseSdk("36\r\n") == 36, "SDK parser tolerates ADB line endings");
Assert(AdbDeviceDiscovery.ParseSdk("denied") == 0 && AdbDeviceDiscovery.ParseSdk("1001") == 0,
    "unable to query SDK leaves compatibility unknown rather than false");
Assert(!AdbDeviceDiscovery.CanRunReceiver(19), "older-than-minimum Android does not enter auto candidates");
Assert(AdbDeviceDiscovery.CanRunReceiver(0) && AdbDeviceDiscovery.CanRunReceiver(21) &&
    AdbDeviceDiscovery.CanRunReceiver(36), "unknown and supported SDKs remain eligible to negotiate");

static bool ReadsLanPort(string packet, int expected) =>
    LanDiscoveryAnnouncement.TryReadAudioPort(Encoding.ASCII.GetBytes(packet), out int found) &&
    found == expected;
Assert(ReadsLanPort("picapico-audio-share@8088", 8088), "LAN discovery accepts legacy two-field announcements");
Assert(ReadsLanPort("picapico-audio-share@8088@0", 8088), "LAN discovery accepts Android with web controls disabled");
Assert(ReadsLanPort("picapico-audio-share@65535@8080", 65535), "LAN discovery uses stream and not web port");
Assert(!ReadsLanPort("picapico-audio-share@65536@8080", 65536) &&
    !ReadsLanPort("picapico-audio-share@0@8080", 0) &&
    !ReadsLanPort("picapico-audio-share@-1@8080", -1) &&
    !ReadsLanPort("picapico-audio-share@8088@8080@5", 8088), "LAN discovery rejects invalid announcements");

// A fake local adb CLI exercises argument propagation and the timeout without any phone.
if (!OperatingSystem.IsWindows())
{
    var folder = Directory.CreateTempSubdirectory("audioshare-adb-tests-");
    try
    {
        var adb = Path.Combine(folder.FullName, "fake-adb");
        File.WriteAllText(adb, "#!/bin/sh\n[ \"$*\" = \"-P 15037 devices -l\" ] || exit 2\nprintf 'List of devices attached\nusb device model:Test\n'\n");
        File.SetUnixFileMode(adb, UnixFileMode.UserRead | UnixFileMode.UserWrite | UnixFileMode.UserExecute);
        var scanned = await AdbDeviceDiscovery.ScanAsync(adb, 15037);
        Assert(scanned.Single().Label == "Test", "asynchronous CLI on the correct ADB server port");

        File.WriteAllText(adb, "#!/bin/sh\n[ \"$*\" = \"-P 15037 -s usb shell getprop ro.build.version.sdk\" ] || exit 2\necho 36\n");
        Assert(await AdbDeviceDiscovery.ReadSdkAsync(adb, 15037, "usb") == 36, "per-device SDK query uses the authorized serial");
        Assert(await AdbDeviceDiscovery.ReadSdkAsync(adb, 15037, "usb\" -H attacker") == 0,
            "invalid serial is not passed to the ADB command line");

        File.WriteAllText(adb, "#!/bin/sh\nexec sleep 30\n");
        var clock = Stopwatch.StartNew();
        try
        {
            await AdbDeviceDiscovery.ScanAsync(adb, 15037);
            throw new Exception("hung adb must time out");
        }
        catch (TimeoutException)
        {
            Assert(clock.Elapsed < TimeSpan.FromSeconds(8), "hung adb is cancelled without waiting for process exit");
        }
    }
    finally { folder.Delete(recursive: true); }
}
