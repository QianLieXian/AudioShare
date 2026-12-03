using System.Globalization;
using System.Text;

namespace AudioShare
{
    internal static class LanDiscoveryAnnouncement
    {
        private const string Prefix = "picapico-audio-share";
        private const int MaxAnnouncementLength = 32;

        internal static bool TryReadAudioPort(byte[] datagram, out int audioPort)
        {
            audioPort = 0;
            if (datagram == null || datagram.Length > MaxAnnouncementLength) return false;
            var fields = Encoding.ASCII.GetString(datagram).Split('@');
            if (fields.Length < 2 || fields.Length > 3 || fields[0] != Prefix ||
                !TryPort(fields[1], out int port) || port == 0) return false;
            // Current Android includes a web control port; older receivers may not.
            if (fields.Length == 3 && !TryPort(fields[2], out _)) return false;
            audioPort = port;
            return true;
        }

        private static bool TryPort(string value, out int port)
        {
            port = 0;
            return value.Length > 0 && value.Length <= 5 &&
                int.TryParse(value, NumberStyles.None, CultureInfo.InvariantCulture, out port) && port <= 65535;
        }
    }
}
