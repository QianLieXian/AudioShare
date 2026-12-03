using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.IO.Compression;
using System.Threading;
using System.Threading.Tasks;
using AudioShare;

static void Check(bool value, string reason)
{
    if (!value) throw new Exception(reason);
}

static byte[] Samples(int bytes, byte value)
{
    var result = new byte[bytes];
    Array.Fill(result, value);
    return result;
}

var v3Source = Samples(1920, 0x2a);
byte[] v3Packet = new byte[v3Source.Length + 4];
int v3Length;
using (var lossless = new WireFrameEncoder(WirePcmMode.Lossless, v3Source.Length))
{
    v3Length = lossless.Encode(v3Packet, v3Source, 0, v3Source.Length);
    Check(v3Length < v3Source.Length && BitConverter.ToInt32(v3Packet) == v3Length - 4,
        "lossless encoding header/savings");
    Check(BitConverter.ToInt32(v3Packet, 4) == v3Source.Length, "lossless decoded byte count");
    using var deflate = new DeflateStream(new MemoryStream(v3Packet, 8, v3Length - 8),
        CompressionMode.Decompress);
    using var decoded = new MemoryStream();
    deflate.CopyTo(decoded);
    Check(decoded.ToArray().SequenceEqual(v3Source), "lossless round-trip");
    var tiny = new byte[]{0x12, 0xef, 0x43, 0xae};
    var raw = new byte[8];
    Check(lossless.Encode(raw, tiny, 0, 4) == 8 && BitConverter.ToInt32(raw) == -4,
        "expanding compressed data should use raw mode");
    Check(raw.Skip(4).SequenceEqual(tiny), "raw fallback bytes");
}

var v4Source = new byte[]{0, 0, 0xe8, 0x03, 0x18, 0xfc, 0xff, 0x7f, 0, 0x80, 0, 0};
var v4Packet = new byte[v4Source.Length + 4];
int v4Length;
using (var mulaw = new WireFrameEncoder(WirePcmMode.MuLaw, v4Source.Length))
{
    v4Length = mulaw.Encode(v4Packet, v4Source, 0, v4Source.Length);
    Check(v4Length == 10 && BitConverter.ToInt32(v4Packet) == 6, "G.711 alignment");
    Check(v4Packet.Skip(4).Take(6).SequenceEqual(new byte[]{0xff, 0xce, 0x4e, 0x80, 0x00, 0xff}),
        "G.711 signed/maximum known vectors");
}
if (args.Length == 2 && args[0] == "--emit-fixtures")
{
    Directory.CreateDirectory(args[1]);
    File.WriteAllBytes(Path.Combine(args[1], "deflate.pcm-wire"), v3Packet.Take(v3Length).ToArray());
    File.WriteAllBytes(Path.Combine(args[1], "mulaw.pcm-wire"), v4Packet.Take(v4Length).ToArray());
}
Check(PcmProtocol.Candidates(PcmModePreference.Auto)
    .SequenceEqual(new[]{WirePcmMode.Realtime, WirePcmMode.Legacy}), "Auto starts raw realtime before legacy without compression");
Check(PcmProtocol.Candidates(PcmModePreference.Lossless)
    .SequenceEqual(new[]{WirePcmMode.Lossless}), "explicit Deflate must not silently downgrade");
Check(PcmProtocol.Candidates(PcmModePreference.LowBandwidth)
    .SequenceEqual(new[]{WirePcmMode.MuLaw}), "explicit G.711 must not silently downgrade");
Check(PcmProtocol.Candidates(PcmModePreference.Realtime).SequenceEqual(new[]{WirePcmMode.Realtime}) &&
      PcmProtocol.Candidates(PcmModePreference.Legacy).SequenceEqual(new[]{WirePcmMode.Legacy}),
    "manual raw modes preserve the selected wire protocol");

var captureAttempts = new List<int>();
for (int ms = CaptureBufferPolicy.LowMilliseconds; ms > 0; ms = CaptureBufferPolicy.NextMilliseconds(ms))
    captureAttempts.Add(ms);
Check(captureAttempts.SequenceEqual(new[]{20, 45, 100}), "WASAPI capture retry increments buffer and stops at the compatibility ceiling");
Check(CaptureBufferPolicy.NextMilliseconds(-1) == 20 && CaptureBufferPolicy.NextMilliseconds(150) == 0,
    "capture fallback handles out-of-range requests without retry loops");

Check(PcmProtocol.RealtimeCommand == 5 && PcmProtocol.RealtimeReady == 0xa2 && PcmProtocol.LegacyReady == 0,
    "wire constants changed");
Check(PcmProtocol.PacketBytes(48000, 4) == 1920, "48 kHz stereo packet sizing");
Check(PcmProtocol.PacketBytes(44100, 16) == 7056, "44.1 kHz surround packet sizing");
Check(PcmProtocol.PacketBytes(11025, 2) == 222, "frame rounding");
var bytes = new byte[4];
PcmProtocol.WriteInt(bytes, 0, 0x01020304);
Check(bytes[0] == 4 && bytes[1] == 3 && bytes[2] == 2 && bytes[3] == 1, "endianness");

using (var cts = new CancellationTokenSource())
{
    using var stream = new BlockingRecorder();
    var sender = new RealtimePcmSender(stream, 48000, 4, cts.Token, () => { throw new Exception("unexpected abort"); });
    var running = sender.Run();
    sender.Offer(Samples(3840, 11));
    await stream.FirstWritten.Task.WaitAsync(TimeSpan.FromSeconds(2));
    sender.Offer(Samples(1920, 22));
    sender.Offer(Samples(1920, 33));
    stream.Unblock.TrySetResult();
    await stream.SecondWritten.Task.WaitAsync(TimeSpan.FromSeconds(2));
    cts.Cancel();
    await running.WaitAsync(TimeSpan.FromSeconds(2));
    Check(stream.Packets.Count == 2, "older capture blocks were transmitted");
    Check(stream.Packets[0].Length == 1924 && stream.Packets[1].Length == 1924, "framing size");
    Check(BitConverter.ToInt32(stream.Packets[0], 0) == 1920, "PCM omitted length");
    Check(stream.Packets[0][4] == 11 && stream.Packets[1][4] == 33, "did not retain freshest block");
}

