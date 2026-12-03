package com.picapico.audioshare.musiche;

import android.util.Log;

import com.picapico.audioshare.NetworkUtils;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.List;

public class BroadcastReceiver {
    private static final String TAG = "AudioShareBCReceiver";
    private static final String HEAD = "picapico-audio-share";
    public interface OnRemoteServerReceivedListener {
        void OnRemoteServerReceived(String hostname, String port);
    }
    private volatile OnRemoteServerReceivedListener remoteServerReceivedListener;
    private DatagramSocket socket;
    private boolean started;
    private volatile boolean stopped;
    private final String localAddresses;

    public BroadcastReceiver() {
        localAddresses = getIPV4();
    }

    public void setRemoteServerReceivedListener(OnRemoteServerReceivedListener listener) {
        remoteServerReceivedListener = listener;
    }

    public synchronized void start() {
        if (started || stopped) return;
        started = true;
        new Thread(this::startReceiveBroadcast, "AudioShare-web-discovery").start();
    }

    private void startReceiveBroadcast() {
        DatagramSocket receiver = null;
        for (int port = 58261; port < 58271 && !stopped; port++) {
            try {
                receiver = new DatagramSocket(port);
                receiver.setBroadcast(true);
                break;
            } catch (Exception ignored) {
                if (receiver != null) receiver.close();
                receiver = null;
            }
        }
        if (receiver == null) {
            if (!stopped) Log.w(TAG, "cannot listen udp");
            return;
        }
        synchronized (this) {
            if (stopped) {
                receiver.close(); // Stop can win before the receive thread publishes its socket.
                return;
            }
            socket = receiver;
        }
        byte[] buffer = new byte[128];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        try {
            while (!stopped) {
                packet.setLength(buffer.length);
                receiver.receive(packet);
                OnRemoteServerReceivedListener listener = remoteServerReceivedListener;
                if (listener == null || stopped) continue;
                InetAddress address = packet.getAddress();
                if (address == null || address.getHostAddress() == null
                        || localAddresses.contains(address.getHostAddress())) continue;
                String[] messages = new String(packet.getData(), 0, packet.getLength()).split("@");
                if (messages.length < 3 || !messages[0].startsWith(HEAD)) continue;
                listener.OnRemoteServerReceived(address.getHostAddress(), messages[2]);
            }
        } catch (Exception e) {
            if (!stopped) Log.e(TAG, "cannot receive udp: " + e.getMessage());
        } finally {
            receiver.close();
            synchronized (this) {
                if (socket == receiver) socket = null;
            }
        }
    }

    public synchronized void stop() {
        stopped = true;
        remoteServerReceivedListener = null;
        if (socket != null) socket.close();
        socket = null;
    }

    private String getIPV4() {
        StringBuilder addresses = new StringBuilder();
        List<InetAddress> allAddresses = NetworkUtils.getAllInetAddress();
        for (InetAddress address : allAddresses) {
            if (address instanceof Inet4Address) addresses.append("-").append(address.getHostAddress()).append("-");
        }
        return addresses.toString();
    }
}
