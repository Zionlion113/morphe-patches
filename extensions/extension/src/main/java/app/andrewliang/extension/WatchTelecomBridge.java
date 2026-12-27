package app.andrewliang.extension;

import android.media.AudioDeviceInfo;
import android.os.Handler;
import android.os.Looper;
import android.os.OutcomeReceiver;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.telecom.CallAttributes;
import android.telecom.CallControl;
import android.telecom.CallControlCallback;
import android.telecom.CallEndpoint;
import android.telecom.CallEventCallback;
import android.telecom.CallException;
import android.telecom.Connection;
import android.telecom.DisconnectCause;
import android.telecom.TelecomManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/**
 * Android 14+ Telecom bridge that hides smartwatch {@link CallEndpoint}s from LINE and steers
 * active Telecom calls back to earbuds or the phone whenever Telecom routes to a watch.
 */
public final class WatchTelecomBridge {

    private static final int AUDIO_TYPE_EARPIECE = 1;
    private static final int AUDIO_TYPE_SPEAKER = 2;
    private static final int AUDIO_TYPE_WIRED_HEADSET = 3;
    private static final int AUDIO_TYPE_WIRED_HEADPHONES = 4;
    private static final int AUDIO_TYPE_BLUETOOTH_SCO = 7;
    private static final int AUDIO_TYPE_USB_HEADSET = 22;
    private static final int AUDIO_TYPE_HEARING_AID = 23;
    private static final int AUDIO_TYPE_BLE_HEADSET = 26;
    private static final int AUDIO_TYPE_BLE_SPEAKER = 27;

    private static final long STEER_COOLDOWN_MS = 200L;
    private static final int MAX_STEER_ATTEMPTS = 12;

    private static final CopyOnWriteArrayList<TelecomSession> SESSIONS = new CopyOnWriteArrayList<>();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final Executor DIRECT_EXECUTOR = Runnable::run;

    static {
        WatchCallBlocker.setTelecomController(new WatchCallBlocker.TelecomController() {
            @Override
            public boolean hasActiveCall() {
                return findLatestSession() != null;
            }

            @Override
            public void onAudioDeviceSelected(AudioDeviceInfo device) {
                TelecomSession session = findLatestSession();
                if (session == null || device == null) return;
                int mapped = mapAudioTypeToEndpointType(device.getType());
                if (mapped != 0) {
                    session.lastUserEndpointType = mapped;
                }
            }
        });
    }

    private WatchTelecomBridge() {}

    private static final class TelecomSession {
        final Executor callExecutor;
        final boolean isVideoCall;
        volatile CallControl callControl;
        volatile List<CallEndpoint> rawEndpoints = Collections.emptyList();
        volatile CallEndpoint rawCurrentEndpoint;
        volatile int lastUserEndpointType;
        volatile boolean firstClientRequestSeen;
        volatile boolean deliveredEndpointToClient;
        volatile long lastSteerMs;
        volatile int steerCount;
        volatile boolean steerRetryPosted;
        volatile boolean closed;

        TelecomSession(Executor callExecutor, boolean isVideoCall) {
            this.callExecutor = callExecutor != null ? callExecutor : DIRECT_EXECUTOR;
            this.isVideoCall = isVideoCall;
        }
    }

