package app.andrewliang.extension;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.lang.ref.WeakReference;
import java.util.List;
import java.util.concurrent.Executor;

/**
 * Fixes Bluetooth audio routing during LINE voice and video calls.
 *
 * <p>LINE's call layer mixes legacy {@code startBluetoothSco} calls with {@code setSpeakerphoneOn}
 * resets. On Android 12 and later, {@code startBluetoothSco} does nothing for Bluetooth LE Audio
 * headsets, races with startup {@code setSpeakerphoneOn(false)} calls, misses mid-call headset
 * connections, and can leave headsets stuck in hands-free call mode after hangup.
 *
 * <p>While the switch is on, this class routes calls through {@code setCommunicationDevice} on
 * Android 12 and later, watches for headsets connected mid-call, and clears the call route after
 * hangup so media audio returns to normal quality.
 */
public final class BluetoothAudioFix {

    private static final String BLUETOOTH_CONNECT_PERMISSION = "android.permission.BLUETOOTH_CONNECT";
    private static final int REQUEST_BLUETOOTH_CONNECT = 0x4C42;
    private static final long STARTUP_GUARD_MS = 1500L;

    // AudioDeviceInfo constants from API 23–33 so compilation does not depend on SDK constant inlining.
    private static final int TYPE_BUILTIN_EARPIECE = 1;
    private static final int TYPE_BUILTIN_SPEAKER = 2;
    private static final int TYPE_WIRED_HEADSET = 3;
    private static final int TYPE_WIRED_HEADPHONES = 4;
    private static final int TYPE_BLUETOOTH_SCO = 7;
    private static final int TYPE_BLUETOOTH_A2DP = 8;
    private static final int TYPE_USB_HEADSET = 22;
    private static final int TYPE_HEARING_AID = 23;
    private static final int TYPE_BLE_HEADSET = 26;
    private static final int TYPE_BLE_SPEAKER = 27;

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final Object LOCK = new Object();

    private static volatile Context appContext;
    private static volatile WeakReference<Activity> resumedActivity = new WeakReference<>(null);
    private static volatile AudioManager activeAudioManager;

    private static volatile boolean inCallSession;
    private static volatile boolean userChoseSpeaker;
    private static volatile boolean userDisabledBluetooth;
    private static volatile long callStartUptimeMs;
    private static volatile int commRecoveryCount;
    private static volatile boolean permissionPrompted;

    private static AudioDeviceCallback deviceCallback;
    private static boolean deviceCallbackRegistered;

    private static final Runnable ACQUIRE_RETRY_1 = () -> retryBluetoothRoute();
    private static final Runnable ACQUIRE_RETRY_2 = () -> retryBluetoothRoute();
    private static final Runnable ACQUIRE_RETRY_3 = () -> retryBluetoothRoute();
    private static final Runnable HANGUP_CLEANUP_1 = () -> postHangupCleanup();
    private static final Runnable HANGUP_CLEANUP_2 = () -> postHangupCleanup();

    private BluetoothAudioFix() {}

    public static void init(Application application) {
        if (application == null) return;
        appContext = application.getApplicationContext();
        application.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(Activity activity, Bundle savedInstanceState) {}

            @Override
            public void onActivityStarted(Activity activity) {}

            @Override
            public void onActivityResumed(Activity activity) {
                resumedActivity = new WeakReference<>(activity);
            }

            @Override
            public void onActivityPaused(Activity activity) {
                Activity current = resumedActivity.get();
                if (current == activity) {
                    resumedActivity = new WeakReference<>(null);
                }
            }

            @Override
            public void onActivityStopped(Activity activity) {}

            @Override
            public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}

