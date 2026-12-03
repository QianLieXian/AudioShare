package com.picapico.audioshare;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import com.phicomm.speaker.player.light.PlayerVisualizer;
import com.picapico.audioshare.audio.AudioApi;
import com.picapico.audioshare.audio.AudioOutputEngine;
import com.picapico.audioshare.audio.AudioOutputFactory;
import com.picapico.audioshare.audio.PcmStream;
import com.picapico.audioshare.audio.PcmPacketQueue;
import com.picapico.audioshare.audio.WirePcmDecoder;
import com.picapico.audioshare.musiche.player.AudioPlayer;
import com.picapico.audioshare.musiche.HttpServer;
import com.picapico.audioshare.musiche.notification.NotificationService;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public class TcpService extends NotificationService {
    private static final String TAG = "AudioShareService";
    private static final String HEAD = "picapico-audio-share";
    public  static final String CHANNEL_ID = "com.picapico.audio_share";
    public static int NOTIFICATION_ID = 1;
    private final IBinder binder = new TcpBinder();
    private volatile MessageListener mListener;
    private volatile LocalServerSocket localServerSocket = null;
    private volatile ServerSocket serverSocket = null;
    private AudioManager mAudioManager = null;
    private AudioOutputEngine mAudioEngine = null;
    private volatile OutputStream mSocketOutputStream = null;
    private volatile AudioApi mAudioApi = AudioApi.AUDIO_TRACK;
    private int maxAudioVolume = 15;

    private volatile boolean destroyed;
    private Timer broadcastTimer;
    private AudioFocusRequest audioFocusRequest;
    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        Log.i(TAG, "audio focus changed: " + change);
        if (change < 0) closePlayer();
    };
    private WakeLockManager mWakeLockManager;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private volatile HttpServer httpServer;
    private final ExecutorService tcpHandshakes = handshakeExecutor("TCP");
    private final ExecutorService adbHandshakes = handshakeExecutor("ADB");
    private volatile int activeTransportMode = -1;

    // Never block the accept loop on a partial hello, and never queue unbounded sockets.
    private static ExecutorService handshakeExecutor(String transport) {
        return new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS,
                new SynchronousQueue<>(), runnable -> new Thread(runnable, "AudioShare-" + transport + "-hello"));
    }

    public int getActiveTransportMode() { return activeTransportMode; }

    private void submitClient(Closeable socket, ExecutorService executor) {
        try {
            executor.execute(() -> {
                try {
                    processSocketClient(socket);
                } catch (IOException | RuntimeException e) {
                    closeQuietly(socket);
                    if (!destroyed) Log.d(TAG, "Client handshake ended: " + e);
                }
            });
        } catch (RejectedExecutionException e) {
            closeQuietly(socket);
        }
    }

    private static void closeQuietly(Closeable closer) {
        if (closer != null) {
            try { closer.close(); } catch (IOException ignored) { }
        }
    }
    private SharedPreferences mSharedPreferences;
    @Override
    public void onCreate() {
        super.onCreate();
        mWakeLockManager = new WakeLockManager(this);
        Log.i(TAG, "Service on created");
        mSharedPreferences = getSharedPreferences("app", Context.MODE_PRIVATE);
        mAudioApi = resolveAudioApiPreference();
        setAudioManager((AudioManager) getSystemService(Context.AUDIO_SERVICE));
        if(mSharedPreferences.getBoolean("http-server", true)){
            this.startHttpServer();
        }
        new Thread(this::startLocalServer, "AudioShare-USB").start();
        new Thread(this::startServer, "AudioShare-TCP").start();
        this.startBroadcastTimer();
    }
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Log.i(TAG, "Service on start command");
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        Log.i(TAG, "Service on task removed");
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        destroyed = true;
        if (broadcastTimer != null) broadcastTimer.cancel();
        tcpHandshakes.shutdownNow();
        adbHandshakes.shutdownNow();
        closePlayer();
        stopForeground(true);
        Log.i(TAG, "Service on destroy");
        try {
            if(localServerSocket != null){
                localServerSocket.close();
                localServerSocket = null;
            }
        } catch (IOException e) {
            Log.e(TAG, "close local server error: " + e);
        }
        try {
            if(serverSocket != null){
                serverSocket.close();
                serverSocket = null;
            }
        } catch (IOException e) {
            Log.e(TAG, "close tcp server error: " + e);
        }
        if(httpServer != null) httpServer.stop();
    }

    private byte readHead(InputStream stream) throws IOException {
        byte[] bytes = new byte[HEAD.length()];
        DataInputStream data = new DataInputStream(stream);
        data.readFully(bytes);
        for (int i = 0; i < bytes.length; i++) {
            if (Character.toLowerCase((char) bytes[i]) != HEAD.charAt(i)) return 0;
        }
        return data.readByte();
    }

    private void processControlStream(byte command, InputStream stream) {
        if(command == 2){
            try {
                int volume = Math.max(0, Math.min(100, PcmStream.readInt(stream)));
                // Keep a nonzero PC volume audible on devices with few volume steps.
                setVolume((maxAudioVolume * volume + 99) / 100);
            } catch (IOException e) {
                Log.e(TAG, "read volume error: " + e);
            }
        }else if(command == 3) {
            PlayerVisualizer.updateTimeMillis();
        }else if(command == 4) {
            closePlayer();
            synchronized (this) {
                long end = android.os.SystemClock.elapsedRealtime() + 500;
                while (isPlaying) {
                    long remaining = end - android.os.SystemClock.elapsedRealtime();
                    if (remaining <= 0) break;
                    try { wait(remaining); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                }
            }
        }
    }

    private void setVolume(int volume) {
        mHandler.post(() -> {
            try {
                Log.i(TAG, "set music volume " + volume);
                mAudioManager.setStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        volume,
                        AudioManager.FLAG_SHOW_UI);
            } catch (Exception e) {
                Log.w(TAG, "set media volume failed", e);
            }
        });
    }

    private void processSocketClient(Closeable socket) throws IOException {
        InputStream stream;
        OutputStream outputStream;
        boolean isLocal = false;
        if (socket instanceof LocalSocket){
            stream = ((LocalSocket)socket).getInputStream();
            outputStream = ((LocalSocket)socket).getOutputStream();
            isLocal = true;
        }else if (socket instanceof Socket){
            stream = ((Socket)socket).getInputStream();
            outputStream = ((Socket)socket).getOutputStream();
        }else {
            return;
        }
        byte command = readHead(stream);
        Log.i(TAG, "client connected: " + command);
        final PcmStream.Mode wireMode = PcmStream.Mode.forCommand(command);
        final boolean realtime = wireMode != null && wireMode != PcmStream.Mode.LEGACY;
        if(wireMode != null && !getPlaying()){
            int sampleRate = PcmStream.readInt(stream);
            int channel = PcmStream.normalizeChannelMask(PcmStream.readInt(stream));
            PcmStream.validateFormat(sampleRate, channel);
            int audioFormat = AudioFormat.ENCODING_PCM_16BIT;
            final int wireChannels = Integer.bitCount(channel);
            int targetMask = channel;
            int candidateBuffer = AudioTrack.getMinBufferSize(sampleRate, targetMask, audioFormat);
            if (candidateBuffer <= 0 && wireChannels > 2) {
                targetMask = AudioFormat.CHANNEL_OUT_STEREO;
                candidateBuffer = AudioTrack.getMinBufferSize(sampleRate, targetMask, audioFormat);
            }
            if (candidateBuffer <= 0) {
                throw new IOException("Unsupported PCM format: rate=" + sampleRate + " mask=" + channel);
            }
            final int outputMask = targetMask;
            final int bufferSizeInBytes = candidateBuffer;
            int receiveBytes = realtime
                    ? Math.max(1024, PcmStream.v2MaximumBytes(sampleRate, Integer.bitCount(channel) * 2) * 2)
                    : bufferSizeInBytes;
            if (isLocal) {
                ((LocalSocket)socket).setSoTimeout(30000);
                try { ((LocalSocket)socket).setReceiveBufferSize(receiveBytes); }
                catch (IOException ignored) { /* OEM socket may not expose tuning. */ }
            } else {
                ((Socket)socket).setSoTimeout(30000);
                try { ((Socket)socket).setReceiveBufferSize(receiveBytes); }
                catch (IOException ignored) { /* Keep the OS default. */ }
            }
            if (!claimPlayer(socket)) {
                socket.close();
                return;
            }
            final boolean adb = isLocal;
            new Thread(() -> playAudio(
                    sampleRate,
                    channel,
                    outputMask,
                    audioFormat,
                    bufferSizeInBytes,
                    socket,
                    stream,
                    outputStream,
                    wireMode,
                    adb
            ), "AudioShare-PCM-output").start();
        }else {
            processControlStream(command, stream);
            socket.close();
        }
    }

    private void startLocalServer(){
        Log.i(TAG, "prepare start local server");
        try {
            localServerSocket = new LocalServerSocket(HEAD);
            while (!destroyed && localServerSocket != null){
                LocalSocket clientSocket = null;
                try {
                    clientSocket = localServerSocket.accept();
                    Log.i(TAG, "local server client accept");
                    clientSocket.setSoTimeout(5000);
                    submitClient(clientSocket, adbHandshakes);
                } catch (Exception e) {
                    if(clientSocket != null){
                        try {
                            clientSocket.close();
                        } catch (Exception ignored) {
                        }
                    }
                    Log.e(TAG, "process local client error: " + e);
                    e.printStackTrace();
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "start local server error: " + e);
        } finally {
            try {
                if(localServerSocket != null) {
                    localServerSocket.close();
                }
            } catch (IOException e) {
                Log.e(TAG, "close local server error: " + e);
            }
        }
    }
    private void startHttpServer(){
        if(httpServer != null) return;
        Log.i(TAG, "prepare http start server");
        int port = NetworkUtils.getFreePort(Build.MANUFACTURER.equalsIgnoreCase("phicomm") ? 8090 : 8080);
        this.setHttpPort(port);
        httpServer = new HttpServer(getApplicationContext(), port).start();
        httpServer.getAudioPlayer().setMediaMetaChangedListener(new AudioPlayer.OnMediaMetaChangedListener() {
            @Override
            public void onMediaMetaChanged(boolean playing, int position) {
                setMetaData(playing, position);
            }

            @Override
            public void onMediaMetaChanged(String title, String artist, String album, String artwork, boolean lover, boolean playing, int position, int duration) {
                setMetaData(title, artist, album, artwork, lover, playing, position, duration);
            }
        });
        this.setMediaSessionCallback(httpServer.getAudioPlayer().getNotificationCallback());
        httpServer.setSharedPreferences(getSharedPreferences("config", Context.MODE_PRIVATE));
        httpServer.setAssetManager(getAssets());
        httpServer.setVersionName(mVersionName);
        httpServer.setAudioManager(mAudioManager);
    }
    private void startServer(){
        Log.i(TAG, "prepare tcp start server");
        try {
            int port = NetworkUtils.getFreePort();
            serverSocket = new ServerSocket(port);
            setListenPort(port);
            if(mListener != null){
                notifyMessage();
            }
            while (!destroyed && serverSocket != null && !serverSocket.isClosed()){
                Socket clientSocket = null;
                try {
                    clientSocket = serverSocket.accept();
                    clientSocket.setTcpNoDelay(true);
                    clientSocket.setSoTimeout(5000);
                    submitClient(clientSocket, tcpHandshakes);
                } catch (Exception e) {
                    if(clientSocket != null){
                        try {
                            clientSocket.close();
                        } catch (Exception ignored) {
                        }
                    }
                    Log.e(TAG, "accept tcp server error: " + e);
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "start tcp server error: " + e);
        } finally {
            try {
                if(serverSocket != null) {
                    serverSocket.close();
                }
            } catch (IOException e) {
                Log.e(TAG, "close tcp server error: " + e);
            }
        }
    }

    private boolean isPlaying = false;
    private Closeable playerCloser = null;

    private synchronized void setPlaying(boolean playing) {
        isPlaying = playing;
        if (!playing) notifyAll();
    }

    private synchronized boolean claimPlayer(Closeable closer) {
        if (destroyed || isPlaying) return false;
        isPlaying = true;
        playerCloser = closer;
        return true;
    }

    private void closePlayer() {
        Closeable closer = getPlayerCloser();
        if (closer != null) {
            try {
                closer.close();
            } catch (IOException e) {
                Log.w(TAG, "close player failed", e);
            }
        }
    }

    private synchronized void setPlayerCloser(Closeable closer) {
        playerCloser = closer;
    }

    private synchronized Closeable getPlayerCloser() {
        return playerCloser;
    }

    public synchronized boolean getPlaying() {
        return isPlaying;
    }

    private int listenPort = 8088;

    private synchronized void setListenPort(int listenPort) {
        this.listenPort = listenPort;
    }

    public synchronized int getListenPort() {
        return listenPort;
    }

    private int httpPort = 8088;
    private String mVersionName="";

    private synchronized void setHttpPort(int httpPort) {
        this.httpPort = httpPort;
    }

    public synchronized int getHttpPort() {
        return httpPort;
    }

    public synchronized boolean getHttpRunning() {
        return mSharedPreferences.getBoolean("http-server", true) && httpServer != null;
    }

    public synchronized void setHttpRunning(boolean running) {
        mSharedPreferences.edit().putBoolean("http-server", running).apply();
        if (running) {
            startHttpServer();
        } else {
            HttpServer current = httpServer;
            httpServer = null;
            setMediaSessionCallback(null);
            if (current != null) current.stop();
        }
        notifyMessage();
    }

    private AudioApi resolveAudioApiPreference() {
        String value = mSharedPreferences.getString("audio-api", AudioApi.AUDIO_TRACK.name());
        AudioApi api = AudioApi.fromPreference(value);
        if (api == AudioApi.AAUDIO && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return AudioApi.AUDIO_TRACK;
        }
        return api;
    }

    public AudioApi getAudioApi() {
        return mAudioApi;
    }

    public void setPreferredAudioApi(AudioApi api) {
        if (api == null || api == mAudioApi) return;
        if (getPlaying()) {
            Toast.makeText(this, R.string.audio_api_reconnect, Toast.LENGTH_SHORT).show();
        }
        mSharedPreferences.edit().putString("audio-api", api.name()).apply();
        mAudioApi = resolveAudioApiPreference();
        if (mListener != null) {
            notifyMessage();
        }
    }

    private void notifyMessage() {
        mHandler.post(() -> {
            if (mListener != null) mListener.onMessage();
        });
    }

    public void setMessageListener(MessageListener listener){
        mListener = listener;
    }

    public void setAudioManager(AudioManager audioManager){
        mAudioManager = audioManager;
        maxAudioVolume = mAudioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        if(httpServer != null) httpServer.setAudioManager(audioManager);
    }
    public void setVersionName(String versionName){
        mVersionName = versionName;
        if(httpServer != null) httpServer.setVersionName(versionName);
    }

    private void playAudio(int sampleRateInHz, int wireChannelConfig, int channelConfig,
                           int audioEncoding, int bufferSizeInBytes,
                           Closeable closer, InputStream inputStream, OutputStream outputStream,
                           PcmStream.Mode wireMode, boolean adb){
        final boolean realtime = wireMode != PcmStream.Mode.LEGACY;
        java.util.concurrent.atomic.AtomicLong receivedBytes = new java.util.concurrent.atomic.AtomicLong();
        long writtenBytes = 0;
        long nextStats = 0;
        PcmPacketQueue queue = null;
        Thread reader = null;
        try {
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO); }
            catch (RuntimeException ignored) { }
            initNotification();
            mWakeLockManager.acquireWakeLock();
            HttpServer music = httpServer;
            if(music != null) music.getAudioPlayer().pause();
            int channelCount = Integer.bitCount(channelConfig);
            int wireChannelCount = Integer.bitCount(wireChannelConfig);
            Log.i(TAG, "PCM start: manufacturer=" + Build.MANUFACTURER + " model=" + Build.MODEL
                    + " sdk=" + Build.VERSION.SDK_INT + " api=" + mAudioApi
                    + " rate=" + sampleRateInHz + " mask=" + channelConfig
                    + " channels=" + channelCount + " wireChannels=" + wireChannelCount + " wire=" + wireMode
                    + " buffer=" + bufferSizeInBytes);
            boolean prepared = false;
            try {
                mAudioEngine = AudioOutputFactory.create(mAudioApi, realtime);
                prepared = mAudioEngine.prepare(sampleRateInHz, channelCount, channelConfig, audioEncoding, bufferSizeInBytes);
            } catch (LinkageError | RuntimeException e) {
                Log.w(TAG, "preferred audio engine unavailable", e);
            }
            if (!prepared) {
                Log.w(TAG, "preferred audio api failed, fallback to AudioTrack");
                if (mAudioEngine != null) mAudioEngine.release();
                mAudioEngine = AudioOutputFactory.create(AudioApi.AUDIO_TRACK);
                prepared = mAudioEngine.prepare(sampleRateInHz, channelCount, channelConfig, audioEncoding, bufferSizeInBytes);
            }
            if (!prepared && channelCount > 2) {
                // Some OEM implementations report a valid min buffer for an output
                // they cannot actually open. Keep wire framing and mix locally.
                channelConfig = AudioFormat.CHANNEL_OUT_STEREO;
                channelCount = 2;
                bufferSizeInBytes = AudioTrack.getMinBufferSize(sampleRateInHz, channelConfig, audioEncoding);
                if (bufferSizeInBytes > 0) {
                    mAudioEngine.release();
                    mAudioEngine = AudioOutputFactory.create(AudioApi.AUDIO_TRACK);
                    prepared = mAudioEngine.prepare(sampleRateInHz, channelCount, channelConfig,
                            audioEncoding, bufferSizeInBytes);
                }
            }
            if (!prepared) {
                Log.e(TAG, "prepare audio engine failed");
                mAudioEngine.release();
                mAudioEngine = null;
                return;
            }
            if (!requestAudioFocus()) throw new IOException("Audio focus denied");
            int frameSize = wireChannelCount * 2;
            int maximum = realtime ? PcmStream.v2MaximumBytes(sampleRateInHz, frameSize) : PcmStream.MAX_PACKET_BYTES;
            byte[] buffer = new byte[realtime ? maximum : Math.min(bufferSizeInBytes, maximum)];
            int dataLength;
            try {
                mAudioEngine.start();
            } catch (RuntimeException e) {
                if (mAudioEngine instanceof com.picapico.audioshare.audio.AudioTrackEngine
                        && !realtime && mAudioApi == AudioApi.AUDIO_TRACK) throw e;
                Log.w(TAG, "preferred engine start failed, fallback to AudioTrack", e);
                mAudioEngine.release();
                mAudioEngine = AudioOutputFactory.create(AudioApi.AUDIO_TRACK);
                if (!mAudioEngine.prepare(sampleRateInHz, channelCount, channelConfig, audioEncoding, bufferSizeInBytes)) {
                    throw new IOException("Fallback AudioTrack preparation failed", e);
                }
                mAudioEngine.start();
            }
            int sessionId = mAudioEngine.getAudioSessionId();
            if (sessionId > 0) {
                PlayerVisualizer.startBase(sessionId);
            } else {
                PlayerVisualizer.stopBase();
            }
            Log.i(TAG, "play audio ready to read: engine=" + mAudioEngine.getClass().getSimpleName()
                    + " session=" + sessionId + " mediaVolume="
                    + mAudioManager.getStreamVolume(AudioManager.STREAM_MUSIC));
            outputStream.write(wireMode.ready);
            outputStream.flush();
            mSocketOutputStream = outputStream;
            activeTransportMode = wireMode.ordinal() * 2 + (adb ? 1 : 0);
            notifyMessage();
            DataInputStream stream = new DataInputStream(inputStream);
            if (realtime) {
                // Read independently of the Android HAL. If it stalls, the network reader
                // replaces oldest PCM rather than letting TCP accumulate a delayed stream.
                int bufferedBytes = ((sampleRateInHz * 55 + 999) / 1000) * frameSize;
                queue = new PcmPacketQueue(5, maximum, 65, bufferedBytes);
                final PcmPacketQueue target = queue;
                reader = new Thread(() -> readRealtime(stream, wireMode, frameSize, maximum, target, receivedBytes),
                        "AudioShare-PCM-reader");
                reader.start();
            }
            while (!destroyed) {
                if (realtime) {
                    dataLength = queue.take(buffer);
                    if (dataLength < 0) break;
                } else {
                    dataLength = PcmStream.readFrameLength(stream, frameSize);
                    if (dataLength == 0) continue;
                    if (dataLength > buffer.length) buffer = new byte[dataLength];
                    stream.readFully(buffer, 0, dataLength);
                    receivedBytes.addAndGet(dataLength);
                }
                music = httpServer;
                if (music != null && music.getAudioPlayer().isPlaying()) continue;
                if (wireChannelCount != channelCount) {
                    dataLength = PcmStream.downmixToStereo(buffer, dataLength, wireChannelConfig);
                }
                PcmStream.writeFully(mAudioEngine, buffer, dataLength);
                writtenBytes += dataLength;
                long now = android.os.SystemClock.elapsedRealtime();
                if (now >= nextStats) {
                    Log.i(TAG, "PCM progress: receivedBytes=" + receivedBytes.get()
                            + " writtenBytes=" + writtenBytes + " peak=" + PcmStream.peak16(buffer, dataLength)
                            + " droppedPackets=" + (queue == null ? 0 : queue.getDropped())
                            + " mediaVolume=" + mAudioManager.getStreamVolume(AudioManager.STREAM_MUSIC));
                    nextStats = now + 10000;
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "play audio error", e);
        } finally {
            activeTransportMode = -1;
            if (queue != null) queue.close(null);
            closeQuietly(closer);
            if (reader != null) reader.interrupt();
            PlayerVisualizer.stopBase();
            try {
                inputStream.close();
            } catch (Exception e) {
                Log.e(TAG, "stop stream error: " + e);
            }
            try {
                closer.close();
            } catch (Exception e) {
                Log.e(TAG, "close audio socket error: " + e);
            }
            stopAudio();
            abandonAudioFocus();
            stopSocketOutputStream();
            stopForeground(true);
            mWakeLockManager.releaseWakeLock();
            setPlayerCloser(null);
            setPlaying(false);
            if (mListener != null) notifyMessage();
            Log.i(TAG, "play audio ended: receivedBytes=" + receivedBytes.get() + " writtenBytes=" + writtenBytes);
        }
    }

    private static void readRealtime(DataInputStream stream, PcmStream.Mode wireMode, int frameSize, int maximum,
                                     PcmPacketQueue queue, java.util.concurrent.atomic.AtomicLong receivedBytes) {
        byte[] packet = new byte[maximum];
        IOException failure = null;
        try (WirePcmDecoder decoder = new WirePcmDecoder(wireMode, frameSize, maximum)) {
            while (!Thread.currentThread().isInterrupted()) {
                int length = decoder.read(stream, packet);
                if (length == 0) continue;
                receivedBytes.addAndGet(length);
                queue.offer(packet, length, System.nanoTime());
            }
        } catch (IOException e) {
            failure = e;
        } finally {
            queue.close(failure);
        }
    }

    private boolean requestAudioFocus() {
        int result;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setOnAudioFocusChangeListener(focusListener, mHandler)
                    .build();
            result = mAudioManager.requestAudioFocus(audioFocusRequest);
        } else {
            result = mAudioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN);
        }
        Log.i(TAG, "audio focus request: " + result);
        return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }

    private void abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (audioFocusRequest != null) mAudioManager.abandonAudioFocusRequest(audioFocusRequest);
            audioFocusRequest = null;
        } else {
            mAudioManager.abandonAudioFocus(focusListener);
        }
    }

    private void stopAudio(){
        try {
            if(mAudioEngine != null) {
                try {
                    mAudioEngine.stop();
                } finally {
                    mAudioEngine.release();
                    mAudioEngine = null;
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "stop audio error: " + e);
        }
    }

    private void stopSocketOutputStream(){
        OutputStream output = mSocketOutputStream;
        mSocketOutputStream = null;
        try {
            if (output != null) output.close();
        } catch (Exception e) {
            Log.e(TAG, "stop output stream error: " + e);
        }
    }
    private void createNotificationChannel(){
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            NotificationChannel serviceChannel = new NotificationChannel(
                    CHANNEL_ID,
                    getResources().getString(R.string.app_name),
                    NotificationManager.IMPORTANCE_LOW
            );
            serviceChannel.enableLights(false);
            serviceChannel.enableVibration(false);
            NotificationManager manager = getSystemService(NotificationManager.class);
            if(manager != null) manager.createNotificationChannel(serviceChannel);
        }
    }
    private void initNotification(){
        createNotificationChannel();
        int flag = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flag |= PendingIntent.FLAG_IMMUTABLE;
        }
        Intent infoIntent = new Intent(this, MainActivity.class);
        PendingIntent pendingInfo = PendingIntent.getActivity(this, 0, infoIntent, flag);
        Notification mNotification = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentIntent(pendingInfo)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setContentTitle(getResources().getString(R.string.app_name))
                .setContentText(getResources().getString(R.string.app_name))
                .build();
        if(ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.WAKE_LOCK) ==
                PackageManager.PERMISSION_GRANTED) {
            startForeground(NOTIFICATION_ID, mNotification);
        }
    }
    private void startBroadcastTimer(){
        broadcastTimer = new Timer("AudioShare-discovery");
        broadcastTimer.schedule(new TimerTask() {
            @Override
            public void run() {
                if (getPlaying()) {
                    try {
                        OutputStream output = mSocketOutputStream;
                        if (output != null) {
                            output.write(new byte[1]);
                            Log.i(TAG, "send heartbeat");
                        }
                    } catch (IOException e) {
                        Log.e(TAG, "send heartbeat err: " + e);
                    }
                    return;
                }
                try (DatagramSocket socket = new DatagramSocket(0)) {
                    socket.setBroadcast(true);
                    String message = HEAD + "@" + getListenPort() + "@" + getHttpPort();
                    byte[] data = message.getBytes();
                    for (int i = 58261; i < 58271; i++) {
                        socket.send(new DatagramPacket(data, data.length,
                                new InetSocketAddress(NetworkUtils.BROADCAST_ADDRESS, i)));
                    }
                    Log.i(TAG, "send broadcast " + socket.getLocalPort());
                } catch (Exception e) {
                    Log.e(TAG, "send broadcast error ", e);
                }
            }
        }, 0, 1000L * 5);
    }

    public class TcpBinder extends Binder {
        TcpService getService() {
            return TcpService.this;
        }
    }

    public interface MessageListener {
        void onMessage();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        Log.i(TAG, "Service on bind");
        return binder;
    }
}
