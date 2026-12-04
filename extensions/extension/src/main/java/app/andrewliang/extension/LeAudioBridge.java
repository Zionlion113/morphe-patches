package app.andrewliang.extension;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.telecom.CallAudioState;
import android.telecom.Connection;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;

/**
 * Bridges LINE Bluetooth calls onto LE Audio earbuds while keeping smartwatches usable.
 *
 * <p>When both a smartwatch and Bluetooth earbuds are connected, incoming and outgoing calls
 * default to the earbuds so Wear OS keeps the headset icon on the watch screen. Smartwatches stay
 * available when switched from the watch or system call UI, or when earbuds are not connected.
 */
public final class LeAudioBridge {

    interface TelecomController {
        boolean hasActiveCall();

        boolean isWatchSelectedByUser();

        void onAudioDeviceSelected(AudioDeviceInfo device);
    }

    private static final String ACTION_SCO_UPDATED = "android.media.ACTION_SCO_AUDIO_STATE_UPDATED";
    private static final String ACTION_SCO_CHANGED = "android.media.SCO_AUDIO_STATE_CHANGED";

    private static final int TYPE_BUILTIN_EARPIECE = 1;
    private static final int TYPE_BLUETOOTH_SCO = 7;
    private static final int TYPE_BLUETOOTH_A2DP = 8;
    private static final int TYPE_HEARING_AID = 23;
    private static final int TYPE_BLE_HEADSET = 26;
    private static final int TYPE_BLE_SPEAKER = 27;

    private static final long WATCH_CACHE_TTL_MS = 10_000L;

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<ScoReceiverEntry> SCO_RECEIVERS = new CopyOnWriteArrayList<>();

    private static volatile TelecomController telecomController;
    private static volatile boolean leBridgeActive;
    private static volatile AudioDeviceInfo mappedScoDevice;
    private static volatile Set<String> cachedWatchNames = Collections.emptySet();
    private static volatile Set<String> cachedWatchAddresses = Collections.emptySet();
    private static volatile long lastWatchScanMs;

    private LeAudioBridge() {}

    static void setTelecomController(TelecomController controller) {
        telecomController = controller;
    }

    private static final class ScoReceiverEntry {
        final WeakReference<Context> contextRef;
        final WeakReference<BroadcastReceiver> receiverRef;
        final Handler handler;

        ScoReceiverEntry(Context context, BroadcastReceiver receiver, Handler handler) {
            this.contextRef = new WeakReference<>(context != null ? context.getApplicationContext() : null);
            this.receiverRef = new WeakReference<>(receiver);
            this.handler = handler != null ? handler : MAIN_HANDLER;
        }
    }

    static boolean isWatchName(String rawName) {
        if (rawName == null || rawName.isEmpty()) return false;
        String lower = rawName.toLowerCase(Locale.ROOT);
        return lower.contains("watch")
                || lower.contains("wear os")
                || lower.contains("gear s")
                || lower.contains("手錶")
                || lower.contains("手表");
    }

    static boolean isWatchEndpointName(String rawName) {
        if (rawName == null || rawName.isEmpty()) return false;
        if (isWatchName(rawName)) return true;
        refreshBondedWatchCacheIfNeeded();
        return cachedWatchNames.contains(rawName.toLowerCase(Locale.ROOT));
    }

