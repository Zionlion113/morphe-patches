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

import java.lang.ref.WeakReference;
import java.util.ArrayList;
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
 * Bridges LINE's Bluetooth call routing onto LE Audio earbuds while excluding smartwatches.
 *
 * <p>Wear OS watches (such as Pixel Watch and Galaxy Watch) stay connected all day over HFP or BLE
 * audio at index 0 of Android's device list. Because LINE does not check
 * {@link BluetoothClass.Device.Major#WEARABLE} and ignores {@code TYPE_BLE_HEADSET} (26):
 * <ul>
 *   <li>Answering a call routes audio to the smartwatch on the wrist instead of the earbuds or
 *       phone.</li>
 *   <li>LE Audio earbuds ({@code TYPE_BLE_HEADSET}) are invisible to LINE's in-call audio button,
 *       or get disconnected when LINE calls {@code startBluetoothSco()}.</li>
 * </ul>
 *
 * <p>While enabled, this bridge hides smartwatch audio endpoints from LINE's VoIP routing, exposes
 * non-watch LE Audio headsets as Bluetooth, and routes Bluetooth call audio directly to the user's
 * earbuds.
 */
public final class LeAudioBridge {

    private static final String ACTION_SCO_UPDATED = "android.media.ACTION_SCO_AUDIO_STATE_UPDATED";
    private static final String ACTION_SCO_CHANGED = "android.media.SCO_AUDIO_STATE_CHANGED";

    private static final int TYPE_UNKNOWN = 0;
    private static final int TYPE_BUILTIN_EARPIECE = 1;
    private static final int TYPE_BLUETOOTH_SCO = 7;
    private static final int TYPE_HEARING_AID = 23;
    private static final int TYPE_BLE_HEADSET = 26;
    private static final int TYPE_BLE_SPEAKER = 27;

    private static final long WATCH_CACHE_TTL_MS = 10_000L;

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<ScoReceiverEntry> SCO_RECEIVERS = new CopyOnWriteArrayList<>();

    private static volatile boolean leBridgeActive;
    private static volatile AudioDeviceInfo mappedScoDevice;
    private static volatile Set<String> cachedWatchNames = Collections.emptySet();
    private static volatile long lastWatchScanMs;

    private LeAudioBridge() {}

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
                || lower.contains("smartband")
                || lower.contains("手錶")
                || lower.contains("手表");
    }

    static boolean isWatchBluetoothDevice(BluetoothDevice device) {
        if (device == null) return false;
        try {
            BluetoothClass btClass = device.getBluetoothClass();
            if (btClass != null && btClass.getMajorDeviceClass() == BluetoothClass.Device.Major.WEARABLE) {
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

    private static Set<String> bondedWatchNames() {
        long now = SystemClock.uptimeMillis();
        if (now - lastWatchScanMs < WATCH_CACHE_TTL_MS) {
            return cachedWatchNames;
        }
        lastWatchScanMs = now;
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) return cachedWatchNames;
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded == null || bonded.isEmpty()) return cachedWatchNames;
            Set<String> names = new HashSet<>();
            for (BluetoothDevice dev : bonded) {
                if (isWatchBluetoothDevice(dev)) {
                    try {
                        String name = dev.getName();
                        if (name != null && !name.isEmpty()) names.add(name);
                        if (Build.VERSION.SDK_INT >= 30) {
                            String alias = dev.getAlias();
                            if (alias != null && !alias.isEmpty()) names.add(alias);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            cachedWatchNames = names;
        } catch (Throwable ignored) {
        }
        return cachedWatchNames;
    }

    static boolean isWatchAudioDevice(AudioDeviceInfo info) {
        if (info == null) return false;
        int type = info.getType();
        if (type != TYPE_BLUETOOTH_SCO
                && type != TYPE_BLE_HEADSET
                && type != TYPE_BLE_SPEAKER
                && type != 8 /* TYPE_BLUETOOTH_A2DP */) {
            return false;
        }
        CharSequence prod = info.getProductName();
        String name = prod != null ? prod.toString() : "";
        if (isWatchName(name)) {
            return true;
        }
        return !name.isEmpty() && bondedWatchNames().contains(name);
    }

    public static int getDeviceType(AudioDeviceInfo info) {
        if (info == null) return TYPE_UNKNOWN;
        int realType = info.getType();
        if (!LineSettings.fixLeAudioCalls()) {
            return realType;
        }
        if (isWatchAudioDevice(info)) {
            return TYPE_UNKNOWN;
        }
        if (Build.VERSION.SDK_INT >= 31 && isLeAudioType(realType)) {
            return TYPE_BLUETOOTH_SCO;
        }
        return realType;
    }

    public static List<BluetoothDevice> getConnectedDevices(BluetoothHeadset headset) {
        if (headset == null) return new ArrayList<>();
        List<BluetoothDevice> raw = headset.getConnectedDevices();
        if (raw == null || raw.isEmpty() || !LineSettings.fixLeAudioCalls()) {
            return raw != null ? raw : new ArrayList<>();
        }
        ArrayList<BluetoothDevice> filtered = new ArrayList<>(raw.size());
        for (BluetoothDevice device : raw) {
            if (device != null && !isWatchBluetoothDevice(device)) {
                filtered.add(device);
            }
        }
        return filtered;
    }

    public static AudioDeviceInfo[] getDevices(AudioManager am, int flags) {
        if (am == null) return new AudioDeviceInfo[0];
        AudioDeviceInfo[] raw = am.getDevices(flags);
        if (raw == null || raw.length == 0 || !LineSettings.fixLeAudioCalls()) {
            return raw;
        }
        boolean hasLeSink = false;
        boolean hasLeSource = false;
        boolean hasWatchOrDup = false;
        for (AudioDeviceInfo info : raw) {
            if (info == null) continue;
            if (isWatchAudioDevice(info)) {
                hasWatchOrDup = true;
                continue;
            }
            int type = info.getType();
            if (Build.VERSION.SDK_INT >= 31 && isLeAudioType(type)) {
                if (info.isSink()) hasLeSink = true;
                if (info.isSource()) hasLeSource = true;
            } else if (type == TYPE_BLUETOOTH_SCO) {
                hasWatchOrDup = true;
            }
        }
        if (!hasWatchOrDup) {
            return raw;
        }
        ArrayList<AudioDeviceInfo> filtered = new ArrayList<>(raw.length);
        for (AudioDeviceInfo info : raw) {
            if (info == null || isWatchAudioDevice(info)) continue;
            if (Build.VERSION.SDK_INT >= 31 && info.getType() == TYPE_BLUETOOTH_SCO) {
                if ((info.isSink() && hasLeSink) || (info.isSource() && hasLeSource)) {
                    continue;
                }
            }
            filtered.add(info);
        }
        return filtered.toArray(new AudioDeviceInfo[0]);
    }

    public static List<AudioDeviceInfo> getAvailableCommunicationDevices(AudioManager am) {
        if (am == null || Build.VERSION.SDK_INT < 31) {
            return new ArrayList<>();
        }
        return Api31.getAvailableCommDevicesFiltered(am);
    }

    public static int getProfileConnectionState(BluetoothAdapter adapter, int profile) {
        if (adapter == null) return BluetoothProfile.STATE_DISCONNECTED;
        if (profile == BluetoothProfile.HEADSET && LineSettings.fixLeAudioCalls()) {
            AudioManager am = systemAudioManager();
            if (am != null) {
                if (hasNonWatchBluetoothHeadset(am)) {
                    return BluetoothProfile.STATE_CONNECTED;
                }
                if (hasOnlyWatchBluetoothDevice(am)) {
                    return BluetoothProfile.STATE_DISCONNECTED;
                }
            }
        }
        return adapter.getProfileConnectionState(profile);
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

        // Classic Bluetooth earbuds connected alongside a smartwatch: explicitly select the earbuds
        // instead of letting legacy startBluetoothSco() open SCO to the watch at index 0.
        AudioDeviceInfo classicHeadset = Api31.findNonWatchClassicHeadset(am);
        if (classicHeadset != null) {
            try {
                if (am.isSpeakerphoneOn()) {
                    am.setSpeakerphoneOn(false);
                }
            } catch (Throwable ignored) {
            }
            if (Api31.selectDeviceIfNeeded(am, classicHeadset)) {
                return;
            }
            am.startBluetoothSco();
            return;
        }

        // Only a smartwatch is connected: do not open SCO to the watch; keep audio on the phone.
        if (hasOnlyWatchBluetoothDevice(am)) {
            notifyScoDisconnected();
            return;
        }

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
                    Api31.routeToEarpieceIfBluetoothActive(am);
                }
            } else {
                Api31.clearIfBluetoothActive(am);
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
            if (hasOnlyWatchBluetoothDevice(am)) {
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
            if (leBridgeActive && hasNonWatchBluetoothHeadset(am)) {
                return true;
            }
            if (Api31.isNonWatchBluetoothCommActive(am)) {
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

        // Never route LINE calls to a smartwatch; redirect to the user's earbuds or keep phone earpiece.
        if (isWatchAudioDevice(device)) {
            AudioDeviceInfo realHeadset = Api31.findBestNonWatchHeadset(am);
            if (realHeadset != null) {
                leBridgeActive = isLeAudioType(realHeadset.getType());
                mappedScoDevice = leBridgeActive ? device : null;
                boolean ok = Api31.selectDeviceIfNeeded(am, realHeadset);
                if (ok && leBridgeActive) {
                    Api31.notifyWrappedListeners(device);
                }
                return ok;
            }
            leBridgeActive = false;
            mappedScoDevice = null;
            Api31.routeToEarpieceIfBluetoothActive(am);
            return false;
        }

        int type = device.getType();
        if (type == TYPE_BLUETOOTH_SCO) {
            AudioDeviceInfo leDevice = Api31.findNonWatchLeAudioDevice(am);
            if (leDevice != null) {
                leBridgeActive = true;
                mappedScoDevice = device;
                try {
                    if (am.isSpeakerphoneOn()) {
                        am.setSpeakerphoneOn(false);
                    }
                } catch (Throwable ignored) {
                }
                boolean ok = Api31.selectDeviceIfNeeded(am, leDevice);
                if (ok) {
                    Api31.notifyWrappedListeners(device);
                }
                return ok;
            }
        } else if (isLeAudioType(type)) {
            leBridgeActive = true;
            mappedScoDevice = null;
            try {
                if (am.isSpeakerphoneOn()) {
                    am.setSpeakerphoneOn(false);
                }
            } catch (Throwable ignored) {
            }
            return Api31.selectDeviceIfNeeded(am, device);
        } else {
            leBridgeActive = false;
            mappedScoDevice = null;
        }
        return Api31.setCommDeviceRaw(am, device);
    }

    public static AudioDeviceInfo getCommunicationDevice(AudioManager am) {
        if (am == null || Build.VERSION.SDK_INT < 31) return null;
        AudioDeviceInfo actual = Api31.getCommDeviceRaw(am);
        if (LineSettings.fixLeAudioCalls() && actual != null) {
            if (isWatchAudioDevice(actual)) {
                return null;
            }
            if (leBridgeActive && isLeAudioType(actual.getType())) {
                AudioDeviceInfo sco = mappedScoDevice;
                if (sco != null) {
                    return sco;
                }
            }
        }
        return actual;
    }

    public static void clearCommunicationDevice(AudioManager am) {
        if (am == null || Build.VERSION.SDK_INT < 31) return;
        leBridgeActive = false;
        mappedScoDevice = null;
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
            if (on) {
                leBridgeActive = false;
                mappedScoDevice = null;
                Api31.clearIfBluetoothActive(am);
            } else if (leBridgeActive && !am.isSpeakerphoneOn()) {
                return;
            }
        }
        am.setSpeakerphoneOn(on);
    }

    public static void setMode(AudioManager am, int mode) {
        if (am == null) return;
        if (mode == AudioManager.MODE_NORMAL) {
            if (leBridgeActive) {
                leBridgeActive = false;
                mappedScoDevice = null;
                if (Build.VERSION.SDK_INT >= 31) {
                    Api31.clearIfBluetoothActive(am);
                }
            }
            am.setMode(mode);
            return;
        }
        am.setMode(mode);
        if (LineSettings.fixLeAudioCalls()
                && Build.VERSION.SDK_INT >= 31
                && (mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_IN_CALL)
                && !am.isSpeakerphoneOn()) {
            AudioDeviceInfo bestHeadset = Api31.findBestNonWatchHeadset(am);
            if (bestHeadset != null) {
                leBridgeActive = isLeAudioType(bestHeadset.getType());
                Api31.selectDeviceIfNeeded(am, bestHeadset);
            } else if (Api31.isWatchCurrentlySelected(am)) {
                Api31.routeToEarpieceIfBluetoothActive(am);
            }
        }
    }

    static boolean isLeAudioType(int type) {
        return type == TYPE_BLE_HEADSET || type == TYPE_BLE_SPEAKER;
    }

    static boolean isAnyBluetoothCommType(int type) {
        return type == TYPE_BLE_HEADSET
                || type == TYPE_BLUETOOTH_SCO
                || type == TYPE_HEARING_AID
                || type == TYPE_BLE_SPEAKER;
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

    private static boolean hasNonWatchBluetoothHeadset(AudioManager am) {
        if (Build.VERSION.SDK_INT >= 31 && Api31.findBestNonWatchHeadset(am) != null) {
            return true;
        }
        try {
            AudioDeviceInfo[] outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            for (AudioDeviceInfo info : outputs) {
                if (info != null && !isWatchAudioDevice(info) && isAnyBluetoothCommType(info.getType())) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean hasOnlyWatchBluetoothDevice(AudioManager am) {
        if (hasNonWatchBluetoothHeadset(am)) return false;
        if (Build.VERSION.SDK_INT >= 31 && Api31.hasAnyWatchCommDevice(am)) {
            return true;
        }
        try {
            AudioDeviceInfo[] outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            for (AudioDeviceInfo info : outputs) {
                if (info != null && isWatchAudioDevice(info)) {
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

        static List<AudioDeviceInfo> getAvailableCommDevicesFiltered(AudioManager am) {
            List<AudioDeviceInfo> raw = am.getAvailableCommunicationDevices();
            if (raw == null || raw.isEmpty() || !LineSettings.fixLeAudioCalls()) {
                return raw != null ? raw : new ArrayList<>();
            }
            boolean hasNonWatchLe = false;
            boolean needsFilter = false;
            for (AudioDeviceInfo info : raw) {
                if (info == null) continue;
                if (isWatchAudioDevice(info)) {
                    needsFilter = true;
                    continue;
                }
                int type = info.getType();
                if (isLeAudioType(type)) {
                    hasNonWatchLe = true;
                } else if (type == TYPE_BLUETOOTH_SCO) {
                    needsFilter = true;
                }
            }
            if (!needsFilter) {
                return raw;
            }
            ArrayList<AudioDeviceInfo> filtered = new ArrayList<>(raw.size());
            for (AudioDeviceInfo info : raw) {
                if (info == null || isWatchAudioDevice(info)) continue;
                if (hasNonWatchLe && info.getType() == TYPE_BLUETOOTH_SCO) {
                    continue;
                }
                filtered.add(info);
            }
            return filtered;
        }

        static boolean isNonWatchBluetoothCommActive(AudioManager am) {
            try {
                AudioDeviceInfo current = am.getCommunicationDevice();
                return current != null
                        && !isWatchAudioDevice(current)
                        && isAnyBluetoothCommType(current.getType());
            } catch (Throwable ignored) {
                return false;
            }
        }

        static boolean isWatchCurrentlySelected(AudioManager am) {
            try {
                AudioDeviceInfo current = am.getCommunicationDevice();
                return current != null && isWatchAudioDevice(current);
            } catch (Throwable ignored) {
                return false;
            }
        }

        static boolean hasAnyWatchCommDevice(AudioManager am) {
            try {
                List<AudioDeviceInfo> devices = am.getAvailableCommunicationDevices();
                for (AudioDeviceInfo info : devices) {
                    if (info != null && isWatchAudioDevice(info)) return true;
                }
            } catch (Throwable ignored) {
            }
            return false;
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
                    if (isWatchAudioDevice(device)) {
                        // Redirect if Android selected the smartwatch during call setup.
                        AudioDeviceInfo headset = findBestNonWatchHeadset(am);
                        if (headset != null) {
                            selectDeviceIfNeeded(am, headset);
                        } else {
                            routeToEarpieceIfBluetoothActive(am);
                        }
                        return;
                    }
                    if (leBridgeActive && isLeAudioType(device.getType())) {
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

        static AudioDeviceInfo findBestNonWatchHeadset(AudioManager am) {
            AudioDeviceInfo le = findNonWatchLeAudioDevice(am);
            if (le != null) return le;
            return findNonWatchClassicHeadset(am);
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

        static void routeToEarpieceIfBluetoothActive(AudioManager am) {
            try {
                AudioDeviceInfo current = am.getCommunicationDevice();
                if (current != null
                        && !isWatchAudioDevice(current)
                        && !isAnyBluetoothCommType(current.getType())) {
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

        static void clearIfBluetoothActive(AudioManager am) {
            try {
                AudioDeviceInfo current = am.getCommunicationDevice();
                if (current == null
                        || isWatchAudioDevice(current)
                        || isAnyBluetoothCommType(current.getType())) {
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