    static boolean isCurrentEndpointWatch(Connection conn) {
        if (conn == null) return false;
        try {
            return isWatchCallEndpoint(conn.getCurrentCallEndpoint());
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean isWatchCallEndpoint(CallEndpoint endpoint) {
        if (endpoint == null || endpoint.getEndpointType() != CallEndpoint.TYPE_BLUETOOTH) {
            return false;
        }
        CharSequence name = endpoint.getEndpointName();
        return name != null && WatchCallBlocker.isWatchEndpointName(name.toString());
    }

    public static void addCall(
            TelecomManager tm,
            CallAttributes attrs,
            Executor executor,
            OutcomeReceiver<CallControl, CallException> outcome,
            CallControlCallback controlCallback,
            CallEventCallback eventCallback
    ) {
        if (tm == null) return;
        if (!LineSettings.blockWatchCalls()) {
            tm.addCall(attrs, executor, outcome, controlCallback, eventCallback);
            return;
        }

        boolean isVideo = attrs != null && attrs.getCallType() == CallAttributes.VIDEO_CALL;
        final TelecomSession session = new TelecomSession(executor, isVideo);
        SESSIONS.add(session);

        OutcomeReceiver<CallControl, CallException> wrappedOutcome =
                new OutcomeReceiver<CallControl, CallException>() {
                    @Override
                    public void onResult(CallControl control) {
                        session.callControl = control;
                        steerOffWatchIfNeeded(session);
                        if (outcome != null) {
                            outcome.onResult(control);
                        }
                    }

                    @Override
                    public void onError(CallException error) {
                        closeSession(session);
                        if (outcome != null) {
                            outcome.onError(error);
                        }
                    }
                };

        CallControlCallback wrappedControl = new CallControlCallback() {
            @Override
            public void onSetActive(Consumer<Boolean> wasCompleted) {
                schedulePostTransitionVerify(session);
                if (controlCallback != null) {
                    controlCallback.onSetActive(wasCompleted);
                } else if (wasCompleted != null) {
                    wasCompleted.accept(Boolean.TRUE);
                }
            }

            @Override
            public void onSetInactive(Consumer<Boolean> wasCompleted) {
                if (controlCallback != null) {
                    controlCallback.onSetInactive(wasCompleted);
                } else if (wasCompleted != null) {
                    wasCompleted.accept(Boolean.TRUE);
                }
            }

            @Override
            public void onAnswer(int videoState, Consumer<Boolean> wasCompleted) {
                schedulePostTransitionVerify(session);
                if (controlCallback != null) {
                    controlCallback.onAnswer(videoState, wasCompleted);
                } else if (wasCompleted != null) {
                    wasCompleted.accept(Boolean.TRUE);
                }
            }

            @Override
            public void onDisconnect(DisconnectCause disconnectCause, Consumer<Boolean> wasCompleted) {
                closeSession(session);
                if (controlCallback != null) {
                    controlCallback.onDisconnect(disconnectCause, wasCompleted);
                } else if (wasCompleted != null) {
                    wasCompleted.accept(Boolean.TRUE);
                }
            }

            @Override
            public void onCallStreamingStarted(Consumer<Boolean> wasCompleted) {
                if (controlCallback != null) {
                    controlCallback.onCallStreamingStarted(wasCompleted);
                } else if (wasCompleted != null) {
                    wasCompleted.accept(Boolean.TRUE);
                }
            }
        };

        CallEventCallback wrappedEvents = new CallEventCallback() {
            @Override
            public void onCallEndpointChanged(CallEndpoint newEndpoint) {
                session.rawCurrentEndpoint = newEndpoint;
                if (LineSettings.blockWatchCalls() && isWatchCallEndpoint(newEndpoint)) {
                    steerOffWatchIfNeeded(session);
                    deliverFallbackEndpointIfPending(session, eventCallback);
                    return;
                }
                session.steerCount = 0;
                session.deliveredEndpointToClient = true;
                if (eventCallback != null) {
                    eventCallback.onCallEndpointChanged(newEndpoint);
                }
            }

            @Override
            public void onAvailableCallEndpointsChanged(List<CallEndpoint> endpoints) {
                List<CallEndpoint> copy = endpoints != null
                        ? new ArrayList<>(endpoints)
                        : Collections.emptyList();
                session.rawEndpoints = copy;
                if (!LineSettings.blockWatchCalls()) {
                    if (eventCallback != null) {
                        eventCallback.onAvailableCallEndpointsChanged(endpoints);
                    }
                    return;
                }
                steerOffWatchIfNeeded(session);
                ArrayList<CallEndpoint> filtered = new ArrayList<>(copy.size());
                for (CallEndpoint ep : copy) {
                    if (ep != null && !isWatchCallEndpoint(ep)) {
                        filtered.add(ep);
                    }
                }
                if (eventCallback != null) {
                    eventCallback.onAvailableCallEndpointsChanged(filtered);
                }
                if (isWatchCallEndpoint(session.rawCurrentEndpoint)) {
                    deliverFallbackEndpointIfPending(session, eventCallback);
                }
            }

            @Override
            public void onMuteStateChanged(boolean isMuted) {
                if (eventCallback != null) {
                    eventCallback.onMuteStateChanged(isMuted);
                }
            }

            @Override
            public void onCallStreamingFailed(int reason) {
                if (eventCallback != null) {
                    eventCallback.onCallStreamingFailed(reason);
                }
            }

            @Override
            public void onEvent(String event, android.os.Bundle extras) {
                if (eventCallback != null) {
                    eventCallback.onEvent(event, extras);
                }
            }
        };

        tm.addCall(attrs, executor, wrappedOutcome, wrappedControl, wrappedEvents);
    }

    public static void answer(
            CallControl control,
            int videoState,
            Executor executor,
            OutcomeReceiver<Void, CallException> callback
    ) {
        if (control == null) return;
        final TelecomSession session = findSession(control);
        if (session == null || !LineSettings.blockWatchCalls()) {
            control.answer(videoState, executor, callback);
            return;
        }
        control.answer(videoState, executor, new OutcomeReceiver<Void, CallException>() {
            @Override
            public void onResult(Void result) {
                schedulePostTransitionVerify(session);
                if (callback != null) {
                    callback.onResult(result);
                }
            }

            @Override
            public void onError(CallException error) {
                if (callback != null) {
                    callback.onError(error);
                }
            }
        });
    }

    public static void setActive(
            CallControl control,
            Executor executor,
            OutcomeReceiver<Void, CallException> callback
    ) {
        if (control == null) return;
        final TelecomSession session = findSession(control);
        if (session == null || !LineSettings.blockWatchCalls()) {
            control.setActive(executor, callback);
            return;
        }
        control.setActive(executor, new OutcomeReceiver<Void, CallException>() {
            @Override
            public void onResult(Void result) {
                schedulePostTransitionVerify(session);
                if (callback != null) {
                    callback.onResult(result);
                }
            }

            @Override
            public void onError(CallException error) {
                if (callback != null) {
                    callback.onError(error);
                }
            }
        });
    }

    public static void disconnect(
            CallControl control,
            DisconnectCause cause,
            Executor executor,
            OutcomeReceiver<Void, CallException> callback
    ) {
        if (control == null) return;
        TelecomSession session = findSession(control);
        if (session != null) {
            closeSession(session);
        }
        control.disconnect(cause, executor, callback);
    }

    public static void requestCallEndpointChange(
            CallControl control,
            CallEndpoint requested,
            Executor executor,
            OutcomeReceiver<Void, CallException> callback
    ) {
        if (control == null) return;
        if (!LineSettings.blockWatchCalls() || requested == null) {
            control.requestCallEndpointChange(requested, executor, callback);
            return;
        }

        TelecomSession session = findSession(control);
        if (session == null) {
            if (isWatchCallEndpoint(requested)) {
                completeSuccess(executor, callback);
                return;
            }
            control.requestCallEndpointChange(requested, executor, callback);
            return;
        }

        boolean isFirstRequest = !session.firstClientRequestSeen;
        session.firstClientRequestSeen = true;

        if (isFirstRequest
                && requested.getEndpointType() == CallEndpoint.TYPE_BLUETOOTH
                && (session.lastUserEndpointType == CallEndpoint.TYPE_EARPIECE
                || session.lastUserEndpointType == CallEndpoint.TYPE_SPEAKER)) {
            completeSuccess(executor, callback);
            return;
        }

        if (!isFirstRequest && !isWatchCallEndpoint(requested)) {
            session.lastUserEndpointType = requested.getEndpointType();
        }

        CallEndpoint target;
        if (isWatchCallEndpoint(requested)) {
            target = choosePreferredNonWatchEndpoint(session);
            if (target == null) {
                completeSuccess(executor, callback);
                return;
            }
        } else {
            target = resolveEndpoint(session, requested);
        }

        if (sameEndpoint(session.rawCurrentEndpoint, target)) {
            completeSuccess(executor, callback);
            return;
        }

        control.requestCallEndpointChange(target, executor, callback);
    }

    private static void deliverFallbackEndpointIfPending(
            TelecomSession session,
            CallEventCallback eventCallback
    ) {
        if (session.deliveredEndpointToClient || eventCallback == null) {
            return;
        }
        CallEndpoint fallback = choosePreferredNonWatchEndpoint(session);
        if (fallback != null) {
            session.deliveredEndpointToClient = true;
            eventCallback.onCallEndpointChanged(fallback);
        }
    }

    private static void schedulePostTransitionVerify(TelecomSession session) {
        if (session == null || session.closed || !LineSettings.blockWatchCalls()) {
            return;
        }
        session.steerCount = 0;
        steerOffWatchIfNeeded(session);
        MAIN_HANDLER.postDelayed(() -> steerOffWatchIfNeeded(session), 200L);
        MAIN_HANDLER.postDelayed(() -> steerOffWatchIfNeeded(session), 650L);
    }

    private static void steerOffWatchIfNeeded(TelecomSession session) {
        if (session == null || session.closed || !LineSettings.blockWatchCalls()) {
            return;
        }
        CallControl control = session.callControl;
        if (control == null || !isWatchCallEndpoint(session.rawCurrentEndpoint)) {
            return;
        }
        if (session.steerCount >= MAX_STEER_ATTEMPTS) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        long elapsed = now - session.lastSteerMs;
        if (elapsed < STEER_COOLDOWN_MS) {
            if (!session.steerRetryPosted) {
                session.steerRetryPosted = true;
                long delay = Math.max(25L, STEER_COOLDOWN_MS - elapsed + 15L);
                MAIN_HANDLER.postDelayed(() -> {
                    session.steerRetryPosted = false;
                    steerOffWatchIfNeeded(session);
                }, delay);
            }
            return;
        }
        CallEndpoint target = choosePreferredNonWatchEndpoint(session);
        if (target == null) {
            return;
        }
        session.lastSteerMs = now;
        session.steerCount++;
        try {
            control.requestCallEndpointChange(
                    target,
                    session.callExecutor,
                    new OutcomeReceiver<Void, CallException>() {
                        @Override
                        public void onResult(Void result) {}

                        @Override
                        public void onError(CallException error) {}
                    }
            );
        } catch (Throwable ignored) {
        }
    }

    private static CallEndpoint choosePreferredNonWatchEndpoint(TelecomSession session) {
        List<CallEndpoint> endpoints = session.rawEndpoints;
        if (endpoints == null || endpoints.isEmpty()) {
            return null;
        }

        int userType = session.lastUserEndpointType;
        if (userType == CallEndpoint.TYPE_EARPIECE
                || userType == CallEndpoint.TYPE_SPEAKER
                || userType == CallEndpoint.TYPE_WIRED_HEADSET) {
            CallEndpoint byUser = findByType(endpoints, userType);
            if (byUser != null) {
                return byUser;
            }
        }

        String preferredBtName = WatchCallBlocker.preferredNonWatchBluetoothName();
        if (!preferredBtName.isEmpty()) {
            for (CallEndpoint ep : endpoints) {
                if (ep == null
                        || ep.getEndpointType() != CallEndpoint.TYPE_BLUETOOTH
                        || isWatchCallEndpoint(ep)) {
                    continue;
                }
                CharSequence epName = ep.getEndpointName();
                if (epName != null && preferredBtName.equalsIgnoreCase(epName.toString().trim())) {
                    return ep;
                }
            }
        }

        for (CallEndpoint ep : endpoints) {
            if (ep != null
                    && ep.getEndpointType() == CallEndpoint.TYPE_BLUETOOTH
                    && !isWatchCallEndpoint(ep)) {
                return ep;
            }
        }

        CallEndpoint wired = findByType(endpoints, CallEndpoint.TYPE_WIRED_HEADSET);
        if (wired != null) {
            return wired;
        }

        int primaryPhone = session.isVideoCall
                ? CallEndpoint.TYPE_SPEAKER
                : CallEndpoint.TYPE_EARPIECE;
        int secondaryPhone = session.isVideoCall
                ? CallEndpoint.TYPE_EARPIECE
                : CallEndpoint.TYPE_SPEAKER;

        CallEndpoint primary = findByType(endpoints, primaryPhone);
        if (primary != null) {
            return primary;
        }
        CallEndpoint secondary = findByType(endpoints, secondaryPhone);
        if (secondary != null) {
            return secondary;
        }

        for (CallEndpoint ep : endpoints) {
            if (ep != null && !isWatchCallEndpoint(ep)) {
                return ep;
            }
        }
        return null;
    }

    private static CallEndpoint findByType(List<CallEndpoint> endpoints, int type) {
        for (CallEndpoint ep : endpoints) {
            if (ep != null && ep.getEndpointType() == type && !isWatchCallEndpoint(ep)) {
                return ep;
            }
        }
        return null;
    }

    private static CallEndpoint resolveEndpoint(TelecomSession session, CallEndpoint requested) {
        List<CallEndpoint> endpoints = session.rawEndpoints;
        if (endpoints == null || endpoints.isEmpty()) {
            return requested;
        }
        ParcelUuid reqId = requested.getIdentifier();
        if (reqId != null) {
            for (CallEndpoint ep : endpoints) {
                if (ep != null && !isWatchCallEndpoint(ep) && reqId.equals(ep.getIdentifier())) {
                    return ep;
                }
            }
        }
        int reqType = requested.getEndpointType();
        String reqName = requested.getEndpointName() != null
                ? requested.getEndpointName().toString().trim()
                : "";
        if (!reqName.isEmpty()) {
            for (CallEndpoint ep : endpoints) {
                if (ep == null || ep.getEndpointType() != reqType || isWatchCallEndpoint(ep)) {
                    continue;
                }
                CharSequence name = ep.getEndpointName();
                if (name != null && reqName.equalsIgnoreCase(name.toString().trim())) {
                    return ep;
                }
            }
        }
        CallEndpoint byType = findByType(endpoints, reqType);
        return byType != null ? byType : requested;
    }

    private static boolean sameEndpoint(CallEndpoint a, CallEndpoint b) {
        if (a == null || b == null) return false;
        if (a.getEndpointType() != b.getEndpointType()) return false;
        ParcelUuid idA = a.getIdentifier();
        ParcelUuid idB = b.getIdentifier();
        if (idA != null && idB != null) {
            return idA.equals(idB);
        }
        String nameA = a.getEndpointName() != null ? a.getEndpointName().toString().trim() : "";
        String nameB = b.getEndpointName() != null ? b.getEndpointName().toString().trim() : "";
        return Objects.equals(nameA, nameB);
    }

    private static void completeSuccess(
            Executor executor,
            OutcomeReceiver<Void, CallException> callback
    ) {
        if (callback == null) return;
        Executor exec = executor != null ? executor : DIRECT_EXECUTOR;
        try {
            exec.execute(() -> callback.onResult(null));
        } catch (Throwable ignored) {
            callback.onResult(null);
        }
    }

    private static int mapAudioTypeToEndpointType(int audioType) {
        switch (audioType) {
            case AUDIO_TYPE_EARPIECE:
                return CallEndpoint.TYPE_EARPIECE;
            case AUDIO_TYPE_SPEAKER:
                return CallEndpoint.TYPE_SPEAKER;
            case AUDIO_TYPE_WIRED_HEADSET:
            case AUDIO_TYPE_WIRED_HEADPHONES:
            case AUDIO_TYPE_USB_HEADSET:
                return CallEndpoint.TYPE_WIRED_HEADSET;
            case AUDIO_TYPE_BLUETOOTH_SCO:
            case AUDIO_TYPE_HEARING_AID:
            case AUDIO_TYPE_BLE_HEADSET:
            case AUDIO_TYPE_BLE_SPEAKER:
                return CallEndpoint.TYPE_BLUETOOTH;
            default:
                return 0;
        }
    }

    private static TelecomSession findSession(CallControl control) {
        if (control == null) return null;
        for (int i = SESSIONS.size() - 1; i >= 0; i--) {
            TelecomSession s = SESSIONS.get(i);
            if (!s.closed && Objects.equals(s.callControl, control)) {
                return s;
            }
        }
        return findLatestSession();
    }

    private static TelecomSession findLatestSession() {
        for (int i = SESSIONS.size() - 1; i >= 0; i--) {
            TelecomSession s = SESSIONS.get(i);
            if (!s.closed) {
                return s;
            }
        }
        return null;
    }

    private static void closeSession(TelecomSession session) {
        session.closed = true;
        SESSIONS.remove(session);
    }
}