    static boolean isWatchBluetoothDevice(BluetoothDevice device) {
        if (device == null) return false;
        try {
            BluetoothClass btClass = device.getBluetoothClass();
            if (btClass != null
                    && (btClass.getDeviceClass() == BluetoothClass.Device.WEARABLE_WRIST_WATCH
                    || btClass.getMajorDeviceClass() == BluetoothClass.Device.Major.WEARABLE)) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (isWatchName(device.getName())) return true;
            if (Build.VERSION.SDK_INT >= 30 && isWatchName(device.getAlias())) return true;
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void refreshBondedWatchCacheIfNeeded() {
        long now = SystemClock.uptimeMillis();
        if (now - lastWatchScanMs < WATCH_CACHE_TTL_MS) {
            return;
        }
        lastWatchScanMs = now;
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) return;
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded == null || bonded.isEmpty()) return;
            Set<String> names = new HashSet<>();
            Set<String> addresses = new HashSet<>();
            for (BluetoothDevice dev : bonded) {
                if (isWatchBluetoothDevice(dev)) {
                    try {
                        String addr = dev.getAddress();
                        if (addr != null && !addr.isEmpty()) {
                            addresses.add(addr.toUpperCase(Locale.ROOT));
                        }
                        String name = dev.getName();
                        if (name != null && !name.isEmpty()) {
                            names.add(name.toLowerCase(Locale.ROOT));
                        }
                        if (Build.VERSION.SDK_INT >= 30) {
                            String alias = dev.getAlias();
                            if (alias != null && !alias.isEmpty()) {
                                names.add(alias.toLowerCase(Locale.ROOT));
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            cachedWatchNames = names;
            cachedWatchAddresses = addresses;
        } catch (Throwable ignored) {
        }
    }

    private static String safeAudioDeviceAddress(AudioDeviceInfo info) {
        if (info == null || Build.VERSION.SDK_INT < 28) return "";
        try {
            String addr = info.getAddress();
            return addr != null ? addr.trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String safeAudioDeviceName(AudioDeviceInfo info) {
        if (info == null) return "";
        try {
            CharSequence prod = info.getProductName();
            return prod != null ? prod.toString().trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String deviceIdentityKey(AudioDeviceInfo info) {
        String addr = safeAudioDeviceAddress(info);
        if (!addr.isEmpty()) {
            return "addr:" + addr.toUpperCase(Locale.ROOT);
        }
        String name = safeAudioDeviceName(info);
        if (!name.isEmpty()) {
            return "name:" + name.toLowerCase(Locale.ROOT);
        }
        return "";
    }

    static boolean samePhysicalAudioDevice(AudioDeviceInfo a, AudioDeviceInfo b) {
        if (a == null || b == null) return false;
        String addrA = safeAudioDeviceAddress(a);
        String addrB = safeAudioDeviceAddress(b);
        if (!addrA.isEmpty() && !addrB.isEmpty()) {
            return addrA.equalsIgnoreCase(addrB);
        }
        String nameA = safeAudioDeviceName(a);
        String nameB = safeAudioDeviceName(b);
        return !nameA.isEmpty() && nameA.equalsIgnoreCase(nameB);
    }

    static boolean matchesBluetoothAndAudioDevice(BluetoothDevice bt, AudioDeviceInfo audio) {
        if (bt == null || audio == null) return false;
        try {
            String btAddr = bt.getAddress();
            String audioAddr = safeAudioDeviceAddress(audio);
            if (btAddr != null && !btAddr.isEmpty() && !audioAddr.isEmpty()) {
                if (btAddr.equalsIgnoreCase(audioAddr)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        String audioName = safeAudioDeviceName(audio);
        if (audioName.isEmpty()) return false;
        try {
            String name = bt.getName();
            if (name != null && name.equalsIgnoreCase(audioName)) {
                return true;
            }
            if (Build.VERSION.SDK_INT >= 30) {
                String alias = bt.getAlias();
                if (alias != null && alias.equalsIgnoreCase(audioName)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    static boolean isWatchAudioDevice(AudioDeviceInfo info) {
        if (info == null) return false;
        int type = info.getType();
        if (type != TYPE_BLUETOOTH_SCO
                && type != TYPE_BLE_HEADSET
                && type != TYPE_BLE_SPEAKER
                && type != TYPE_BLUETOOTH_A2DP) {
            return false;
        }
        String name = safeAudioDeviceName(info);
        if (isWatchName(name)) {
            return true;
        }
        refreshBondedWatchCacheIfNeeded();
        String addr = safeAudioDeviceAddress(info);
        if (!addr.isEmpty() && cachedWatchAddresses.contains(addr.toUpperCase(Locale.ROOT))) {
            return true;
        }
        return !name.isEmpty() && cachedWatchNames.contains(name.toLowerCase(Locale.ROOT));
    }

    private static List<BluetoothDevice> findBondedDevicesForConnectedLeAudio(AudioManager am) {
        if (am == null || Build.VERSION.SDK_INT < 31) return Collections.emptyList();
        ArrayList<AudioDeviceInfo> leDevices = new ArrayList<>();
        try {
            List<AudioDeviceInfo> commDevices = am.getAvailableCommunicationDevices();
            for (AudioDeviceInfo info : commDevices) {
                if (info != null && !isWatchAudioDevice(info) && isLeAudioType(info.getType())) {
                    leDevices.add(info);
                }
            }
        } catch (Throwable ignored) {
        }
        if (leDevices.isEmpty()) {
            try {
                AudioDeviceInfo[] outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
                for (AudioDeviceInfo info : outputs) {
                    if (info != null && !isWatchAudioDevice(info) && isLeAudioType(info.getType())) {
                        leDevices.add(info);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (leDevices.isEmpty()) return Collections.emptyList();

        ArrayList<BluetoothDevice> matched = new ArrayList<>();
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) return Collections.emptyList();
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded == null || bonded.isEmpty()) return Collections.emptyList();
            for (AudioDeviceInfo leInfo : leDevices) {
                for (BluetoothDevice dev : bonded) {
                    if (dev == null || isWatchBluetoothDevice(dev)) continue;
                    if (matchesBluetoothAndAudioDevice(dev, leInfo) && !matched.contains(dev)) {
                        matched.add(dev);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return matched;
    }

    public static List<BluetoothDevice> getConnectedDevices(BluetoothHeadset headset) {
        if (headset == null) return new ArrayList<>();
        List<BluetoothDevice> raw = headset.getConnectedDevices();
        if (!LineSettings.fixLeAudioCalls()) {
            return raw != null ? raw : new ArrayList<>();
        }
        ArrayList<BluetoothDevice> nonWatch = new ArrayList<>();
        ArrayList<BluetoothDevice> watches = new ArrayList<>();
        AudioManager am = systemAudioManager();
        for (BluetoothDevice leBt : findBondedDevicesForConnectedLeAudio(am)) {
            if (!nonWatch.contains(leBt)) {
                nonWatch.add(leBt);
            }
        }
        if (raw != null) {
            for (BluetoothDevice device : raw) {
                if (device == null) continue;
                if (isWatchBluetoothDevice(device)) {
                    if (!watches.contains(device)) {
                        watches.add(device);
                    }
                } else if (!nonWatch.contains(device)) {
                    nonWatch.add(device);
                }
            }
        }
        ArrayList<BluetoothDevice> ordered = new ArrayList<>(nonWatch.size() + watches.size());
        ordered.addAll(nonWatch);
        ordered.addAll(watches);
        return ordered;
    }

    public static int getConnectionState(BluetoothHeadset headset, BluetoothDevice device) {
        if (headset == null || device == null) return BluetoothProfile.STATE_DISCONNECTED;
        int state = headset.getConnectionState(device);
        if (state == BluetoothProfile.STATE_CONNECTED || !LineSettings.fixLeAudioCalls()) {
            return state;
        }
        if (Build.VERSION.SDK_INT >= 31 && !isWatchBluetoothDevice(device)) {
            AudioManager am = systemAudioManager();
            if (am != null && isBluetoothDeviceConnectedViaLeAudio(am, device)) {
                return BluetoothProfile.STATE_CONNECTED;
            }
        }
        return state;
    }

    public static boolean isAudioConnected(BluetoothHeadset headset, BluetoothDevice device) {
        if (headset == null || device == null) return false;
        if (headset.isAudioConnected(device)) {
            return true;
        }
        if (LineSettings.fixLeAudioCalls() && Build.VERSION.SDK_INT >= 31 && !isWatchBluetoothDevice(device)) {
            AudioManager am = systemAudioManager();
            if (am != null) {
                AudioDeviceInfo current = Api31.getCommDeviceRaw(am);
                if (current != null && isLeAudioType(current.getType())
                        && matchesBluetoothAndAudioDevice(device, current)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isBluetoothDeviceConnectedViaLeAudio(AudioManager am, BluetoothDevice device) {
        try {
            List<AudioDeviceInfo> commDevices = am.getAvailableCommunicationDevices();
            for (AudioDeviceInfo info : commDevices) {
                if (info != null && isLeAudioType(info.getType()) && matchesBluetoothAndAudioDevice(device, info)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            AudioDeviceInfo[] outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            for (AudioDeviceInfo info : outputs) {
                if (info != null && isLeAudioType(info.getType()) && matchesBluetoothAndAudioDevice(device, info)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static Collection<BluetoothDevice> getSupportedBluetoothDevices(CallAudioState state) {
        if (state == null) return new ArrayList<>();
        Collection<BluetoothDevice> raw = state.getSupportedBluetoothDevices();
        if (raw == null || raw.size() <= 1 || !LineSettings.fixLeAudioCalls()) {
            return raw != null ? raw : new ArrayList<>();
        }
        ArrayList<BluetoothDevice> nonWatch = new ArrayList<>(raw.size());
        ArrayList<BluetoothDevice> watches = new ArrayList<>();
        for (BluetoothDevice device : raw) {
            if (device == null) continue;
            if (isWatchBluetoothDevice(device)) {
                watches.add(device);
            } else {
                nonWatch.add(device);
            }
        }
        if (watches.isEmpty() || nonWatch.isEmpty()) {
            return raw;
        }
        ArrayList<BluetoothDevice> ordered = new ArrayList<>(nonWatch.size() + watches.size());
        ordered.addAll(nonWatch);
        ordered.addAll(watches);
        return ordered;
    }

    public static void requestBluetoothAudio(Connection conn, BluetoothDevice device) {
        if (conn == null) return;
        if (!LineSettings.fixLeAudioCalls() || device == null || !isWatchBluetoothDevice(device)) {
            conn.requestBluetoothAudio(device);
            return;
        }
        try {
            CallAudioState audioState = conn.getCallAudioState();
            if (audioState != null) {
                BluetoothDevice activeBt = audioState.getActiveBluetoothDevice();
                if (activeBt != null && isWatchBluetoothDevice(activeBt)) {
                    conn.requestBluetoothAudio(device);
                    return;
                }
                Collection<BluetoothDevice> supported = audioState.getSupportedBluetoothDevices();
                if (supported != null) {
                    for (BluetoothDevice candidate : supported) {
                        if (candidate != null && !isWatchBluetoothDevice(candidate)) {
                            conn.requestBluetoothAudio(candidate);
                            return;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        if (Build.VERSION.SDK_INT >= 31) {
            AudioManager am = systemAudioManager();
            if (am != null && Api31.findNonWatchLeAudioDevice(am) != null) {
                conn.setAudioRoute(CallAudioState.ROUTE_BLUETOOTH);
                return;
            }
        }
        conn.requestBluetoothAudio(device);
    }

    public static AudioDeviceInfo[] getDevices(AudioManager am, int flags) {
        if (am == null) return new AudioDeviceInfo[0];
        AudioDeviceInfo[] raw = am.getDevices(flags);
        if (raw == null || raw.length == 0 || !LineSettings.fixLeAudioCalls()) {
            return raw;
        }
        Set<String> nonWatchLeSinkKeys = new HashSet<>();
        Set<String> nonWatchLeSourceKeys = new HashSet<>();
        boolean hasWatch = false;
        for (AudioDeviceInfo info : raw) {
            if (info == null) continue;
            if (isWatchAudioDevice(info)) {
                hasWatch = true;
                continue;
            }
            if (Build.VERSION.SDK_INT >= 31 && isLeAudioType(info.getType())) {
                String key = deviceIdentityKey(info);
                if (!key.isEmpty()) {
                    if (info.isSink()) nonWatchLeSinkKeys.add(key);
                    if (info.isSource()) nonWatchLeSourceKeys.add(key);
                }
            }
        }
        if (!hasWatch && nonWatchLeSinkKeys.isEmpty() && nonWatchLeSourceKeys.isEmpty()) {
            return raw;
        }
        ArrayList<AudioDeviceInfo> nonWatch = new ArrayList<>(raw.length);
        ArrayList<AudioDeviceInfo> watches = new ArrayList<>();
        for (AudioDeviceInfo info : raw) {
            if (info == null) continue;
            if (isWatchAudioDevice(info)) {
                watches.add(info);
                continue;
            }
            if (Build.VERSION.SDK_INT >= 31 && info.getType() == TYPE_BLUETOOTH_SCO) {
                String key = deviceIdentityKey(info);
                if (!key.isEmpty()) {
                    boolean dupSink = info.isSink() && nonWatchLeSinkKeys.contains(key);
                    boolean dupSource = info.isSource() && nonWatchLeSourceKeys.contains(key);
                    if (dupSink || dupSource) {
                        continue;
                    }
                }
            }
            nonWatch.add(info);
        }
        ArrayList<AudioDeviceInfo> ordered = new ArrayList<>(nonWatch.size() + watches.size());
        ordered.addAll(nonWatch);
        ordered.addAll(watches);
        return ordered.toArray(new AudioDeviceInfo[0]);
    }

    public static List<AudioDeviceInfo> getAvailableCommunicationDevices(AudioManager am) {
        if (am == null || Build.VERSION.SDK_INT < 31) {
            return new ArrayList<>();
        }
        return Api31.getAvailableCommDevicesOrdered(am);
    }

    public static int getProfileConnectionState(BluetoothAdapter adapter, int profile) {
        if (adapter == null) return BluetoothProfile.STATE_DISCONNECTED;
        int raw = adapter.getProfileConnectionState(profile);
        if (raw == BluetoothProfile.STATE_CONNECTED) {
            return raw;
        }
        if (profile == BluetoothProfile.HEADSET && LineSettings.fixLeAudioCalls() && Build.VERSION.SDK_INT >= 31) {
            AudioManager am = systemAudioManager();
            if (am != null && hasAnyLeAudioHeadset(am)) {
                return BluetoothProfile.STATE_CONNECTED;
            }
        }
        return raw;
    }

    public static Intent registerReceiver(Context context, BroadcastReceiver receiver, IntentFilter filter) {
        Intent sticky = context.registerReceiver(receiver, filter);
        trackIfScoReceiver(context, receiver, filter, null);
        return sticky;
    }

    public static Intent registerReceiver(Context context, BroadcastReceiver receiver, IntentFilter filter, int flags) {
        Intent sticky = Build.VERSION.SDK_INT >= 26
                ? context.registerReceiver(receiver, filter, flags)
                : context.registerReceiver(receiver, filter);
        trackIfScoReceiver(context, receiver, filter, null);
        return sticky;
    }

    public static Intent registerReceiver(
            Context context,
            BroadcastReceiver receiver,
            IntentFilter filter,
            String broadcastPermission,
            Handler scheduler
    ) {
        Intent sticky = context.registerReceiver(receiver, filter, broadcastPermission, scheduler);
        trackIfScoReceiver(context, receiver, filter, scheduler);
        return sticky;
    }

    public static Intent registerReceiver(
            Context context,
            BroadcastReceiver receiver,
            IntentFilter filter,
            String broadcastPermission,
            Handler scheduler,
            int flags
    ) {
        Intent sticky = Build.VERSION.SDK_INT >= 26
                ? context.registerReceiver(receiver, filter, broadcastPermission, scheduler, flags)
                : context.registerReceiver(receiver, filter, broadcastPermission, scheduler);
        trackIfScoReceiver(context, receiver, filter, scheduler);
        return sticky;
    }

    public static void unregisterReceiver(Context context, BroadcastReceiver receiver) {
        if (receiver != null) {
            for (ScoReceiverEntry entry : SCO_RECEIVERS) {
                BroadcastReceiver r = entry.receiverRef.get();
                if (r == null || r == receiver) {
                    SCO_RECEIVERS.remove(entry);
                }
            }
        }
        context.unregisterReceiver(receiver);
    }

    private static void trackIfScoReceiver(
            Context context,
            BroadcastReceiver receiver,
            IntentFilter filter,
            Handler scheduler
    ) {
        if (context == null || receiver == null || filter == null) return;
        if (!filter.hasAction(ACTION_SCO_UPDATED) && !filter.hasAction(ACTION_SCO_CHANGED)) {
            return;
        }
        for (ScoReceiverEntry entry : SCO_RECEIVERS) {
            if (entry.receiverRef.get() == receiver) {
                return;
            }
        }
        ScoReceiverEntry added = new ScoReceiverEntry(context, receiver, scheduler);
        SCO_RECEIVERS.add(added);
        if (leBridgeActive && LineSettings.fixLeAudioCalls()) {
            deliverToEntry(
                    added,
                    AudioManager.SCO_AUDIO_STATE_CONNECTED,
                    AudioManager.SCO_AUDIO_STATE_CONNECTED
            );
        }
    }

    public static void startBluetoothSco(AudioManager am) {
        if (am == null) return;
        if (!LineSettings.fixLeAudioCalls() || Build.VERSION.SDK_INT < 31) {
            am.startBluetoothSco();
            return;
        }

        AudioDeviceInfo leDevice = Api31.findNonWatchLeAudioDevice(am);
        if (leDevice != null || hasNonWatchLeAudioOutput(am)) {
            leBridgeActive = true;
            mappedScoDevice = null;
            try {
                if (am.isSpeakerphoneOn()) {
                    am.setSpeakerphoneOn(false);
                }
            } catch (Throwable ignored) {
            }
            if (leDevice != null) {
                Api31.selectDeviceIfNeeded(am, leDevice);
            }
            notifyScoTransitionConnected();
            return;
        }

        AudioDeviceInfo classicHeadset = Api31.findNonWatchClassicHeadset(am);
        if (classicHeadset != null) {
            try {
                if (am.isSpeakerphoneOn()) {
                    am.setSpeakerphoneOn(false);
                }
            } catch (Throwable ignored) {
            }
            Api31.selectDeviceIfNeeded(am, classicHeadset);
            am.startBluetoothSco();
            return;
        }

        // Only a smartwatch (or no headset) is connected: leave stock SCO behavior intact so the
        // watch remains usable when earbuds are not worn.
        am.startBluetoothSco();
    }

    public static void stopBluetoothSco(AudioManager am) {
        if (am == null) return;
        if (!LineSettings.fixLeAudioCalls() || Build.VERSION.SDK_INT < 31) {
            leBridgeActive = false;
            mappedScoDevice = null;
            am.stopBluetoothSco();
            return;
        }

        boolean wasBridge = leBridgeActive;
        leBridgeActive = false;
        mappedScoDevice = null;
        am.stopBluetoothSco();

        if (wasBridge) {
            int mode = am.getMode();
            if (mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_IN_CALL) {
                if (!am.isSpeakerphoneOn()) {
                    Api31.routeToEarpieceIfLeActive(am);
                }
            } else {
                Api31.clearIfLeAudioActive(am);
            }
            notifyScoDisconnected();
        }
    }

    public static void setBluetoothScoOn(AudioManager am, boolean on) {
        if (am == null) return;
        if (!LineSettings.fixLeAudioCalls() || Build.VERSION.SDK_INT < 31) {
            am.setBluetoothScoOn(on);
            return;
        }

        if (on) {
            AudioDeviceInfo leDevice = Api31.findNonWatchLeAudioDevice(am);
            if (leDevice != null || hasNonWatchLeAudioOutput(am)) {
                leBridgeActive = true;
                if (leDevice != null) {
                    Api31.selectDeviceIfNeeded(am, leDevice);
                }
                return;
            }
            AudioDeviceInfo classicHeadset = Api31.findNonWatchClassicHeadset(am);
            if (classicHeadset != null) {
                Api31.selectDeviceIfNeeded(am, classicHeadset);
            }
            am.setBluetoothScoOn(true);
        } else {
            leBridgeActive = false;
            mappedScoDevice = null;
            am.setBluetoothScoOn(false);
        }
    }

    public static boolean isBluetoothScoOn(AudioManager am) {
        if (am == null) return false;
        if (LineSettings.fixLeAudioCalls() && Build.VERSION.SDK_INT >= 31) {
            if (leBridgeActive && hasAnyLeAudioHeadset(am)) {
                return true;
            }
            if (Api31.isAnyLeAudioCommActive(am)) {
                return true;
            }
            leBridgeActive = false;
            mappedScoDevice = null;
        }
        return am.isBluetoothScoOn();
    }

    public static boolean setCommunicationDevice(AudioManager am, AudioDeviceInfo device) {
        if (am == null || Build.VERSION.SDK_INT < 31) return false;
        if (!LineSettings.fixLeAudioCalls() || device == null) {
            return Api31.setCommDeviceRaw(am, device);
        }

        TelecomController telecom = telecomController;
        boolean watchChosenByUser = telecom != null && telecom.isWatchSelectedByUser();

        AudioDeviceInfo target = device;
        AudioDeviceInfo reportedScoDevice = null;

        if (isWatchAudioDevice(device)) {
            if (!watchChosenByUser) {
                AudioDeviceInfo nonWatchBt = Api31.findPreferredNonWatchBluetoothDevice(am);
                if (nonWatchBt != null) {
                    target = nonWatchBt;
                }
            }
        } else if (device.getType() == TYPE_BLUETOOTH_SCO) {
            // Bridge SCO to LE Audio only when both entries belong to the same dual-mode headset.
            AudioDeviceInfo matchingLe = Api31.findMatchingLeAudioDevice(am, device);
            if (matchingLe != null) {
                target = matchingLe;
                reportedScoDevice = device;
            }
        }

        int targetType = target.getType();
        leBridgeActive = isLeAudioType(targetType);
        mappedScoDevice = leBridgeActive ? reportedScoDevice : null;

        if (telecom != null && telecom.hasActiveCall()) {
            // Telecom owns the hardware route during addCall sessions, so let CallControl switch it
            // and report success so Andromeda keeps its UI icon in sync.
            telecom.onAudioDeviceSelected(target);
            if (reportedScoDevice != null) {
                Api31.notifyWrappedListeners(reportedScoDevice);
            }
            return true;
        }

        if (targetType == TYPE_BLUETOOTH_SCO
                || isLeAudioType(targetType)
                || targetType == TYPE_HEARING_AID) {
            try {
                if (am.isSpeakerphoneOn()) {
                    am.setSpeakerphoneOn(false);
                }
            } catch (Throwable ignored) {
            }
            boolean ok = Api31.selectDeviceIfNeeded(am, target);
            if (ok && reportedScoDevice != null) {
                Api31.notifyWrappedListeners(reportedScoDevice);
            }
            return ok;
        }

        return Api31.setCommDeviceRaw(am, target);
    }

    public static AudioDeviceInfo getCommunicationDevice(AudioManager am) {
        if (am == null || Build.VERSION.SDK_INT < 31) return null;
        AudioDeviceInfo actual = Api31.getCommDeviceRaw(am);
        if (LineSettings.fixLeAudioCalls() && leBridgeActive && actual != null && isLeAudioType(actual.getType())) {
            AudioDeviceInfo sco = mappedScoDevice;
            if (sco != null) {
                return sco;
            }
        }
        return actual;
    }

    public static void clearCommunicationDevice(AudioManager am) {
        if (am == null || Build.VERSION.SDK_INT < 31) return;
        leBridgeActive = false;
        mappedScoDevice = null;
        TelecomController telecom = telecomController;
        if (telecom != null && telecom.hasActiveCall()) {
            return;
        }
        Api31.clearCommDeviceRaw(am);
    }

    public static void addOnCommunicationDeviceChangedListener(
            AudioManager am,
            Executor executor,
            AudioManager.OnCommunicationDeviceChangedListener listener
    ) {
        if (am == null || Build.VERSION.SDK_INT < 31 || listener == null) return;
        Api31.addCommListener(am, executor, listener);
    }

    public static void removeOnCommunicationDeviceChangedListener(
            AudioManager am,
            AudioManager.OnCommunicationDeviceChangedListener listener
    ) {
        if (am == null || Build.VERSION.SDK_INT < 31 || listener == null) return;
        Api31.removeCommListener(am, listener);
    }

    public static void setSpeakerphoneOn(AudioManager am, boolean on) {
        if (am == null) return;
        if (LineSettings.fixLeAudioCalls() && Build.VERSION.SDK_INT >= 31) {
            TelecomController telecom = telecomController;
            boolean telecomActive = telecom != null && telecom.hasActiveCall();
            if (on) {
                leBridgeActive = false;
                mappedScoDevice = null;
                if (!telecomActive) {
                    Api31.clearIfLeAudioActive(am);
                }
            } else if (leBridgeActive && !am.isSpeakerphoneOn()) {
                return;
            }
        }
        am.setSpeakerphoneOn(on);
    }

    public static void setMode(AudioManager am, int mode) {
        if (am == null) return;
        if (mode == AudioManager.MODE_NORMAL && leBridgeActive) {
            leBridgeActive = false;
            mappedScoDevice = null;
            TelecomController telecom = telecomController;
            if (Build.VERSION.SDK_INT >= 31 && (telecom == null || !telecom.hasActiveCall())) {
                Api31.clearIfLeAudioActive(am);
            }
        }
        am.setMode(mode);
    }

    static boolean isLeAudioType(int type) {
        return type == TYPE_BLE_HEADSET || type == TYPE_BLE_SPEAKER;
    }

    private static AudioManager systemAudioManager() {
        Context context = LineSettings.application();
        if (context == null) return null;
        try {
            return (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean hasNonWatchLeAudioOutput(AudioManager am) {
        try {
            AudioDeviceInfo[] outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            for (AudioDeviceInfo info : outputs) {
                if (info != null && !isWatchAudioDevice(info) && isLeAudioType(info.getType())) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean hasAnyLeAudioHeadset(AudioManager am) {
        if (Build.VERSION.SDK_INT >= 31 && Api31.findAnyLeAudioDevice(am) != null) {
            return true;
        }
        try {
            AudioDeviceInfo[] outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            for (AudioDeviceInfo info : outputs) {
                if (info != null && isLeAudioType(info.getType())) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void notifyScoTransitionConnected() {
        for (Iterator<ScoReceiverEntry> it = SCO_RECEIVERS.iterator(); it.hasNext(); ) {
            ScoReceiverEntry entry = it.next();
            if (entry.receiverRef.get() == null) {
                SCO_RECEIVERS.remove(entry);
                continue;
            }
            deliverToEntry(
                    entry,
                    AudioManager.SCO_AUDIO_STATE_CONNECTING,
                    AudioManager.SCO_AUDIO_STATE_DISCONNECTED
            );
            entry.handler.postDelayed(() -> {
                if (leBridgeActive) {
                    deliverToEntry(
                            entry,
                            AudioManager.SCO_AUDIO_STATE_CONNECTED,
                            AudioManager.SCO_AUDIO_STATE_CONNECTING
                    );
                }
            }, 25L);
        }
    }

    private static void notifyScoDisconnected() {
        for (ScoReceiverEntry entry : SCO_RECEIVERS) {
            deliverToEntry(
                    entry,
                    AudioManager.SCO_AUDIO_STATE_DISCONNECTED,
                    AudioManager.SCO_AUDIO_STATE_CONNECTED
            );
        }
    }

    private static void deliverToEntry(ScoReceiverEntry entry, int state, int previousState) {
        entry.handler.post(() -> {
            BroadcastReceiver receiver = entry.receiverRef.get();
            Context context = entry.contextRef.get();
            if (context == null) context = LineSettings.application();
            if (receiver == null || context == null) return;
            try {
                Intent updated = new Intent(ACTION_SCO_UPDATED);
                updated.putExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, state);
                updated.putExtra(AudioManager.EXTRA_SCO_AUDIO_PREVIOUS_STATE, previousState);
                receiver.onReceive(context, updated);
            } catch (Throwable ignored) {
            }
        });
    }

    private static final class Api31 {

        private static final class ListenerEntry {
            final Executor executor;
            final AudioManager.OnCommunicationDeviceChangedListener original;
            final AudioManager.OnCommunicationDeviceChangedListener wrapper;

            ListenerEntry(
                    Executor executor,
                    AudioManager.OnCommunicationDeviceChangedListener original,
                    AudioManager.OnCommunicationDeviceChangedListener wrapper
            ) {
                this.executor = executor;
                this.original = original;
                this.wrapper = wrapper;
            }
        }

        private static final Map<AudioManager.OnCommunicationDeviceChangedListener, ListenerEntry> LISTENERS =
                new ConcurrentHashMap<>();

        static List<AudioDeviceInfo> getAvailableCommDevicesOrdered(AudioManager am) {
            List<AudioDeviceInfo> raw = am.getAvailableCommunicationDevices();
            if (raw == null || raw.isEmpty() || !LineSettings.fixLeAudioCalls()) {
                return raw != null ? raw : new ArrayList<>();
            }
            Set<String> nonWatchLeKeys = new HashSet<>();
            boolean hasWatch = false;
            for (AudioDeviceInfo info : raw) {
                if (info == null) continue;
                if (isWatchAudioDevice(info)) {
                    hasWatch = true;
                    continue;
                }
                if (isLeAudioType(info.getType())) {
                    String key = deviceIdentityKey(info);
                    if (!key.isEmpty()) {
                        nonWatchLeKeys.add(key);
                    }
                }
            }
            if (!hasWatch && nonWatchLeKeys.isEmpty()) {
                return raw;
            }
            ArrayList<AudioDeviceInfo> watches = new ArrayList<>();
            ArrayList<AudioDeviceInfo> nonWatchOther = new ArrayList<>(raw.size());
            ArrayList<AudioDeviceInfo> nonWatchLe = new ArrayList<>();
            for (AudioDeviceInfo info : raw) {
                if (info == null) continue;
                if (isWatchAudioDevice(info)) {
                    watches.add(info);
                    continue;
                }
                int type = info.getType();
                if (type == TYPE_BLUETOOTH_SCO) {
                    String key = deviceIdentityKey(info);
                    if (!key.isEmpty() && nonWatchLeKeys.contains(key)) {
                        continue;
                    }
                }
                if (isLeAudioType(type)) {
                    nonWatchLe.add(info);
                } else {
                    nonWatchOther.add(info);
                }
            }
            // Andromeda scans available communication devices from list.size() - 1 down to 0, so put
            // watches first and non-watch headsets at the end.
            ArrayList<AudioDeviceInfo> ordered = new ArrayList<>(
                    watches.size() + nonWatchOther.size() + nonWatchLe.size()
            );
            ordered.addAll(watches);
            ordered.addAll(nonWatchOther);
            ordered.addAll(nonWatchLe);
            return ordered;
        }

        static boolean isAnyLeAudioCommActive(AudioManager am) {
            try {
                AudioDeviceInfo current = am.getCommunicationDevice();
                return current != null && isLeAudioType(current.getType());
            } catch (Throwable ignored) {
                return false;
            }
        }

        static void addCommListener(
                AudioManager am,
                Executor executor,
                AudioManager.OnCommunicationDeviceChangedListener listener
        ) {
            ListenerEntry existing = LISTENERS.get(listener);
            if (existing != null) {
                return;
            }
            AudioManager.OnCommunicationDeviceChangedListener wrapper = device -> {
                if (LineSettings.fixLeAudioCalls() && device != null) {
                    if (!isLeAudioType(device.getType())) {
                        leBridgeActive = false;
                        mappedScoDevice = null;
                    } else if (leBridgeActive) {
                        AudioDeviceInfo sco = mappedScoDevice;
                        if (sco != null) {
                            listener.onCommunicationDeviceChanged(sco);
                            return;
                        }
                    }
                }
                listener.onCommunicationDeviceChanged(device);
            };
            ListenerEntry entry = new ListenerEntry(executor, listener, wrapper);
            LISTENERS.put(listener, entry);
            am.addOnCommunicationDeviceChangedListener(executor, wrapper);
        }

        static void removeCommListener(
                AudioManager am,
                AudioManager.OnCommunicationDeviceChangedListener listener
        ) {
            ListenerEntry removed = LISTENERS.remove(listener);
            if (removed != null) {
                am.removeOnCommunicationDeviceChangedListener(removed.wrapper);
            } else {
                am.removeOnCommunicationDeviceChangedListener(listener);
            }
        }

        static void notifyWrappedListeners(AudioDeviceInfo device) {
            for (ListenerEntry entry : LISTENERS.values()) {
                try {
                    entry.executor.execute(() -> entry.original.onCommunicationDeviceChanged(device));
                } catch (Throwable ignored) {
                }
            }
        }

        static AudioDeviceInfo findPreferredNonWatchBluetoothDevice(AudioManager am) {
            AudioDeviceInfo le = findNonWatchLeAudioDevice(am);
            if (le != null) {
                return le;
            }
            return findNonWatchClassicHeadset(am);
        }

        static AudioDeviceInfo findNonWatchLeAudioDevice(AudioManager am) {
            try {
                List<AudioDeviceInfo> devices = am.getAvailableCommunicationDevices();
                AudioDeviceInfo speaker = null;
                for (AudioDeviceInfo info : devices) {
                    if (info == null || isWatchAudioDevice(info)) continue;
                    int type = info.getType();
                    if (type == TYPE_BLE_HEADSET) {
                        return info;
                    }
                    if (type == TYPE_BLE_SPEAKER && speaker == null) {
                        speaker = info;
                    }
                }
                return speaker;
            } catch (Throwable ignored) {
                return null;
            }
        }

        static AudioDeviceInfo findAnyLeAudioDevice(AudioManager am) {
            AudioDeviceInfo nonWatch = findNonWatchLeAudioDevice(am);
            if (nonWatch != null) return nonWatch;
            try {
                List<AudioDeviceInfo> devices = am.getAvailableCommunicationDevices();
                for (AudioDeviceInfo info : devices) {
                    if (info != null && isLeAudioType(info.getType())) {
                        return info;
                    }
                }
            } catch (Throwable ignored) {
            }
            return null;
        }

        static AudioDeviceInfo findMatchingLeAudioDevice(AudioManager am, AudioDeviceInfo target) {
            try {
                List<AudioDeviceInfo> devices = am.getAvailableCommunicationDevices();
                for (AudioDeviceInfo info : devices) {
                    if (info == null || isWatchAudioDevice(info)) continue;
                    if (isLeAudioType(info.getType()) && samePhysicalAudioDevice(info, target)) {
                        return info;
                    }
                }
            } catch (Throwable ignored) {
            }
            return null;
        }

        static AudioDeviceInfo findNonWatchClassicHeadset(AudioManager am) {
            try {
                List<AudioDeviceInfo> devices = am.getAvailableCommunicationDevices();
                for (AudioDeviceInfo info : devices) {
                    if (info == null || isWatchAudioDevice(info)) continue;
                    int type = info.getType();
                    if (type == TYPE_BLUETOOTH_SCO || type == TYPE_HEARING_AID) {
                        return info;
                    }
                }
            } catch (Throwable ignored) {
            }
            return null;
        }

        static boolean selectDeviceIfNeeded(AudioManager am, AudioDeviceInfo target) {
            try {
                AudioDeviceInfo current = am.getCommunicationDevice();
                if (current != null && current.getId() == target.getId()) {
                    return true;
                }
                return am.setCommunicationDevice(target);
            } catch (Throwable ignored) {
                return false;
            }
        }

        static void routeToEarpieceIfLeActive(AudioManager am) {
            try {
                AudioDeviceInfo current = am.getCommunicationDevice();
                if (current != null && !isLeAudioType(current.getType())) {
                    return;
                }
                List<AudioDeviceInfo> devices = am.getAvailableCommunicationDevices();
                for (AudioDeviceInfo info : devices) {
                    if (info != null && info.getType() == TYPE_BUILTIN_EARPIECE) {
                        am.setCommunicationDevice(info);
                        return;
                    }
                }
                am.clearCommunicationDevice();
            } catch (Throwable ignored) {
            }
        }

        static void clearIfLeAudioActive(AudioManager am) {
            try {
                AudioDeviceInfo current = am.getCommunicationDevice();
                if (current == null || isLeAudioType(current.getType())) {
                    am.clearCommunicationDevice();
                }
            } catch (Throwable ignored) {
            }
        }

        static AudioDeviceInfo getCommDeviceRaw(AudioManager am) {
            try {
                return am.getCommunicationDevice();
            } catch (Throwable ignored) {
                return null;
            }
        }

        static boolean setCommDeviceRaw(AudioManager am, AudioDeviceInfo device) {
            try {
                return am.setCommunicationDevice(device);
            } catch (Throwable ignored) {
                return false;
            }
        }

        static void clearCommDeviceRaw(AudioManager am) {
            try {
                am.clearCommunicationDevice();
            } catch (Throwable ignored) {
            }
        }
    }
}
