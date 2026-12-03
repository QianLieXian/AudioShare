package com.picapico.audioshare;

import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import com.picapico.audioshare.audio.AudioApi;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {
    private static final String TAG = "AudioShare";
    private static final int MAX_DISPLAYED_ADDRESSES = 12;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService addressExecutor = Executors.newSingleThreadExecutor();
    private final List<AudioApi> audioApis = new ArrayList<>();
    private final Runnable render = this::renderServiceState;
    private final Runnable refresh = this::refreshAddresses;
    private final TcpService.MessageListener messageListener = this::scheduleRender;
    private TcpService tcpService;
    private ConnectivityManager connectivity;
    private boolean networkCallbackRegistered;
    private boolean bindingRegistered;
    private boolean started;
    private boolean addressRefreshRunning;
    private int addressRequest;
    private int lastListenPort = -1;
    private int lastHttpPort = -1;
    private String addresses = "";
    private String httpAddress = "";
    private TextView ipAddress;
    private SwitchCompat managerSwitch;
    private TextView managerText;
    private TextView connectionText;
    private TextView transportText;
    private TextView activeAudioOutput;
    private TextView signalState;
    private Spinner audioApiSpinner;
    private View copyAddress;
    private String versionName = "";

    private final ConnectivityManager.NetworkCallback networkCallback =
            new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) { scheduleAddressRefresh(); }
        @Override public void onLost(Network network) { scheduleAddressRefresh(); }
        @Override public void onLinkPropertiesChanged(Network network,
                                                       LinkProperties properties) {
            scheduleAddressRefresh();
        }
    };

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            if (!started || !bindingRegistered) return;
            tcpService = ((TcpService.TcpBinder) service).getService();
            tcpService.setVersionName(versionName);
            tcpService.setMessageListener(messageListener);
            lastListenPort = -1;
            lastHttpPort = -1;
            audioApiSpinner.setEnabled(true);
            renderServiceState();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            releaseServiceReference();
            renderServiceState();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        applySystemInsets(findViewById(R.id.mainScroll));
        ipAddress = findViewById(R.id.ipAddress);
        managerSwitch = findViewById(R.id.managerSwitch);
        managerText = findViewById(R.id.managerText);
        connectionText = findViewById(R.id.connectionText);
        transportText = findViewById(R.id.transportText);
        activeAudioOutput = findViewById(R.id.activeAudioOutput);
        signalState = findViewById(R.id.signalState);
        audioApiSpinner = findViewById(R.id.audioApiSpinner);
        copyAddress = findViewById(R.id.copyAddress);
        connectivity = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        readVersion();
        setupAudioApiSpinner();
        managerSwitch.setOnClickListener(view -> {
            TcpService service = tcpService;
            if (service == null) return;
            try {
                service.setHttpRunning(managerSwitch.isChecked());
            } catch (RuntimeException e) {
                Log.w(TAG, "Unable to change web controls", e);
                Toast.makeText(this, R.string.web_control_error, Toast.LENGTH_SHORT).show();
            }
            scheduleRender();
        });
        managerText.setOnClickListener(view -> openWebControl());
        copyAddress.setOnClickListener(view -> copyAddresses());
        renderServiceState();
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        connectionText.setText(R.string.receiver_starting);
        signalState.setText(R.string.signal_starting);
        signalState.setSelected(false);
        Intent intent = new Intent(this, TcpService.class);
        try {
            // This entry point is visible. TcpService promotes itself only when audio starts;
            // startForegroundService would impose a foreground-notification deadline while idle.
            startService(intent);
        } catch (IllegalStateException | SecurityException e) {
            Log.w(TAG, "Unable to start the audio receiver", e);
        }
        try {
            // Even if background service start is denied by an OEM, the visible Activity
            // may still bind and accept connections while on screen.
            bindingRegistered = bindService(intent, connection, BIND_AUTO_CREATE);
        } catch (IllegalStateException | SecurityException e) {
            Log.w(TAG, "Unable to bind the audio receiver", e);
        }
        if (!bindingRegistered) {
            connectionText.setText(R.string.receiver_unavailable);
            signalState.setText(R.string.signal_unavailable);
        }
        registerNetworkCallback();
    }

    @Override
    protected void onStop() {
        started = false;
        addressRequest++;
        mainHandler.removeCallbacks(render);
        mainHandler.removeCallbacks(refresh);
        if (networkCallbackRegistered && connectivity != null) {
            try {
                connectivity.unregisterNetworkCallback(networkCallback);
            } catch (IllegalArgumentException e) {
                Log.w(TAG, "Network callback already unregistered", e);
            }
            networkCallbackRegistered = false;
        }
        releaseServiceReference();
        if (bindingRegistered) {
            unbindService(connection);
            bindingRegistered = false;
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        addressExecutor.shutdownNow();
        mainHandler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void releaseServiceReference() {
        if (tcpService != null) tcpService.setMessageListener(null);
        tcpService = null;
        audioApiSpinner.setEnabled(false);
        managerSwitch.setEnabled(false);
        managerText.setClickable(false);
        managerText.setText(R.string.musiche_closed);
        copyAddress.setEnabled(false);
        lastListenPort = -1;
        lastHttpPort = -1;
        addresses = "";
        httpAddress = "";
        ipAddress.setText(R.string.no_lan_address);
    }

    private void applySystemInsets(View root) {
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        boolean isNight = (getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        getWindow().setStatusBarColor(Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                ? Color.TRANSPARENT : Color.BLACK);
        getWindow().setNavigationBarColor(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? Color.TRANSPARENT : Color.BLACK);
        WindowCompat.getInsetsController(getWindow(), root).setAppearanceLightStatusBars(!isNight);
        WindowCompat.getInsetsController(getWindow(), root).setAppearanceLightNavigationBars(!isNight);
        final int left = root.getPaddingLeft();
        final int top = root.getPaddingTop();
        final int right = root.getPaddingRight();
        final int bottom = root.getPaddingBottom();
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, windowInsets) -> {
            Insets insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout());
            view.setPadding(left + insets.left, top + insets.top,
                    right + insets.right, bottom + insets.bottom);
            return windowInsets;
        });
        ViewCompat.requestApplyInsets(root);
    }

    private void readVersion() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            versionName = info.versionName == null ? "" : info.versionName;
            ((TextView) findViewById(R.id.versionName)).setText(
                    getString(R.string.app_version, versionName, Build.VERSION.SDK_INT));
        } catch (PackageManager.NameNotFoundException e) {
            Log.w(TAG, "Unable to read app version", e);
        }
    }

    private void setupAudioApiSpinner() {
        List<String> labels = new ArrayList<>();
        audioApis.add(AudioApi.AUDIO_TRACK);
        labels.add(getString(R.string.audio_api_audiotrack));
        audioApis.add(AudioApi.OPENSL);
        labels.add(getString(R.string.audio_api_opensl));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioApis.add(AudioApi.AUDIO_TRACK_LOW_LATENCY);
            labels.add(getString(R.string.audio_api_audiotrack_low_latency));
        }
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        audioApiSpinner.setAdapter(adapter);
        audioApiSpinner.setEnabled(false);
        audioApiSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                TcpService service = tcpService;
                if (!started || service == null || !audioApiSpinner.isEnabled()
                        || position < 0 || position >= audioApis.size()) return;
                AudioApi selected = audioApis.get(position);
                if (selected != service.getAudioApi()) {
                    service.setPreferredAudioApi(selected);
                    scheduleRender();
                }
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
    }

    private void registerNetworkCallback() {
        if (connectivity == null) return;
        try {
            // Track all matching networks, not just the default route: Ethernet and
            // Wi-Fi can stay active together and both may accept a stream.
            connectivity.registerNetworkCallback(new NetworkRequest.Builder().build(),
                    networkCallback);
            networkCallbackRegistered = true;
        } catch (RuntimeException e) {
            Log.w(TAG, "Network change notifications unavailable", e);
        }
    }

    private void scheduleRender() {
        mainHandler.removeCallbacks(render);
        mainHandler.post(render);
    }

    private void scheduleAddressRefresh() {
        mainHandler.removeCallbacks(refresh);
        mainHandler.postDelayed(refresh, 250);
    }

    private void renderServiceState() {
        TcpService service = tcpService;
        if (service == null) {
            connectionText.setText(started ? R.string.receiver_unavailable : R.string.receiver_starting);
            signalState.setSelected(false);
            signalState.setText(started ? R.string.signal_unavailable : R.string.signal_starting);
            transportText.setText(R.string.connect_hint);
            activeAudioOutput.setVisibility(View.GONE);
            managerSwitch.setEnabled(false);
            managerText.setClickable(false);
            return;
        }
        boolean playing = service.getPlaying();
        connectionText.setText(playing ? R.string.connected : R.string.unconnected);
        signalState.setSelected(playing);
        signalState.setText(playing ? R.string.signal_live : R.string.signal_ready);
        transportText.setText(playing ? transportLabel(service.getActiveTransportMode())
                : R.string.connect_hint);
        AudioApi active = playing ? service.getActiveAudioOutput() : null;
        activeAudioOutput.setVisibility(active == null ? View.GONE : View.VISIBLE);
        if (active != null) {
            activeAudioOutput.setText(getString(R.string.audio_output_active,
                    getString(audioApiLabel(active))));
        }
        boolean webRunning = service.getHttpRunning();
        managerSwitch.setChecked(webRunning);
        managerSwitch.setEnabled(true);
        managerText.setClickable(webRunning && !httpAddress.isEmpty());
        managerText.setText(webRunning
                ? (httpAddress.isEmpty() ? getString(R.string.web_control_starting) : httpAddress)
                : getString(R.string.musiche_closed));
        int index = Math.max(0, audioApis.indexOf(service.getAudioApi()));
        if (audioApiSpinner.getSelectedItemPosition() != index) {
            audioApiSpinner.setSelection(index, false);
        }
        int port = service.getListenPort();
        int webPort = service.getHttpPort();
        if (port != lastListenPort || webPort != lastHttpPort) {
            lastListenPort = port;
            lastHttpPort = webPort;
            refreshAddresses();
        }
    }

    private static int audioApiLabel(AudioApi api) {
        switch (api) {
            case OPENSL: return R.string.audio_api_opensl;
            case AUDIO_TRACK_LOW_LATENCY: return R.string.audio_output_low_latency_active;
            default: return R.string.audio_api_audiotrack;
        }
    }

    private int transportLabel(int mode) {
        switch (mode) {
            case 0: return R.string.transport_lan_legacy;
            case 1: return R.string.transport_adb_legacy;
            case 2: return R.string.transport_lan_v2;
            case 3: return R.string.transport_adb_v2;
            case 4: return R.string.transport_lan_lossless;
            case 5: return R.string.transport_adb_lossless;
            case 6: return R.string.transport_lan_low_bandwidth;
            case 7: return R.string.transport_adb_low_bandwidth;
            default: return R.string.transport_unknown;
        }
    }

    private void refreshAddresses() {
        if (!started || tcpService == null) return;
        int request = ++addressRequest;
        // Only one enumeration at a time. Completion reruns the latest request
        // instead of publishing stale port/address combinations to the screen.
        if (addressRefreshRunning) return;
        computeAddresses(request, lastListenPort, lastHttpPort);
    }

    private void computeAddresses(int request, int port, int webPort) {
        addressRefreshRunning = true;
        addressExecutor.execute(() -> {
            AddressDisplay display;
            try {
                display = collectAddresses(port, webPort);
            } catch (RuntimeException e) {
                Log.w(TAG, "Unable to inspect receiver addresses", e);
                display = new AddressDisplay("", "");
            }
            AddressDisplay result = display;
            mainHandler.post(() -> {
                addressRefreshRunning = false;
                if (!started || tcpService == null) return;
                if (request != addressRequest) {
                    computeAddresses(addressRequest, lastListenPort, lastHttpPort);
                    return;
                }
                addresses = result.audio;
                httpAddress = result.web;
                ipAddress.setText(addresses.isEmpty() ? getString(R.string.no_lan_address) : addresses);
                copyAddress.setEnabled(!addresses.isEmpty());
                renderServiceState();
            });
        });
    }

    private AddressDisplay collectAddresses(int port, int webPort) {
        String ipv4 = "";
        StringBuilder visible = new StringBuilder();
        Set<InetAddress> ips = getLanAddresses();
        int count = 0;
        for (InetAddress ip : ips) {
            String address = ip.getHostAddress();
            if (address == null || address.isEmpty() || ip.isAnyLocalAddress()
                    || ip.isLoopbackAddress()) continue;
            if (ip instanceof Inet6Address) {
                address = "[" + address + "]";
            } else if (ipv4.isEmpty()) {
                ipv4 = address;
            }
            if (count++ < MAX_DISPLAYED_ADDRESSES && port > 0) {
                if (visible.length() > 0) visible.append('\n');
                visible.append(address).append(':').append(port);
            }
        }
        if (ips.isEmpty()) {
            ipv4 = NetworkUtils.getIpAddress(this);
            if (ipv4 == null || "0.0.0.0".equals(ipv4)) ipv4 = "";
            if (!ipv4.isEmpty() && port > 0) visible.append(ipv4).append(':').append(port);
        }
        String webHost = ipv4.isEmpty() ? "127.0.0.1" : ipv4;
        String web = webPort > 0
                ? "http://" + webHost + (webPort == 80 ? "" : ":" + webPort) : "";
        return new AddressDisplay(visible.toString(), web);
    }

    private Set<InetAddress> getLanAddresses() {
        Set<InetAddress> result = new LinkedHashSet<>();
        if (connectivity != null) {
            try {
                for (Network network : connectivity.getAllNetworks()) {
                    NetworkCapabilities caps = connectivity.getNetworkCapabilities(network);
                    if (caps == null || !(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                            || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                            || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                                && caps.hasTransport(NetworkCapabilities.TRANSPORT_USB)))) continue;
                    LinkProperties links = connectivity.getLinkProperties(network);
                    if (links == null) continue;
                    for (LinkAddress link : links.getLinkAddresses()) {
                        InetAddress ip = link.getAddress();
                        if (!ip.isLinkLocalAddress() && !ip.isLoopbackAddress()
                                && !ip.isAnyLocalAddress()) result.add(ip);
                    }
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "Unable to query current LAN properties", e);
            }
        }
        // Older firmware and some tethered interfaces aren't described by ConnectivityManager.
        if (result.isEmpty()) result.addAll(NetworkUtils.getAllInetAddress());
        return result;
    }

    private void openWebControl() {
        if (tcpService == null || !tcpService.getHttpRunning() || httpAddress.isEmpty()) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(httpAddress)));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.no_browser, Toast.LENGTH_SHORT).show();
        }
    }

    private void copyAddresses() {
        if (addresses.isEmpty()) return;
        ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (clipboard == null) return;
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.lan_addresses), addresses));
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(this, R.string.lan_addresses_copied, Toast.LENGTH_SHORT).show();
        }
    }

    private static final class AddressDisplay {
        final String audio;
        final String web;
        AddressDisplay(String audio, String web) {
            this.audio = audio;
            this.web = web;
        }
    }
}
