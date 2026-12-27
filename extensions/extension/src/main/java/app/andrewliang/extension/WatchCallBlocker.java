package app.andrewliang.extension;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;
import android.telecom.CallAudioState;
import android.telecom.Connection;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Blocks smartwatch audio endpoints inside LINE so calls stay on earbuds or the phone.
 */
public final class WatchCallBlocker {

    interface TelecomController {
        boolean hasActiveCall();

        void onAudioDeviceSelected(AudioDeviceInfo device);
    }

    private static final int TYPE_BLUETOOTH_SCO = 7;
    private static final int TYPE_BLUETOOTH_A2DP = 8;
    private static final int TYPE_HEARING_AID = 23;
    private static final int TYPE_BLE_HEADSET = 26;
    private static final int TYPE_BLE_SPEAKER = 27;

    private static final long WATCH_CACHE_TTL_MS = 5_000L;

    private static final Map<AudioDeviceCallback, AudioDeviceCallback> DEVICE_CALLBACKS =
            new ConcurrentHashMap<>();

    private static volatile TelecomController telecomController;
    private static volatile Set<String> cachedWatchNames = Collections.emptySet();
    private static volatile Set<String> cachedWatchAddresses = Collections.emptySet();
    private static volatile long lastWatchScanMs;

    private WatchCallBlocker() {}

    static void setTelecomController(TelecomController controller) {
        telecomController = controller;
    }

    static boolean isWatchKeyword(String rawName) {
        if (rawName == null || rawName.isEmpty()) return false;
        String lower = rawName.toLowerCase(Locale.ROOT);
        return lower.contains("watch")
                || lower.contains("wear os")
                || lower.contains("gear s")
                || lower.contains("galaxy fit")
                || lower.contains("smartband")
                || lower.contains("mi band")
                || lower.contains("手錶")
                || lower.contains("手表");
    }

    static boolean isWatchEndpointName(String rawName) {
        if (rawName == null || rawName.isEmpty()) return false;
        String trimmed = rawName.trim();
        if (isWatchKeyword(trimmed)) return true;
        refreshBondedWatchCacheIfNeeded();
        return cachedWatchNames.contains(trimmed.toLowerCase(Locale.ROOT));
    }

