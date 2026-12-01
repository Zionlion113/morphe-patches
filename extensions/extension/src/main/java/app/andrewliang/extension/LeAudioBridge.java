package app.andrewliang.extension;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.lang.ref.WeakReference;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;

/**
 * Bridges LINE's legacy Classic Bluetooth (HFP SCO) call routing onto Bluetooth LE Audio headsets.
 *
 * <p>On Android 12 and later with dual-mode earbuds that connect over LE Audio
 * ({@code TYPE_BLE_HEADSET}), Android routes voice calls through {@code TYPE_BLE_HEADSET} while the
 * Classic HFP transport ({@code TYPE_BLUETOOTH_SCO}) stays inactive. LINE only targets
 * {@code TYPE_BLUETOOTH_SCO} / {@code startBluetoothSco()}, which sets {@code FORCE_BT_SCO}, tears
 * down the active LE Audio stream, and drops back to the phone speaker or disconnects when Classic
 * SCO fails.
 *
 * <p>While an LE Audio headset is connected, this bridge routes LINE's Bluetooth selection onto
 * {@code TYPE_BLE_HEADSET}, suppresses legacy {@code startBluetoothSco()} / {@code FORCE_BT_SCO},
 * and reports the expected connected state back to LINE's SCO receiver and communication-device
 * listener. When no LE Audio headset is connected, every call passes straight through to
 * {@link AudioManager} unchanged.
 */
public final class LeAudioBridge {

    private static final String ACTION_SCO_UPDATED = "android.media.ACTION_SCO_AUDIO_STATE_UPDATED";
    private static final String ACTION_SCO_CHANGED = "android.media.SCO_AUDIO_STATE_CHANGED";

    private static final int TYPE_BUILTIN_EARPIECE = 1;
    private static final int TYPE_BLUETOOTH_SCO = 7;
    private static final int TYPE_BLE_HEADSET = 26;
    private static final int TYPE_BLE_SPEAKER = 27;

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<ScoReceiverEntry> SCO_RECEIVERS = new CopyOnWriteArrayList<>();

    private static volatile boolean leBridgeActive;
    private static volatile AudioDeviceInfo mappedScoDevice;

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
        if (!LineSettings.fixLeAudioCalls() || Build.VERSION.SDK_INT < 31 || !hasLeAudioHeadset(am)) {
            am.startBluetoothSco();
            return;
        }

        leBridgeActive = true;
        mappedScoDevice = Api31.findScoDevice(am);
        try {
            if (am.isSpeakerphoneOn()) {
                am.setSpeakerphoneOn(false);
            }
        } catch (Throwable ignored) {
        }
        Api31.selectLeAudioDevice(am);
        notifyScoTransitionConnected();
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
            if (hasLeAudioHeadset(am)) {
                // Suppress FORCE_BT_SCO so Android keeps routing voice audio to TYPE_BLE_HEADSET.
                leBridgeActive = true;
                if (mappedScoDevice == null) {
                    mappedScoDevice = Api31.findScoDevice(am);
                }
                Api31.selectLeAudioDevice(am);
                return;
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
        if (LineSettings.fixLeAudioCalls() && Build.VERSION.SDK_INT >= 31 && leBridgeActive) {
            if (hasLeAudioHeadset(am)) {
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

        int type = device.getType();
        if (type == TYPE_BLUETOOTH_SCO) {
            AudioDeviceInfo leDevice = Api31.findLeAudioDevice(am);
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
                if (leBridgeActive) {
                    leBridgeActive = false;
                    mappedScoDevice = null;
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
            if (Build.VERSION.SDK_INT >= 31) {
                Api31.clearIfLeAudioActive(am);
            }
        }
        am.setMode(mode);
    }

    static boolean isLeAudioType(int type) {
        return type == TYPE_BLE_HEADSET || type == TYPE_BLE_SPEAKER;
    }

    private static boolean hasLeAudioHeadset(AudioManager am) {
        if (Build.VERSION.SDK_INT >= 31 && Api31.findLeAudioDevice(am) != null) {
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
                if (LineSettings.fixLeAudioCalls()
                        && leBridgeActive
                        && device != null
                        && isLeAudioType(device.getType())) {
                    AudioDeviceInfo sco = mappedScoDevice;
                    if (sco != null) {
                        listener.onCommunicationDeviceChanged(sco);
                        return;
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

        static AudioDeviceInfo findLeAudioDevice(AudioManager am) {
            try {
                List<AudioDeviceInfo> devices = am.getAvailableCommunicationDevices();
                AudioDeviceInfo speaker = null;
                for (AudioDeviceInfo info : devices) {
                    if (info == null) continue;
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

        static AudioDeviceInfo findScoDevice(AudioManager am) {
            try {
                List<AudioDeviceInfo> devices = am.getAvailableCommunicationDevices();
                for (AudioDeviceInfo info : devices) {
                    if (info != null && info.getType() == TYPE_BLUETOOTH_SCO) {
                        return info;
                    }
                }
            } catch (Throwable ignored) {
            }
            return null;
        }

        static void selectLeAudioDevice(AudioManager am) {
            AudioDeviceInfo leDevice = findLeAudioDevice(am);
            if (leDevice != null) {
                selectDeviceIfNeeded(am, leDevice);
            }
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
