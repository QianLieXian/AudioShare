using System;
using System.Collections.Generic;
using System.IO;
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

Console.WriteLine("PASS: PCM framing, sample alignment, latest-frame backpressure, blocked-write timeout");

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