using (var cts = new CancellationTokenSource())
{
    using var stream = new BurstRecorder();
    var sender = new RealtimePcmSender(stream, 48000, 4, cts.Token, () => { throw new Exception("unexpected abort"); });
    var running = sender.Run();
    // Five packets cover the normal half-period burst of the standard WASAPI buffer.
    sender.Offer(Samples(9600, 12));
    await stream.BurstWritten.Task.WaitAsync(TimeSpan.FromSeconds(2));
    cts.Cancel();
    await running.WaitAsync(TimeSpan.FromSeconds(2));
    Check(stream.PayloadBytes == 9600, "50ms standard-buffer burst was truncated");
}

using (var cts = new CancellationTokenSource())
{
    using var stream = new BlockingRecorder();
    bool aborted = false;
    var sender = new RealtimePcmSender(stream, 48000, 4, cts.Token, () => {
        aborted = true;
        stream.Unblock.TrySetResult();
    });
    var running = sender.Run();
    sender.Offer(Samples(1920, 44));
    try
    {
        await running.WaitAsync(TimeSpan.FromSeconds(3));
        throw new Exception("blocked socket did not time out");
    }
    catch (IOException)
    {
        Check(aborted, "did not abort a blocked socket");
    }
}

// Exercise the real Windows peer reader for EOF, compatibility, and a modern stalled peer.
using (var empty = new MemoryStream())
    await PeerReadWatchdog.DrainAsync(empty, TimeSpan.FromMilliseconds(50), CancellationToken.None);
foreach (int first in new[]{-1, 1})
{
    using var cancel = new CancellationTokenSource(TimeSpan.FromMilliseconds(200));
    using var scripted = new ScriptedPeerReads(first, cancel.Token);
    try
    {
        await PeerReadWatchdog.DrainAsync(scripted, TimeSpan.FromMilliseconds(50), cancel.Token);
        throw new InvalidOperationException("watchdog/cancellation expected");
    }
    catch (OperationCanceledException) when (first < 0)
    {
        Check(scripted.ReadCount == 1, "a heartbeat-less prior peer is not timed out before the explicit cancel");
    }
    catch (TimeoutException) when (first > 0)
    {
        Check(scripted.ReadCount == 2, "modern receiver times out once a heartbeat has been seen and later stops");
    }
}
using (var cancel = new CancellationTokenSource(TimeSpan.FromMilliseconds(150)))
using (var legacy = new ScriptedPeerReads(1, cancel.Token))
{
    try
    {
        await PeerReadWatchdog.DrainAsync(legacy, TimeSpan.Zero, cancel.Token);
        throw new InvalidOperationException("legacy task must stay pending until cancelled");
    }
    catch (OperationCanceledException)
    {
        Check(legacy.ReadCount == 2, "legacy stays compatible even after a byte then a silent period");
    }
}

Console.WriteLine("PASS: conditional receiver heartbeat watchdog, WASAPI buffer policy, PCM framing, Deflate/raw round-trip, G.711 golden vectors, Auto negotiation, latest-frame backpressure, 50ms burst, blocked-write timeout");

sealed class BlockingRecorder : MemoryStream
{
    public readonly List<byte[]> Packets = new();
    public readonly TaskCompletionSource FirstWritten = new(TaskCreationOptions.RunContinuationsAsynchronously);
    public readonly TaskCompletionSource SecondWritten = new(TaskCreationOptions.RunContinuationsAsynchronously);
    public readonly TaskCompletionSource Unblock = new(TaskCreationOptions.RunContinuationsAsynchronously);

    public override Task WriteAsync(byte[] buffer, int offset, int count, CancellationToken token)
    {
        Packets.Add(buffer.AsSpan(offset, count).ToArray());
        if (Packets.Count == 1)
        {
            FirstWritten.TrySetResult();
            return Unblock.Task;
        }
        SecondWritten.TrySetResult();
        return Task.CompletedTask;
    }
}


sealed class BurstRecorder : MemoryStream
{
    public readonly TaskCompletionSource BurstWritten = new(TaskCreationOptions.RunContinuationsAsynchronously);
    public int PayloadBytes { get; private set; }

    public override Task WriteAsync(byte[] buffer, int offset, int count, CancellationToken token)
    {
        if (count > 1924 || count < 4 || BitConverter.ToInt32(buffer, 0) != count - 4)
            throw new IOException("invalid burst packet");
        PayloadBytes += count - 4;
        if (PayloadBytes >= 9600) BurstWritten.TrySetResult();
        return Task.CompletedTask;
    }
}


sealed class ScriptedPeerReads : MemoryStream
{
    private readonly int first;
    private readonly CancellationToken stop;
    public int ReadCount { get; private set; }

    public ScriptedPeerReads(int first, CancellationToken stop)
    {
        this.first = first;
        this.stop = stop;
    }

    public override Task<int> ReadAsync(byte[] buffer, int offset, int count, CancellationToken token)
    {
        ReadCount++;
        if (ReadCount == 1 && first > 0) return Task.FromResult(first);
        return WaitForCancellation();

        async Task<int> WaitForCancellation()
        {
            await Task.Delay(Timeout.Infinite, stop);
            return 0;
        }
    }
}
