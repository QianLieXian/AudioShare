package com.picapico.audioshare;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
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
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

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
import java.util.Collections;
import java.util.Set;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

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
    private volatile AudioApi mAudioApi = AudioApi.AUDIO_TRACK;
    private int maxAudioVolume = 15;

    private volatile boolean destroyed;
    private Timer broadcastTimer;
    private WakeLockManager mWakeLockManager;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private volatile HttpServer httpServer;
    private final ExecutorService tcpHandshakes = handshakeExecutor("TCP");
    private final ExecutorService adbHandshakes = handshakeExecutor("ADB");
    private volatile int activeTransportMode = -1;
    private volatile AudioApi activeAudioOutput;
    private static final int REALTIME_IDLE_MS = 15_000, LEGACY_IDLE_MS = 30_000;
    private static final int FOCUS_NORMAL = 0, FOCUS_DUCK = 1, FOCUS_PAUSE = 2;
    private final ExecutorService heartbeatWriter = new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), runnable -> new Thread(runnable, "AudioShare-heartbeat"));
    private final Set<Closeable> handshakeClients = Collections.newSetFromMap(new ConcurrentHashMap<Closeable, Boolean>());
    private volatile PlaybackSession activeSession;
    private static final Object VISUALIZER_LOCK = new Object();
    private static PlaybackSession visualizerOwner;

    private static final class PlaybackSession {
        final Closeable socket;
        final int idleMs;
        final AtomicBoolean closing = new AtomicBoolean();
        final AtomicLong receivedBytes = new AtomicLong();
        volatile long lastFrameAt = SystemClock.elapsedRealtime();
        volatile OutputStream heartbeatOutput;
        volatile PcmPacketQueue queue;
        volatile int focusState = FOCUS_NORMAL;
        volatile int focusGeneration;
        AudioFocusRequest focusRequest; // Accessed only by the playback thread.
        AudioManager.OnAudioFocusChangeListener focusListener;

        PlaybackSession(Closeable socket, boolean realtime) {
            this.socket = socket;
            idleMs = realtime ? REALTIME_IDLE_MS : LEGACY_IDLE_MS;
        }

        void close() {
            if (!closing.compareAndSet(false, true)) return;
            PcmPacketQueue current = queue;
            if (current != null) current.close(null);
            disconnectSocket(socket);
        }

        synchronized void changeFocus(int next) {
            if (closing.get() || next == focusState) return;
            focusState = next;
            focusGeneration++;
            PcmPacketQueue current = queue;
            if (current != null) current.discardForPause();
        }

        synchronized boolean publish(PcmPacketQueue target, PcmPacketQueue.Frame frame,
                                     int length, int generation) {
            if (closing.get() || generation != focusGeneration || focusState == FOCUS_PAUSE) return false;
            target.publish(frame, length, System.nanoTime());
            return true;
        }
    }

    // Never block the accept loop on a partial hello, and never queue unbounded sockets.
    private static ExecutorService handshakeExecutor(String transport) {
        return new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS,
                new SynchronousQueue<>(), runnable -> new Thread(runnable, "AudioShare-" + transport + "-hello"));
    }

    public int getActiveTransportMode() { return activeTransportMode; }

    @Nullable
    public AudioApi getActiveAudioOutput() { return activeAudioOutput; }

    private void submitClient(Closeable socket, ExecutorService executor) {
        handshakeClients.add(socket);
        if (destroyed) {
            handshakeClients.remove(socket);
            closeQuietly(socket);
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    processSocketClient(socket);
                } catch (IOException | RuntimeException e) {
                    closeQuietly(socket);
                    if (!destroyed) Log.d(TAG, "Client handshake ended: " + e);
                } finally {
                    handshakeClients.remove(socket);
                }
            });
        } catch (RejectedExecutionException e) {
            handshakeClients.remove(socket);
            closeQuietly(socket);
        }
    }

    private static void closeQuietly(Closeable closer) {
        if (closer != null) {
            try { closer.close(); } catch (IOException | RuntimeException ignored) { }
        }
    }
    private static void disconnectSocket(Closeable closer) {
        // Explicit shutdown wakes blocking read/write calls even on OEMs whose
        // LocalSocket close() only releases this Java object's descriptor reference.
        if (closer instanceof LocalSocket) {
            LocalSocket socket = (LocalSocket) closer;
            try { socket.shutdownInput(); } catch (IOException | RuntimeException ignored) { }
            try { socket.shutdownOutput(); } catch (IOException | RuntimeException ignored) { }
        } else if (closer instanceof Socket) {
            Socket socket = (Socket) closer;
            try { socket.shutdownInput(); } catch (IOException | RuntimeException ignored) { }
            try { socket.shutdownOutput(); } catch (IOException | RuntimeException ignored) { }
        }
        closeQuietly(closer);
    }

    private synchronized boolean enterPlaybackForeground(PlaybackSession session) {
        if (destroyed || activeSession != session || session.closing.get()) return false;
        invalidateWebNotification();
        initNotification();
        mWakeLockManager.acquireWakeLock();
        return true;
    }

    @Override
    protected boolean webMayUpdateNotification() {
        return !destroyed && httpServer != null && activeSession == null;
    }

    private static void startVisualizer(PlaybackSession session, int audioSessionId) {
        if (audioSessionId <= 0) return;
        synchronized (VISUALIZER_LOCK) {
            if (session.closing.get()) return;
            visualizerOwner = session;
            try { PlayerVisualizer.startBase(audioSessionId); }
            catch (LinkageError | RuntimeException e) { Log.d(TAG, "Visualizer unavailable", e); }
        }
    }

    private static void stopVisualizer(PlaybackSession session) {
        synchronized (VISUALIZER_LOCK) {
            if (visualizerOwner != session) return;
            visualizerOwner = null;
            try { PlayerVisualizer.stopBase(); }
            catch (LinkageError | RuntimeException e) { Log.d(TAG, "Visualizer cleanup unavailable", e); }
        }
    }

    private static String backendDiagnostics(AudioOutputEngine engine) {
        if (engine == null) return "";
        try { return engine.diagnostics(); }
        catch (LinkageError | RuntimeException ignored) { return "backendDiagnosticsUnavailable"; }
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
        if(mSharedPreferences.getBoolean("http-server", false)){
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
    public synchronized void onTaskRemoved(Intent rootIntent) {
        // NotificationService stops the foreground notification on task removal,
        // but PCM is independently owned by this service (stopWithTask=false).
        // Use the same monitor as claimPlayer()/enterPlaybackForeground() so an
        // idle task removal cannot demote a newly starting background stream.
        if (activeSession == null) super.onTaskRemoved(rootIntent);
        Log.i(TAG, activeSession == null ? "Idle task removed" : "Task removed; retaining PCM foreground");
    }

    @Override
    public void onDestroy() {
        PlaybackSession session;
        synchronized (this) {
            destroyed = true;
            session = activeSession;
        }
        if (broadcastTimer != null) broadcastTimer.cancel();
        heartbeatWriter.shutdownNow();
        tcpHandshakes.shutdownNow();
        adbHandshakes.shutdownNow();
        for (Closeable client : handshakeClients) disconnectSocket(client);
        if (session != null) {
            session.close();
            stopVisualizer(session);
        }
        try { stopForeground(true); } catch (RuntimeException e) { Log.d(TAG, "Foreground already stopped", e); }
        try { mWakeLockManager.releaseWakeLock(); } catch (RuntimeException e) { Log.d(TAG, "Wake lock already released", e); }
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
        HttpServer music = httpServer;
        httpServer = null;
        try {
            if (music != null) music.stop();
        } finally {
            super.onDestroy();
        }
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
            PlaybackSession stopped = activeSession;
            if (stopped == null) return;
            stopped.close();
            synchronized (this) {
                long end = SystemClock.elapsedRealtime() + 500;
                while (activeSession == stopped) {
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
            final AudioApi preferred = mAudioApi;
            int targetMask = channel;
            int candidateBuffer = AudioTrack.getMinBufferSize(sampleRate, targetMask, audioFormat);
            if (candidateBuffer <= 0 && preferred == AudioApi.OPENSL) {
                // OpenSL is not constrained by AudioTrack's getMinBufferSize result.
                // This hint is not reused if we later fall back to AudioTrack.
                candidateBuffer = PcmStream.v2MaximumBytes(sampleRate, wireChannels * 2);
            } else if (candidateBuffer <= 0 && wireChannels > 2) {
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
            int idleMs = realtime ? REALTIME_IDLE_MS : LEGACY_IDLE_MS;
            if (isLocal) {
                ((LocalSocket)socket).setSoTimeout(idleMs);
                try { ((LocalSocket)socket).setReceiveBufferSize(receiveBytes); }
                catch (IOException ignored) { /* OEM socket may not expose tuning. */ }
            } else {
                ((Socket)socket).setSoTimeout(idleMs);
                try { ((Socket)socket).setReceiveBufferSize(receiveBytes); }
                catch (IOException ignored) { /* Keep the OS default. */ }
            }
            PlaybackSession session = claimPlayer(socket, realtime);
            if (session == null) {
                socket.close();
                return;
            }
            final boolean adb = isLocal;
            try {
                new Thread(() -> playAudio(
                        sampleRate, channel, outputMask, audioFormat, bufferSizeInBytes,
                        session, stream, outputStream, wireMode, adb, preferred
                ), "AudioShare-PCM-output").start();
            } catch (RuntimeException | Error e) {
                session.close();
                releasePlayer(session);
                throw e;
            }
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
                    if (!destroyed) Log.w(TAG, "Local socket connection failed", e);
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
    private void startHttpServer() {
        if (httpServer != null) return;
        Log.i(TAG, "prepare http start server");
        HttpServer candidate = null;
        try {
            int port = NetworkUtils.getFreePort(Build.MANUFACTURER.equalsIgnoreCase("phicomm") ? 8090 : 8080);
            candidate = new HttpServer(getApplicationContext(), port);
            final HttpServer callbackSource = candidate;
            candidate.getAudioPlayer().setMediaMetaChangedListener(new AudioPlayer.OnMediaMetaChangedListener() {
                @Override
                public void onMediaMetaChanged(boolean playing, int position) {
                    synchronized (TcpService.this) {
                        if (httpServer == callbackSource) setMetaData(playing, position);
                    }
                }

                @Override
                public void onMediaMetaChanged(String title, String artist, String album, String artwork, boolean lover, boolean playing, int position, int duration) {
                    synchronized (TcpService.this) {
                        if (httpServer == callbackSource) {
                            setMetaData(title, artist, album, artwork, lover, playing, position, duration);
                        }
                    }
                }
            });
            candidate.setSharedPreferences(getSharedPreferences("config", Context.MODE_PRIVATE));
            candidate.setAssetManager(getAssets());
            candidate.setVersionName(mVersionName);
            candidate.setAudioManager(mAudioManager);
            candidate.start();
            setMediaSessionCallback(candidate.getAudioPlayer().getNotificationCallback());
            httpServer = candidate;
            setHttpPort(port);
        } catch (RuntimeException e) {
            if (candidate != null) candidate.stop();
            mSharedPreferences.edit().putBoolean("http-server", false).apply();
            setHttpPort(0);
            Log.w(TAG, "Unable to enable web controls", e);
        }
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
                    if (!destroyed) Log.w(TAG, "LAN socket connection failed", e);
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

    private synchronized PlaybackSession claimPlayer(Closeable socket, boolean realtime) {
        if (destroyed || activeSession != null) return null;
        activeSession = new PlaybackSession(socket, realtime);
        return activeSession;
    }

    private synchronized void releasePlayer(PlaybackSession session) {
        if (activeSession != session) return;
        activeTransportMode = -1;
        activeAudioOutput = null;
        activeSession = null;
        notifyAll();
    }

    public boolean getPlaying() { return activeSession != null; }

    private int listenPort = 8088;

    private synchronized void setListenPort(int listenPort) {
        this.listenPort = listenPort;
    }

    public synchronized int getListenPort() {
        return listenPort;
    }

    private int httpPort;
    private String mVersionName="";

    private synchronized void setHttpPort(int httpPort) {
        this.httpPort = httpPort;
    }

    public synchronized int getHttpPort() {
        return httpPort;
    }

    public synchronized boolean getHttpRunning() {
        return mSharedPreferences.getBoolean("http-server", false) && httpServer != null;
    }

    public synchronized void setHttpRunning(boolean running) {
        mSharedPreferences.edit().putBoolean("http-server", running).apply();
        if (running) {
            startHttpServer();
        } else {
            HttpServer current = httpServer;
            httpServer = null;
            invalidateWebNotification();
            setHttpPort(0);
            setMediaSessionCallback(null);
            if (current != null) {
                // Playback callbacks are now suppressed during Web teardown.
                // Retire the optional foreground notification explicitly, but
                // never demote the PCM session that may currently own the service.
                if (activeSession == null) {
                    try { stopForeground(true); }
                    catch (RuntimeException e) { Log.d(TAG, "Web foreground already stopped", e); }
                }
                current.stop();
            }
        }
        notifyMessage();
    }

    private AudioApi resolveAudioApiPreference() {
        String value = mSharedPreferences.getString("audio-api", AudioApi.AUDIO_TRACK.name());
        AudioApi api = AudioApi.fromPreference(value);
        if (api == AudioApi.AUDIO_TRACK_LOW_LATENCY && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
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
                           int audioEncoding, int bufferSizeInBytes, PlaybackSession session,
                           InputStream inputStream, OutputStream outputStream, PcmStream.Mode wireMode,
                           boolean adb, AudioApi preferred) {
        final boolean realtime = wireMode != PcmStream.Mode.LEGACY;
        long writtenBytes = 0, nextStats = 0, worstQueueAge = 0, legacyTrimBytes = 0;
        PcmPacketQueue queue = null;
        AudioOutputEngine engine = null;
        Thread reader = null;
        String backendStats = "";
        try {
            if (destroyed || session.closing.get()) return;
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO); }
            catch (RuntimeException ignored) { }
            if (!enterPlaybackForeground(session)) return;
            HttpServer music = httpServer;
            if (music != null) music.getAudioPlayer().pause();

            final int wireChannels = Integer.bitCount(wireChannelConfig);
            int channels = Integer.bitCount(channelConfig);
            AudioApi requestedBackend = preferred; // This session retains its selected engine.
            boolean prepared = false;
            try {
                engine = AudioOutputFactory.create(requestedBackend, realtime);
                prepared = engine.prepare(sampleRateInHz, channels, channelConfig, audioEncoding, bufferSizeInBytes);
            } catch (LinkageError | RuntimeException e) {
                Log.w(TAG, "Preferred audio engine unavailable", e);
            }
            if (!prepared) {
                if (engine != null) engine.release();
                requestedBackend = AudioApi.AUDIO_TRACK;
                engine = AudioOutputFactory.create(requestedBackend);
                bufferSizeInBytes = AudioTrack.getMinBufferSize(sampleRateInHz, channelConfig, audioEncoding);
                prepared = bufferSizeInBytes > 0 &&
                        engine.prepare(sampleRateInHz, channels, channelConfig, audioEncoding, bufferSizeInBytes);
            }
            if (!prepared && channels > 2) {
                channelConfig = AudioFormat.CHANNEL_OUT_STEREO;
                channels = 2;
                bufferSizeInBytes = AudioTrack.getMinBufferSize(sampleRateInHz, channelConfig, audioEncoding);
                if (bufferSizeInBytes > 0)
                    prepared = engine.prepare(sampleRateInHz, channels, channelConfig, audioEncoding, bufferSizeInBytes);
            }
            if (!prepared) throw new IOException("Could not prepare audio output");
            if (session.closing.get() || !requestAudioFocus(session)) throw new IOException("Audio focus unavailable");
            try {
                engine.start();
            } catch (RuntimeException e) {
                if (!realtime && requestedBackend == AudioApi.AUDIO_TRACK) throw e;
                Log.w(TAG, "Preferred engine start failed; using standard AudioTrack", e);
                engine.release();
                requestedBackend = AudioApi.AUDIO_TRACK;
                engine = AudioOutputFactory.create(requestedBackend);
                bufferSizeInBytes = AudioTrack.getMinBufferSize(sampleRateInHz, channelConfig, audioEncoding);
                boolean fallback = bufferSizeInBytes > 0 &&
                        engine.prepare(sampleRateInHz, channels, channelConfig, audioEncoding, bufferSizeInBytes);
                if (!fallback && channels > 2) {
                    channelConfig = AudioFormat.CHANNEL_OUT_STEREO;
                    channels = 2;
                    bufferSizeInBytes = AudioTrack.getMinBufferSize(sampleRateInHz, channelConfig, audioEncoding);
                    fallback = bufferSizeInBytes > 0 &&
                            engine.prepare(sampleRateInHz, channels, channelConfig, audioEncoding, bufferSizeInBytes);
                }
                if (!fallback) throw new IOException("Fallback AudioTrack preparation failed", e);
                engine.start();
            }
            if (session.closing.get()) return;
            activeAudioOutput = engine.actualBackend(requestedBackend);
            backendStats = backendDiagnostics(engine);
            int sessionId = engine.getAudioSessionId();
            startVisualizer(session, sessionId);

            int frameSize = wireChannels * 2;
            int maximum = realtime ? PcmStream.v2MaximumBytes(sampleRateInHz, frameSize) : PcmStream.MAX_PACKET_BYTES;
            final DataInputStream stream = new DataInputStream(inputStream);
            // Legacy permits large framed packets. Keep parsing its original limit,
            // but never allocate or play seconds of stale PCM from a single packet.
            byte[] legacyBuffer = realtime ? null : new byte[((sampleRateInHz * 120 + 999) / 1000) * frameSize];
            if (realtime) {
                int byteBudget = ((sampleRateInHz * 55 + 999) / 1000) * frameSize;
                int catchUp = ((sampleRateInHz * 35 + 999) / 1000) * frameSize;
                queue = new PcmPacketQueue(5, maximum, 65, byteBudget, catchUp);
                session.queue = queue;
            }
            outputStream.write(wireMode.ready);
            outputStream.flush();
            session.heartbeatOutput = outputStream;
            activeTransportMode = wireMode.ordinal() * 2 + (adb ? 1 : 0);
            Log.i(TAG, "PCM ready: sdk=" + Build.VERSION.SDK_INT + " wire=" + wireMode +
                    " transport=" + (adb ? "ADB" : "LAN") + " rate=" + sampleRateInHz +
                    " channels=" + channels + " wireChannels=" + wireChannels + " backend=" + activeAudioOutput +
                    " audioSession=" + sessionId + " " + backendStats);
            notifyMessage();
            if (realtime) {
                final PcmPacketQueue target = queue;
                reader = new Thread(() -> readRealtime(stream, wireMode, frameSize, maximum, target, session),
                        "AudioShare-PCM-reader");
                reader.start();
            }

            while (!destroyed && !session.closing.get()) {
                byte[] buffer;
                int length;
                PcmPacketQueue.Frame frame = null;
                int focusGeneration = session.focusGeneration;
                if (realtime) {
                    frame = queue.takeFrame();
                    if (frame == null) break;
                    buffer = frame.bytes();
                    length = frame.length();
                    worstQueueAge = Math.max(worstQueueAge, frame.queueAgeNanos());
                } else {
                    int incoming = PcmStream.readFrameLength(stream, frameSize);
                    length = incoming == 0 ? 0 : PcmStream.readNewest(stream, legacyBuffer, incoming);
                    session.receivedBytes.addAndGet(incoming);
                    legacyTrimBytes += incoming - length;
                    session.lastFrameAt = SystemClock.elapsedRealtime();
                    if (length == 0) continue;
                    buffer = legacyBuffer;
                }

                try {
                    final int focus = session.focusState;
                    if (session.closing.get() || focusGeneration != session.focusGeneration || focus == FOCUS_PAUSE)
                        continue;
                    music = httpServer;
                    if (music != null && music.getAudioPlayer().isPlaying()) continue;
                    if (wireChannels != channels) length = PcmStream.downmixToStereo(buffer, length, wireChannelConfig);
                    if (focus == FOCUS_DUCK) attenuatePcm16(buffer, length);
                    PcmStream.writeFully(engine, buffer, length);
                    writtenBytes += length;

                    long now = SystemClock.elapsedRealtime();
                    if (now >= nextStats) {
                        PcmPacketQueue.Stats stats = queue == null ? null : queue.snapshot();
                        Log.i(TAG, "PCM progress: decodedBytes=" + session.receivedBytes.get() + " outputBytes=" +
                                writtenBytes + " peak=" + PcmStream.peak16(buffer, length) +
                                " maxQueueAgeMs=" + worstQueueAge / 1_000_000 +
                                " queuePeakBytes=" + (stats == null ? 0 : stats.peakBytes) +
                                " pressureDrops=" + (stats == null ? 0 : stats.droppedByPressure) +
                                " expiredDrops=" + (stats == null ? 0 : stats.droppedByAge) +
                                " pauseDrops=" + (stats == null ? 0 : stats.droppedForPause) +
                                " legacyTrimBytes=" + legacyTrimBytes + " " + backendDiagnostics(engine));
                        worstQueueAge = 0;
                        nextStats = now + 10000;
                    }
                } finally {
                    if (frame != null) queue.release(frame);
                }
            }
        } catch (LinkageError | Exception e) {
            if (!session.closing.get()) Log.w(TAG, "PCM playback ended", e);
        } finally {
            session.close();
            session.heartbeatOutput = null;
            if (queue != null) queue.close(null);
            if (reader != null) reader.interrupt();
            stopVisualizer(session);
            try {
                if (engine != null) {
                    backendStats = backendDiagnostics(engine);
                    engine.stop();
                }
            } catch (LinkageError | RuntimeException e) {
                Log.w(TAG, "Audio engine stop failed", e);
            } finally {
                if (engine != null) {
                    try { engine.release(); }
                    catch (LinkageError | RuntimeException e) { Log.w(TAG, "Audio engine release failed", e); }
                }
            }
            try { abandonAudioFocus(session); }
            catch (RuntimeException e) { Log.w(TAG, "Audio focus cleanup failed", e); }
            try { if (!destroyed) stopForeground(true); }
            catch (RuntimeException e) { Log.w(TAG, "Foreground cleanup failed", e); }
            try { mWakeLockManager.releaseWakeLock(); }
            catch (RuntimeException e) { Log.w(TAG, "Wake lock cleanup failed", e); }
            finally {
                releasePlayer(session);
                notifyMessage();
            }
            Log.i(TAG, "PCM ended: decodedBytes=" + session.receivedBytes.get() + " outputBytes=" +
                    writtenBytes + " dropped=" + (queue == null ? 0 : queue.getDropped()) + " " + backendStats);
        }
    }

    private static void attenuatePcm16(byte[] pcm, int length) {
        for (int i = 0; i + 1 < length; i += 2) {
            int scaled = (short) ((pcm[i] & 0xff) | (pcm[i + 1] << 8)) / 4;
            pcm[i] = (byte) scaled;
            pcm[i + 1] = (byte) (scaled >> 8);
        }
    }

    private static void readRealtime(DataInputStream stream, PcmStream.Mode wireMode, int frameSize,
                                     int maximum, PcmPacketQueue queue, PlaybackSession session) {
        IOException failure = null;
        try (WirePcmDecoder decoder = new WirePcmDecoder(wireMode, frameSize, maximum)) {
            while (!session.closing.get() && !Thread.currentThread().isInterrupted()) {
                PcmPacketQueue.Frame frame = queue.acquireForWrite();
                if (frame == null) break;
                boolean handedOff = false;
                try {
                    final int generation = session.focusGeneration;
                    int length = decoder.read(stream, frame.bytes());
                    session.lastFrameAt = SystemClock.elapsedRealtime();
                    if (length == 0) continue;
                    session.receivedBytes.addAndGet(length);
                    if (!session.publish(queue, frame, length, generation)) queue.discardWriteForPause(frame);
                    handedOff = true;
                } finally {
                    if (!handedOff) queue.cancelWrite(frame);
                }
            }
        } catch (IOException e) {
            failure = e;
        } finally {
            queue.close(failure);
        }
    }

    private boolean requestAudioFocus(PlaybackSession session) {
        session.focusListener = change -> {
            if (activeSession != session || session.closing.get()) return;
            if (change == AudioManager.AUDIOFOCUS_LOSS) session.close();
            else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) session.changeFocus(FOCUS_PAUSE);
            else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) session.changeFocus(FOCUS_DUCK);
            else if (change > 0) session.changeFocus(FOCUS_NORMAL);
        };
        int result;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            session.focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setOnAudioFocusChangeListener(session.focusListener, mHandler)
                    .build();
            result = mAudioManager.requestAudioFocus(session.focusRequest);
        } else {
            result = mAudioManager.requestAudioFocus(session.focusListener, AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN);
        }
        Log.i(TAG, "Audio focus request: " + result);
        return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }

    private void abandonAudioFocus(PlaybackSession session) {
        if (session.focusListener == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (session.focusRequest != null) mAudioManager.abandonAudioFocusRequest(session.focusRequest);
        } else {
            mAudioManager.abandonAudioFocus(session.focusListener);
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
        startForeground(NOTIFICATION_ID, mNotification);
    }
    private void startBroadcastTimer(){
        broadcastTimer = new Timer("AudioShare-discovery");
        broadcastTimer.schedule(new TimerTask() {
            @Override
            public void run() {
                PlaybackSession session = activeSession;
                if (session != null) {
                    if (SystemClock.elapsedRealtime() - session.lastFrameAt >= session.idleMs) {
                        Log.d(TAG, "Closing idle PCM session");
                        session.close();
                        return;
                    }
                    OutputStream output = session.heartbeatOutput;
                    if (output != null && !session.closing.get()) {
                        try {
                            heartbeatWriter.execute(() -> {
                                if (activeSession != session || session.closing.get()) return;
                                try { output.write(0); }
                                catch (IOException e) { session.close(); }
                            });
                        } catch (RejectedExecutionException ignored) {
                            // One in-flight heartbeat is sufficient. Never block discovery on it.
                        }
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