    static boolean isWatchBluetoothDevice(BluetoothDevice device) {
        if (device == null) return false;
        try {
            BluetoothClass btClass = device.getBluetoothClass();
            if (btClass != null
                    && (btClass.getMajorDeviceClass() == BluetoothClass.Device.Major.WEARABLE
                    || btClass.getDeviceClass() == BluetoothClass.Device.WEARABLE_WRIST_WATCH)) {
                recordWatchBluetoothDevice(device);
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (isWatchKeyword(device.getName())
                    || (Build.VERSION.SDK_INT >= 30 && isWatchKeyword(device.getAlias()))) {
                recordWatchBluetoothDevice(device);
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void recordWatchBluetoothDevice(BluetoothDevice device) {
        try {
            Set<String> names = new HashSet<>(cachedWatchNames);
            Set<String> addresses = new HashSet<>(cachedWatchAddresses);
            boolean changed = false;
            String addr = device.getAddress();
            if (addr != null && !addr.trim().isEmpty()) {
                changed |= addresses.add(addr.trim().toUpperCase(Locale.ROOT));
            }
            String name = device.getName();
            if (name != null && !name.trim().isEmpty()) {
                changed |= names.add(name.trim().toLowerCase(Locale.ROOT));
            }
            if (Build.VERSION.SDK_INT >= 30) {
                String alias = device.getAlias();
                if (alias != null && !alias.trim().isEmpty()) {
                    changed |= names.add(alias.trim().toLowerCase(Locale.ROOT));
                }
            }
            if (changed) {
                cachedWatchNames = names;
                cachedWatchAddresses = addresses;
            }
        } catch (Throwable ignored) {
        }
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
            Set<String> names = new HashSet<>(cachedWatchNames);
            Set<String> addresses = new HashSet<>(cachedWatchAddresses);
            for (BluetoothDevice dev : bonded) {
                if (!isWatchBluetoothDevice(dev)) continue;
                try {
                    String addr = dev.getAddress();
                    if (addr != null && !addr.trim().isEmpty()) {
                        addresses.add(addr.trim().toUpperCase(Locale.ROOT));
                    }
                    String name = dev.getName();
                    if (name != null && !name.trim().isEmpty()) {
                        names.add(name.trim().toLowerCase(Locale.ROOT));
                    }
                    if (Build.VERSION.SDK_INT >= 30) {
                        String alias = dev.getAlias();
                        if (alias != null && !alias.trim().isEmpty()) {
                            names.add(alias.trim().toLowerCase(Locale.ROOT));
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            if (!addresses.isEmpty()) {
                AudioManager am = systemAudioManager();
                if (am != null) {
                    try {
                        for (AudioDeviceInfo info : am.getDevices(AudioManager.GET_DEVICES_ALL)) {
                            String addr = safeAudioDeviceAddress(info);
                            if (!addr.isEmpty() && addresses.contains(addr.toUpperCase(Locale.ROOT))) {
                                String prod = safeAudioDeviceName(info);
                                if (!prod.isEmpty()) {
                                    names.add(prod.toLowerCase(Locale.ROOT));
                                }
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

    static String safeAudioDeviceName(AudioDeviceInfo info) {
        if (info == null) return "";
        try {
            CharSequence prod = info.getProductName();
            return prod != null ? prod.toString().trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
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
        if (isWatchKeyword(name)) {
            return true;
        }
        refreshBondedWatchCacheIfNeeded();
        String addr = safeAudioDeviceAddress(info);
        if (!addr.isEmpty() && cachedWatchAddresses.contains(addr.toUpperCase(Locale.ROOT))) {
            return true;
        }
        return !name.isEmpty() && cachedWatchNames.contains(name.toLowerCase(Locale.ROOT));
    }

    private static boolean isBluetoothCallAudioType(int type) {
        return type == TYPE_BLUETOOTH_SCO
                || type == TYPE_HEARING_AID
                || type == TYPE_BLE_HEADSET
                || type == TYPE_BLE_SPEAKER;
    }

    static String preferredNonWatchBluetoothName() {
        AudioManager am = systemAudioManager();
        if (am == null) return "";
        if (Build.VERSION.SDK_INT >= 31) {
            AudioDeviceInfo preferred = Api31.findPreferredNonWatchBluetoothDevice(am);
            String name = safeAudioDeviceName(preferred);
            if (!name.isEmpty()) return name;
        }
        try {
            for (AudioDeviceInfo info : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                if (info != null && !isWatchAudioDevice(info) && isBluetoothCallAudioType(info.getType())) {
                    String name = safeAudioDeviceName(info);
                    if (!name.isEmpty()) return name;
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    public static List<BluetoothDevice> getProfileConnectedDevices(BluetoothProfile profile) {
        if (profile == null) return new ArrayList<>();
        List<BluetoothDevice> raw = profile.getConnectedDevices();
        if (raw == null || raw.isEmpty() || !LineSettings.blockWatchCalls()) {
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

    public static List<BluetoothDevice> getHeadsetConnectedDevices(BluetoothHeadset headset) {
        return getProfileConnectedDevices(headset);
    }

    public static int getConnectionState(BluetoothHeadset headset, BluetoothDevice device) {
        if (headset == null || device == null) return BluetoothProfile.STATE_DISCONNECTED;
        if (LineSettings.blockWatchCalls() && isWatchBluetoothDevice(device)) {
            return BluetoothProfile.STATE_DISCONNECTED;
        }
        return headset.getConnectionState(device);
    }

    public static boolean isAudioConnected(BluetoothHeadset headset, BluetoothDevice device) {
        if (headset == null || device == null) return false;
        if (LineSettings.blockWatchCalls() && isWatchBluetoothDevice(device)) {
            return false;
        }
        return headset.isAudioConnected(device);
    }

    public static int getProfileConnectionState(BluetoothAdapter adapter, int profile) {
        if (adapter == null) return BluetoothProfile.STATE_DISCONNECTED;
        int raw = adapter.getProfileConnectionState(profile);
        if (!LineSettings.blockWatchCalls()) {
            return raw;
        }
        if (profile == BluetoothProfile.HEADSET
                || profile == 21 /* HEARING_AID */
                || profile == 22 /* LE_AUDIO */) {
            AudioManager am = systemAudioManager();
            if (am != null) {
                if (hasNonWatchBluetoothCallDevice(am)) {
                    return BluetoothProfile.STATE_CONNECTED;
                }
                if (raw == BluetoothProfile.STATE_CONNECTED && hasWatchAudioDevice(am)) {
                    return BluetoothProfile.STATE_DISCONNECTED;
                }
            }
        }
        return raw;
    }

    public static Collection<BluetoothDevice> getSupportedBluetoothDevices(CallAudioState state) {
        if (state == null) return new ArrayList<>();
        Collection<BluetoothDevice> raw = state.getSupportedBluetoothDevices();
        if (raw == null || raw.isEmpty() || !LineSettings.blockWatchCalls()) {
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

    public static void requestBluetoothAudio(Connection conn, BluetoothDevice device) {
        if (conn == null) return;
        if (!LineSettings.blockWatchCalls() || device == null || !isWatchBluetoothDevice(device)) {
            conn.requestBluetoothAudio(device);
            return;
        }
        steerConnectionOffWatch(conn, conn.getCallAudioState());
    }

    public static void onConnectionAudioStateChanged(Connection conn, CallAudioState state) {
        if (conn == null || !LineSettings.blockWatchCalls()) return;
        boolean watchEndpoint = Build.VERSION.SDK_INT >= 34 && Api34.isCurrentEndpointWatch(conn);
        if (!watchEndpoint) {
            if (state == null || state.getRoute() != CallAudioState.ROUTE_BLUETOOTH) {
                return;
            }
            BluetoothDevice active = state.getActiveBluetoothDevice();
            if (active != null && !isWatchBluetoothDevice(active)) {
                return;
            }
            if (active == null) {
                AudioManager am = systemAudioManager();
                if (am != null && hasNonWatchBluetoothCallDevice(am)) {
                    return;
                }
            }
        }
        steerConnectionOffWatch(conn, state);
    }

    private static void steerConnectionOffWatch(Connection conn, CallAudioState state) {
        try {
            if (state != null) {
                Collection<BluetoothDevice> supported = state.getSupportedBluetoothDevices();
                if (supported != null) {
                    for (BluetoothDevice candidate : supported) {
                        if (candidate != null && !isWatchBluetoothDevice(candidate)) {
                            conn.requestBluetoothAudio(candidate);
                            return;
                        }
                    }
                }
            }
            AudioManager am = systemAudioManager();
            if (am != null && Build.VERSION.SDK_INT >= 31) {
                AudioDeviceInfo leDevice = Api31.findNonWatchLeAudioDevice(am);
                if (leDevice != null) {
                    Api31.selectDeviceIfNeeded(am, leDevice);
                    return;
                }
            }
            int fallbackRoute = (am != null && am.isSpeakerphoneOn())
                    ? CallAudioState.ROUTE_SPEAKER
                    : CallAudioState.ROUTE_WIRED_OR_EARPIECE;
            conn.setAudioRoute(fallbackRoute);
        } catch (Throwable ignored) {
        }
    }

    public static AudioDeviceInfo[] getDevices(AudioManager am, int flags) {
        if (am == null) return new AudioDeviceInfo[0];
        AudioDeviceInfo[] raw = am.getDevices(flags);
        if (raw == null || raw.length == 0 || !LineSettings.blockWatchCalls()) {
            return raw;
        }
        return filterAudioDeviceArray(raw);
    }

    private static AudioDeviceInfo[] filterAudioDeviceArray(AudioDeviceInfo[] raw) {
        boolean hasWatch = false;
        for (AudioDeviceInfo info : raw) {
            if (isWatchAudioDevice(info)) {
                hasWatch = true;
                break;
            }
        }
        if (!hasWatch) {
            return raw;
        }
        ArrayList<AudioDeviceInfo> out = new ArrayList<>(raw.length);
        for (AudioDeviceInfo info : raw) {
            if (info != null && !isWatchAudioDevice(info)) {
                out.add(info);
            }
        }
        return out.toArray(new AudioDeviceInfo[0]);
    }

    public static void registerAudioDeviceCallback(
            AudioManager am,
            AudioDeviceCallback callback,
            Handler handler
    ) {
        if (am == null || callback == null) return;
        AudioDeviceCallback existing = DEVICE_CALLBACKS.get(callback);
        if (existing != null) {
            am.registerAudioDeviceCallback(existing, handler);
            return;
        }
        AudioDeviceCallback wrapped = new AudioDeviceCallback() {
            @Override
            public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
                if (addedDevices == null || !LineSettings.blockWatchCalls()) {
                    callback.onAudioDevicesAdded(addedDevices);
                    return;
                }
                AudioDeviceInfo[] filtered = filterAudioDeviceArray(addedDevices);
                if (filtered.length > 0) {
                    callback.onAudioDevicesAdded(filtered);
                }
            }

            @Override
            public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
                if (removedDevices == null || !LineSettings.blockWatchCalls()) {
                    callback.onAudioDevicesRemoved(removedDevices);
                    return;
                }
                AudioDeviceInfo[] filtered = filterAudioDeviceArray(removedDevices);
                if (filtered.length > 0) {
                    callback.onAudioDevicesRemoved(filtered);
                }
            }
        };
        DEVICE_CALLBACKS.put(callback, wrapped);
        am.registerAudioDeviceCallback(wrapped, handler);
    }

    public static void unregisterAudioDeviceCallback(AudioManager am, AudioDeviceCallback callback) {
        if (am == null || callback == null) return;
        AudioDeviceCallback wrapped = DEVICE_CALLBACKS.remove(callback);
        am.unregisterAudioDeviceCallback(wrapped != null ? wrapped : callback);
    }

    public static List<AudioDeviceInfo> getAvailableCommunicationDevices(AudioManager am) {
        if (am == null || Build.VERSION.SDK_INT < 31) {
            return new ArrayList<>();
        }
        return Api31.getAvailableCommDevicesFiltered(am);
    }

    public static boolean setCommunicationDevice(AudioManager am, AudioDeviceInfo device) {
        if (am == null || Build.VERSION.SDK_INT < 31) return false;
        if (!LineSettings.blockWatchCalls() || device == null) {
            return Api31.setCommDeviceRaw(am, device);
        }

        AudioDeviceInfo target = device;
        if (isWatchAudioDevice(device)) {
            AudioDeviceInfo fallbackBt = Api31.findPreferredNonWatchBluetoothDevice(am);
            if (fallbackBt == null) {
                return false;
            }
            target = fallbackBt;
        }

        boolean ok = Api31.setCommDeviceRaw(am, target);
        TelecomController telecom = telecomController;
        if (telecom != null && telecom.hasActiveCall()) {
            // Telecom owns audio routing during addCall sessions. Return true so Andromeda keeps
            // its UI route state aligned with the CallControl request.
            telecom.onAudioDeviceSelected(target);
            return true;
        }
        return ok;
    }

    public static void startBluetoothSco(AudioManager am) {
        if (am == null) return;
        if (LineSettings.blockWatchCalls()
                && !hasNonWatchBluetoothCallDevice(am)
                && hasWatchAudioDevice(am)) {
            // Do not open HFP SCO when only a smartwatch is connected on Bluetooth.
            return;
        }
        am.startBluetoothSco();
    }

    public static void setBluetoothScoOn(AudioManager am, boolean on) {
        if (am == null) return;
        if (on
                && LineSettings.blockWatchCalls()
                && !hasNonWatchBluetoothCallDevice(am)
                && hasWatchAudioDevice(am)) {
            return;
        }
        am.setBluetoothScoOn(on);
    }

    public static boolean isBluetoothScoOn(AudioManager am) {
        if (am == null) return false;
        if (LineSettings.blockWatchCalls() && Build.VERSION.SDK_INT >= 31) {
            AudioDeviceInfo current = Api31.getCommDeviceRaw(am);
            if (current != null && isWatchAudioDevice(current)) {
                return false;
            }
        }
        return am.isBluetoothScoOn();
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

    private static boolean hasNonWatchBluetoothCallDevice(AudioManager am) {
        if (Build.VERSION.SDK_INT >= 31 && Api31.findPreferredNonWatchBluetoothDevice(am) != null) {
            return true;
        }
        try {
            for (AudioDeviceInfo info : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                if (info != null && !isWatchAudioDevice(info) && isBluetoothCallAudioType(info.getType())) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean hasWatchAudioDevice(AudioManager am) {
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                for (AudioDeviceInfo info : am.getAvailableCommunicationDevices()) {
                    if (isWatchAudioDevice(info)) return true;
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            for (AudioDeviceInfo info : am.getDevices(AudioManager.GET_DEVICES_ALL)) {
                if (isWatchAudioDevice(info)) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static final class Api34 {
        static boolean isCurrentEndpointWatch(Connection conn) {
            return WatchTelecomBridge.isCurrentEndpointWatch(conn);
        }
    }

    private static final class Api31 {

        static List<AudioDeviceInfo> getAvailableCommDevicesFiltered(AudioManager am) {
            List<AudioDeviceInfo> raw = am.getAvailableCommunicationDevices();
            if (raw == null || raw.isEmpty() || !LineSettings.blockWatchCalls()) {
                return raw != null ? raw : new ArrayList<>();
            }
            boolean hasWatch = false;
            for (AudioDeviceInfo info : raw) {
                if (isWatchAudioDevice(info)) {
                    hasWatch = true;
                    break;
                }
            }
            if (!hasWatch) {
                return raw;
            }
            ArrayList<AudioDeviceInfo> filtered = new ArrayList<>(raw.size());
            for (AudioDeviceInfo info : raw) {
                if (info != null && !isWatchAudioDevice(info)) {
                    filtered.add(info);
                }
            }
            return filtered;
        }

        static AudioDeviceInfo findPreferredNonWatchBluetoothDevice(AudioManager am) {
            AudioDeviceInfo le = findNonWatchLeAudioDevice(am);
            if (le != null) return le;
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

        static AudioDeviceInfo findNonWatchClassicHeadset(AudioManager am) {
            try {
                for (AudioDeviceInfo info : am.getAvailableCommunicationDevices()) {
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
    }
}