            @Override
            public void onActivityDestroyed(Activity activity) {}
        });
    }

    public static void setMode(AudioManager am, int mode) {
        if (am == null) return;
        if (!LineSettings.fixBluetoothAudio()) {
            am.setMode(mode);
            return;
        }

        activeAudioManager = am;
        boolean enteringCall = (mode == AudioManager.MODE_IN_COMMUNICATION
                || mode == AudioManager.MODE_IN_CALL);

        if (enteringCall) {
            am.setMode(mode);
            MAIN_HANDLER.removeCallbacks(HANGUP_CLEANUP_1);
            MAIN_HANDLER.removeCallbacks(HANGUP_CLEANUP_2);

            boolean freshCall;
            synchronized (LOCK) {
                freshCall = !inCallSession;
                if (freshCall) {
                    inCallSession = true;
                    userChoseSpeaker = false;
                    userDisabledBluetooth = false;
                    callStartUptimeMs = SystemClock.uptimeMillis();
                    commRecoveryCount = 0;
                }
            }

            requestBluetoothPermissionIfNeeded();
            registerCallCallbacks(am);

            if (!userChoseSpeaker && !userDisabledBluetooth) {
                routeToBluetoothIfAvailable(am);
                scheduleBluetoothRetries();
            }
            return;
        }

        if (mode == AudioManager.MODE_NORMAL) {
            synchronized (LOCK) {
                inCallSession = false;
                userChoseSpeaker = false;
                userDisabledBluetooth = false;
                commRecoveryCount = 0;
            }
            cancelBluetoothRetries();
            unregisterCallCallbacks(am);
            releaseBluetoothCallRoute(am);
            am.setMode(AudioManager.MODE_NORMAL);
            MAIN_HANDLER.removeCallbacks(HANGUP_CLEANUP_1);
            MAIN_HANDLER.removeCallbacks(HANGUP_CLEANUP_2);
            MAIN_HANDLER.postDelayed(HANGUP_CLEANUP_1, 250L);
            MAIN_HANDLER.postDelayed(HANGUP_CLEANUP_2, 850L);
            return;
        }

        // MODE_RINGTONE or other intermediate mode.
        am.setMode(mode);
    }

    public static void startBluetoothSco(AudioManager am) {
        if (am == null) return;
        if (!LineSettings.fixBluetoothAudio()) {
            am.startBluetoothSco();
            return;
        }
        activeAudioManager = am;
        userChoseSpeaker = false;
        userDisabledBluetooth = false;

        if (Build.VERSION.SDK_INT >= 31) {
            if (Api31.routeToBluetooth(am, true)) {
                return;
            }
        }
        try {
            if (am.isSpeakerphoneOn()) {
                am.setSpeakerphoneOn(false);
            }
            am.startBluetoothSco();
            am.setBluetoothScoOn(true);
        } catch (Throwable ignored) {
        }
    }

    public static void stopBluetoothSco(AudioManager am) {
        if (am == null) return;
        if (!LineSettings.fixBluetoothAudio()) {
            am.stopBluetoothSco();
            return;
        }
        activeAudioManager = am;

        // During call setup, LINE resets SCO before starting audio; keep the active Bluetooth route.
        if (isWithinStartupGuard() && !userChoseSpeaker && hasConnectedBluetoothDevice(am)) {
            return;
        }

        if (inCallSession && !userChoseSpeaker) {
            userDisabledBluetooth = true;
        }
        cancelBluetoothRetries();
        if (Build.VERSION.SDK_INT >= 31) {
            Api31.clearIfBluetoothActive(am);
        }
        try {
            am.setBluetoothScoOn(false);
            am.stopBluetoothSco();
        } catch (Throwable ignored) {
        }
    }

    public static void setBluetoothScoOn(AudioManager am, boolean on) {
        if (am == null) return;
        if (!LineSettings.fixBluetoothAudio()) {
            am.setBluetoothScoOn(on);
            return;
        }
        activeAudioManager = am;
        if (on) {
            startBluetoothSco(am);
        } else {
            stopBluetoothSco(am);
        }
    }

    public static void setSpeakerphoneOn(AudioManager am, boolean on) {
        if (am == null) return;
        if (!LineSettings.fixBluetoothAudio()) {
            am.setSpeakerphoneOn(on);
            return;
        }
        activeAudioManager = am;

        if (on) {
            userChoseSpeaker = true;
            cancelBluetoothRetries();
            if (Build.VERSION.SDK_INT >= 31) {
                Api31.routeToSpeaker(am);
            } else {
                try {
                    am.setBluetoothScoOn(false);
                    am.stopBluetoothSco();
                } catch (Throwable ignored) {
                }
            }
            am.setSpeakerphoneOn(true);
            return;
        }

        // LINE calls setSpeakerphoneOn(false) during call setup; do not let it drop Bluetooth.
        if (!userChoseSpeaker && !userDisabledBluetooth && hasConnectedBluetoothDevice(am)) {
            routeToBluetoothIfAvailable(am);
            return;
        }

        boolean wasSpeaker = userChoseSpeaker;
        userChoseSpeaker = false;
        am.setSpeakerphoneOn(false);

        if (wasSpeaker && inCallSession && !userDisabledBluetooth && hasConnectedBluetoothDevice(am)) {
            routeToBluetoothIfAvailable(am);
        } else if (Build.VERSION.SDK_INT >= 31 && wasSpeaker) {
            Api31.clearIfSpeakerActive(am);
        }
    }

    public static boolean isBluetoothScoOn(AudioManager am) {
        if (am == null) return false;
        if (LineSettings.fixBluetoothAudio() && Build.VERSION.SDK_INT >= 31) {
            if (Api31.isBluetoothActive(am)) {
                return true;
            }
        }
        return am.isBluetoothScoOn();
    }

    public static boolean setCommunicationDevice(AudioManager am, AudioDeviceInfo device) {
        if (am == null || Build.VERSION.SDK_INT < 31) return false;
        if (!LineSettings.fixBluetoothAudio() || device == null) {
            return Api31.setCommDeviceRaw(am, device);
        }
        activeAudioManager = am;
        int type = device.getType();

        if (isBluetoothCommType(type)) {
            userChoseSpeaker = false;
            userDisabledBluetooth = false;
            if (Api31.setCommDeviceRaw(am, device)) {
                return true;
            }
            return Api31.routeToBluetooth(am, true);
        }

        if (type == TYPE_BUILTIN_SPEAKER) {
            userChoseSpeaker = true;
            cancelBluetoothRetries();
            try {
                am.setBluetoothScoOn(false);
                am.stopBluetoothSco();
            } catch (Throwable ignored) {
            }
            return Api31.setCommDeviceRaw(am, device);
        }

        if (type == TYPE_BUILTIN_EARPIECE) {
            if (isWithinStartupGuard() && !userDisabledBluetooth && hasConnectedBluetoothDevice(am)) {
                return Api31.routeToBluetooth(am, false);
            }
            userChoseSpeaker = false;
            if (inCallSession) {
                userDisabledBluetooth = true;
            }
            cancelBluetoothRetries();
            try {
                am.setBluetoothScoOn(false);
                am.stopBluetoothSco();
            } catch (Throwable ignored) {
            }
            return Api31.setCommDeviceRaw(am, device);
        }

        return Api31.setCommDeviceRaw(am, device);
    }

    public static void clearCommunicationDevice(AudioManager am) {
        if (am == null || Build.VERSION.SDK_INT < 31) return;
        if (!LineSettings.fixBluetoothAudio()) {
            Api31.clearCommDeviceRaw(am);
            return;
        }
        activeAudioManager = am;

        if (isWithinStartupGuard() && !userChoseSpeaker && !userDisabledBluetooth
                && hasConnectedBluetoothDevice(am)) {
            Api31.routeToBluetooth(am, false);
            return;
        }

        Api31.clearCommDeviceRaw(am);
        if (!inCallSession || am.getMode() == AudioManager.MODE_NORMAL) {
            try {
                am.setBluetoothScoOn(false);
                am.stopBluetoothSco();
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean isWithinStartupGuard() {
        return inCallSession && (SystemClock.uptimeMillis() - callStartUptimeMs) < STARTUP_GUARD_MS;
    }

    static boolean isBluetoothCommType(int type) {
        return type == TYPE_BLE_HEADSET
                || type == TYPE_BLUETOOTH_SCO
                || type == TYPE_HEARING_AID
                || type == TYPE_BLE_SPEAKER;
    }

    static boolean isWiredHeadsetType(int type) {
        return type == TYPE_WIRED_HEADSET
                || type == TYPE_WIRED_HEADPHONES
                || type == TYPE_USB_HEADSET;
    }

    static int bluetoothPriority(int type) {
        switch (type) {
            case TYPE_BLE_HEADSET:
                return 4;
            case TYPE_BLUETOOTH_SCO:
                return 3;
            case TYPE_HEARING_AID:
                return 2;
            case TYPE_BLE_SPEAKER:
                return 1;
            default:
                return 0;
        }
    }

    private static boolean hasConnectedBluetoothDevice(AudioManager am) {
        if (am == null) return false;
        if (Build.VERSION.SDK_INT >= 31) {
            return Api31.findBestBluetoothDevice(am) != null;
        }
        try {
            AudioDeviceInfo[] devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            for (AudioDeviceInfo info : devices) {
                if (isBluetoothCommType(info.getType())) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void routeToBluetoothIfAvailable(AudioManager am) {
        if (am == null) return;
        if (Build.VERSION.SDK_INT >= 31) {
            if (Api31.isWiredHeadsetActive(am)) return;
            Api31.routeToBluetooth(am, false);
            return;
        }
        if (hasConnectedBluetoothDevice(am)) {
            try {
                if (am.isSpeakerphoneOn()) {
                    am.setSpeakerphoneOn(false);
                }
                am.startBluetoothSco();
                am.setBluetoothScoOn(true);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void retryBluetoothRoute() {
        AudioManager am = activeAudioManager;
        if (am == null || !LineSettings.fixBluetoothAudio()) return;
        if (!inCallSession || userChoseSpeaker || userDisabledBluetooth) return;
        int mode = am.getMode();
        if (mode != AudioManager.MODE_IN_COMMUNICATION && mode != AudioManager.MODE_IN_CALL) return;
        routeToBluetoothIfAvailable(am);
    }

    private static void scheduleBluetoothRetries() {
        cancelBluetoothRetries();
        MAIN_HANDLER.postDelayed(ACQUIRE_RETRY_1, 350L);
        MAIN_HANDLER.postDelayed(ACQUIRE_RETRY_2, 950L);
        MAIN_HANDLER.postDelayed(ACQUIRE_RETRY_3, 1800L);
    }

    private static void cancelBluetoothRetries() {
        MAIN_HANDLER.removeCallbacks(ACQUIRE_RETRY_1);
        MAIN_HANDLER.removeCallbacks(ACQUIRE_RETRY_2);
        MAIN_HANDLER.removeCallbacks(ACQUIRE_RETRY_3);
    }

    private static void postHangupCleanup() {
        AudioManager am = activeAudioManager;
        if (am == null || inCallSession || !LineSettings.fixBluetoothAudio()) return;
        if (am.getMode() == AudioManager.MODE_NORMAL) {
            releaseBluetoothCallRoute(am);
        }
    }

    private static void releaseBluetoothCallRoute(AudioManager am) {
        if (am == null) return;
        if (Build.VERSION.SDK_INT >= 31) {
            Api31.clearCommDeviceRaw(am);
        }
        try {
            am.setBluetoothScoOn(false);
        } catch (Throwable ignored) {
        }
        try {
            am.stopBluetoothSco();
        } catch (Throwable ignored) {
        }
    }

    private static void registerCallCallbacks(AudioManager am) {
        synchronized (LOCK) {
            if (!deviceCallbackRegistered) {
                if (deviceCallback == null) {
                    deviceCallback = new AudioDeviceCallback() {
                        @Override
                        public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
                            if (!inCallSession || !LineSettings.fixBluetoothAudio() || addedDevices == null) {
                                return;
                            }
                            boolean btAdded = false;
                            boolean wiredAdded = false;
                            for (AudioDeviceInfo dev : addedDevices) {
                                if (dev == null) continue;
                                int type = dev.getType();
                                if (isBluetoothCommType(type) || type == TYPE_BLUETOOTH_A2DP) {
                                    btAdded = true;
                                } else if (isWiredHeadsetType(type)) {
                                    wiredAdded = true;
                                }
                            }
                            if (btAdded && !wiredAdded) {
                                // A headset was connected or woken up mid-call; switch to it.
                                userDisabledBluetooth = false;
                                userChoseSpeaker = false;
                                commRecoveryCount = 0;
                                AudioManager current = activeAudioManager;
                                if (current != null) {
                                    routeToBluetoothIfAvailable(current);
                                    scheduleBluetoothRetries();
                                }
                            }
                        }

                        @Override
                        public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
                            if (!inCallSession || !LineSettings.fixBluetoothAudio() || removedDevices == null) {
                                return;
                            }
                            boolean btRemoved = false;
                            for (AudioDeviceInfo dev : removedDevices) {
                                if (dev != null && isBluetoothCommType(dev.getType())) {
                                    btRemoved = true;
                                    break;
                                }
                            }
                            AudioManager current = activeAudioManager;
                            if (btRemoved && current != null && !hasConnectedBluetoothDevice(current)) {
                                cancelBluetoothRetries();
                                releaseBluetoothCallRoute(current);
                            }
                        }
                    };
                }
                try {
                    am.registerAudioDeviceCallback(deviceCallback, MAIN_HANDLER);
                    deviceCallbackRegistered = true;
                } catch (Throwable ignored) {
                }
            }
        }
        if (Build.VERSION.SDK_INT >= 31) {
            Api31.registerCommListener(am);
        }
    }

    private static void unregisterCallCallbacks(AudioManager am) {
        synchronized (LOCK) {
            if (deviceCallbackRegistered && deviceCallback != null) {
                try {
                    am.unregisterAudioDeviceCallback(deviceCallback);
                } catch (Throwable ignored) {
                }
                deviceCallbackRegistered = false;
            }
        }
        if (Build.VERSION.SDK_INT >= 31) {
            Api31.unregisterCommListener(am);
        }
    }

    private static void requestBluetoothPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < 31 || permissionPrompted) return;
        Context context = appContext != null ? appContext : LineSettings.application();
        if (context == null) return;
        try {
            if (context.checkSelfPermission(BLUETOOTH_CONNECT_PERMISSION)
                    == PackageManager.PERMISSION_GRANTED) {
                return;
            }
        } catch (Throwable ignored) {
            return;
        }
        permissionPrompted = true;
        MAIN_HANDLER.post(() -> {
            Activity activity = resumedActivity.get();
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
            try {
                activity.requestPermissions(
                        new String[]{BLUETOOTH_CONNECT_PERMISSION},
                        REQUEST_BLUETOOTH_CONNECT
                );
            } catch (Throwable ignored) {
            }
        });
    }

    static void onUnexpectedEarpieceDrop() {
        if (!inCallSession || userChoseSpeaker || userDisabledBluetooth) return;
        if (!LineSettings.fixBluetoothAudio()) return;
        int attempt;
        synchronized (LOCK) {
            if (commRecoveryCount >= 3) return;
            commRecoveryCount++;
            attempt = commRecoveryCount;
        }
        MAIN_HANDLER.postDelayed(ACQUIRE_RETRY_1, 200L * attempt);
    }

    private static final class Api31 {
        private static final Executor MAIN_EXECUTOR = MAIN_HANDLER::post;
        private static AudioManager.OnCommunicationDeviceChangedListener commListener;
        private static boolean commListenerRegistered;

        static AudioDeviceInfo findBestBluetoothDevice(AudioManager am) {
            try {
                List<AudioDeviceInfo> devices = am.getAvailableCommunicationDevices();
                AudioDeviceInfo best = null;
                int bestScore = 0;
                for (AudioDeviceInfo info : devices) {
                    if (info == null) continue;
                    int score = bluetoothPriority(info.getType());
                    if (score > bestScore) {
                        best = info;
                        bestScore = score;
                    }
                }
                return best;
            } catch (Throwable ignored) {
                return null;
            }
        }

        static boolean isBluetoothActive(AudioManager am) {
            try {
                AudioDeviceInfo current = am.getCommunicationDevice();
                return current != null && isBluetoothCommType(current.getType());
            } catch (Throwable ignored) {
                return false;
            }
        }

        static boolean isWiredHeadsetActive(AudioManager am) {
            try {
                AudioDeviceInfo current = am.getCommunicationDevice();
                return current != null && isWiredHeadsetType(current.getType());
            } catch (Throwable ignored) {
                return false;
            }
        }

        static boolean routeToBluetooth(AudioManager am, boolean allowLegacyScoFallback) {
            AudioDeviceInfo bt = findBestBluetoothDevice(am);
            if (bt == null) return false;
            try {
                if (am.isSpeakerphoneOn()) {
                    am.setSpeakerphoneOn(false);
                }
                AudioDeviceInfo current = am.getCommunicationDevice();
                if (current != null && current.getId() == bt.getId()) {
                    return true;
                }
                boolean ok = am.setCommunicationDevice(bt);
                if (ok) return true;
                if (allowLegacyScoFallback && bt.getType() == TYPE_BLUETOOTH_SCO) {
                    am.startBluetoothSco();
                    am.setBluetoothScoOn(true);
                    return true;
                }
            } catch (Throwable ignored) {
            }
            return false;
        }

        static void routeToSpeaker(AudioManager am) {
            try {
                List<AudioDeviceInfo> devices = am.getAvailableCommunicationDevices();
                for (AudioDeviceInfo info : devices) {
                    if (info != null && info.getType() == TYPE_BUILTIN_SPEAKER) {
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
                if (current != null && isBluetoothCommType(current.getType())) {
                    am.clearCommunicationDevice();
                }
            } catch (Throwable ignored) {
            }
        }

        static void clearIfSpeakerActive(AudioManager am) {
            try {
                AudioDeviceInfo current = am.getCommunicationDevice();
                if (current != null && current.getType() == TYPE_BUILTIN_SPEAKER) {
                    am.clearCommunicationDevice();
                }
            } catch (Throwable ignored) {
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

        static void registerCommListener(AudioManager am) {
            synchronized (LOCK) {
                if (commListenerRegistered) return;
                if (commListener == null) {
                    commListener = device -> {
                        if (device != null && device.getType() == TYPE_BUILTIN_EARPIECE) {
                            AudioManager current = activeAudioManager;
                            if (current != null && findBestBluetoothDevice(current) != null) {
                                onUnexpectedEarpieceDrop();
                            }
                        }
                    };
                }
                try {
                    am.addOnCommunicationDeviceChangedListener(MAIN_EXECUTOR, commListener);
                    commListenerRegistered = true;
                } catch (Throwable ignored) {
                }
            }
        }

        static void unregisterCommListener(AudioManager am) {
            synchronized (LOCK) {
                if (!commListenerRegistered || commListener == null) return;
                try {
                    am.removeOnCommunicationDeviceChangedListener(commListener);
                } catch (Throwable ignored) {
                }
                commListenerRegistered = false;
            }
        }
    }
}
