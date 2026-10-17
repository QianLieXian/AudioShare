package com.picapico.audioshare;

import android.annotation.SuppressLint;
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

public class TcpService extends NotificationService {
    private static final String TAG = "AudioShareService";
    private static final String HEAD = "picapico-audio-share";
    public  static final String CHANNEL_ID = "com.picapico.audio_share";
    public static int NOTIFICATION_ID = 1;
    private final IBinder binder = new TcpBinder();
    private MessageListener mListener;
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
    private HttpServer httpServer;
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
        int bufferLength = HEAD.length();
        byte[] buffer = new byte[bufferLength];
        int offset = 0;
        int bytesRead;
        while (offset < bufferLength &&
                (bytesRead = stream.read(buffer, offset, bufferLength - offset)) != -1){
            offset += bytesRead;
        }
        if(new String(buffer).equalsIgnoreCase(HEAD)){
            while ((bytesRead = stream.read(buffer, 0, 1)) != -1){
                if(bytesRead >= 1) return buffer[0];
            }
        }
        return 0;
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
            if(getPlaying() && getPlayerCloser() != null){
                try {
                    getPlayerCloser().close();
                } catch (IOException ignored) {
                }
                setPlayerCloser(null);
                for (int i = 0; i < 10; i++) {
                    if(!getPlaying()) break;
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException ignored) {
                    }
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
        if(command == 1 && !getPlaying()){
            int sampleRate = PcmStream.readInt(stream);
            int channel = PcmStream.normalizeChannelMask(PcmStream.readInt(stream));
            PcmStream.validateFormat(sampleRate, channel);
            int audioFormat = AudioFormat.ENCODING_PCM_16BIT;
            int bufferSizeInBytes = AudioTrack.getMinBufferSize(sampleRate, channel, audioFormat);
            if (bufferSizeInBytes <= 0) {
                throw new IOException("Unsupported PCM format: rate=" + sampleRate + " mask=" + channel);
            }
            if(isLocal){
                ((LocalSocket)socket).setSoTimeout(30000);
                ((LocalSocket)socket).setReceiveBufferSize(bufferSizeInBytes);
            }else {
                ((Socket)socket).setSoTimeout(30000);
                ((Socket)socket).setReceiveBufferSize(bufferSizeInBytes);
            }
            if (!claimPlayer(socket)) {
                socket.close();
                return;
            }
            new Thread(() -> playAudio(
                    sampleRate,
                    channel,
                    audioFormat,
                    bufferSizeInBytes,
                    socket,
                    stream,
                    outputStream
            )).start();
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
                    processSocketClient(clientSocket);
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
                    processSocketClient(clientSocket);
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

    @SuppressLint("ApplySharedPref")
    public synchronized void setHttpRunning(boolean running) {
        if(running) {
            mSharedPreferences.edit().putBoolean("http-server", true).apply();
            startHttpServer();
        }else {
            String message = getResources().getString(R.string.musiche_closed) + ", " + getResources().getString(R.string.effective_after_restart);
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
            final Intent intent = getPackageManager().getLaunchIntentForPackage(getPackageName());
            if(intent != null){
                startActivity(intent);
            }
            mSharedPreferences.edit().putBoolean("http-server", false).commit();
            android.os.Process.killProcess(android.os.Process.myPid());
        }
        if(mListener != null){
            notifyMessage();
        }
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

    private void playAudio(int sampleRateInHz, int channelConfig, int audioEncoding, int bufferSizeInBytes, Closeable closer, InputStream inputStream, OutputStream outputStream){
        long receivedBytes = 0;
        long writtenBytes = 0;
        long nextStats = 0;
        try {
            initNotification();
            mWakeLockManager.acquireWakeLock();
            if(httpServer != null) httpServer.getAudioPlayer().pause();
            int channelCount = Integer.bitCount(channelConfig);
            if (channelCount <= 0) channelCount = 2;
            Log.i(TAG, "PCM start: manufacturer=" + Build.MANUFACTURER + " model=" + Build.MODEL
                    + " sdk=" + Build.VERSION.SDK_INT + " api=" + mAudioApi
                    + " rate=" + sampleRateInHz + " mask=" + channelConfig
                    + " channels=" + channelCount + " buffer=" + bufferSizeInBytes);
            boolean prepared = false;
            try {
                mAudioEngine = AudioOutputFactory.create(mAudioApi);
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
            if (!prepared) {
                Log.e(TAG, "prepare audio engine failed");
                mAudioEngine.release();
                mAudioEngine = null;
                return;
            }
            if (!requestAudioFocus()) throw new IOException("Audio focus denied");
            byte[] buffer = new byte[bufferSizeInBytes];
            int dataLength;
            try {
                mAudioEngine.start();
            } catch (RuntimeException e) {
                if (mAudioEngine instanceof com.picapico.audioshare.audio.AudioTrackEngine) throw e;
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
            outputStream.write(new byte[1]);
            outputStream.flush();
            mSocketOutputStream = outputStream;
            notifyMessage();
            DataInputStream stream = new DataInputStream(inputStream);
            while (!destroyed) {
                dataLength = PcmStream.readFrameLength(stream, channelCount * 2);
                if (dataLength == 0) continue;
                if (dataLength > buffer.length) buffer = new byte[dataLength];
                stream.readFully(buffer, 0, dataLength);
                receivedBytes += dataLength;
                if (httpServer != null && httpServer.getAudioPlayer().isPlaying()) continue;
                // One thread owns the buffer and engine, including release. Never overwrite
                // PCM while a blocking write is using it; finish partial writes as well.
                PcmStream.writeFully(mAudioEngine, buffer, dataLength);
                writtenBytes += dataLength;
                long now = android.os.SystemClock.elapsedRealtime();
                if (now >= nextStats) {
                    Log.i(TAG, "PCM progress: receivedBytes=" + receivedBytes
                            + " writtenBytes=" + writtenBytes + " peak=" + PcmStream.peak16(buffer, dataLength)
                            + " mediaVolume=" + mAudioManager.getStreamVolume(AudioManager.STREAM_MUSIC));
                    nextStats = now + 10000;
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "play audio error", e);
        } finally {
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
            Log.i(TAG, "play audio ended: receivedBytes=" + receivedBytes + " writtenBytes=" + writtenBytes);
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
