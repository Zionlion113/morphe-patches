package app.andrewliang.extension;

import android.media.AudioDeviceInfo;
import android.os.Bundle;
import android.os.OutcomeReceiver;
import android.os.ParcelUuid;
import android.telecom.CallAttributes;
import android.telecom.CallControl;
import android.telecom.CallControlCallback;
import android.telecom.CallEndpoint;
import android.telecom.CallEventCallback;
import android.telecom.CallException;
import android.telecom.DisconnectCause;
import android.telecom.TelecomManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/**
 * Keeps Android 14+ Telecom calls on Bluetooth earbuds when a smartwatch is also connected.
 *
 * <p>This class lives in its own file because {@link CallControl} and {@link CallEndpoint} exist
 * only on API 34 and newer. Devices on API 30 to 33 never load this class.
 */
public final class LeAudioTelecomBridge {

    private static final int AUDIO_TYPE_BUILTIN_EARPIECE = 1;
    private static final int AUDIO_TYPE_BUILTIN_SPEAKER = 2;
    private static final int AUDIO_TYPE_WIRED_HEADSET = 3;
    private static final int AUDIO_TYPE_WIRED_HEADPHONES = 4;
    private static final int AUDIO_TYPE_BLUETOOTH_SCO = 7;
    private static final int AUDIO_TYPE_USB_DEVICE = 11;
    private static final int AUDIO_TYPE_USB_ACCESSORY = 12;
    private static final int AUDIO_TYPE_USB_HEADSET = 22;
    private static final int AUDIO_TYPE_HEARING_AID = 23;
    private static final int AUDIO_TYPE_BLE_HEADSET = 26;
    private static final int AUDIO_TYPE_BLE_SPEAKER = 27;

    private static final Executor DIRECT_EXECUTOR = Runnable::run;

    private static final OutcomeReceiver<Void, CallException> NOOP_RECEIVER =
            new OutcomeReceiver<Void, CallException>() {
                @Override
                public void onResult(Void result) {}
            };

    private static volatile TelecomSession activeSession;

    static {
        LeAudioBridge.setTelecomController(new LeAudioBridge.TelecomController() {
            @Override
            public boolean hasActiveCall() {
                TelecomSession session = activeSession;
                return session != null && !session.closed;
            }

            @Override
            public boolean isWatchSelectedByUser() {
                TelecomSession session = activeSession;
                return session != null && !session.closed && session.watchSelectedByUser;
            }

            @Override
            public void onAudioDeviceSelected(AudioDeviceInfo device) {
                syncFromAudioDevice(device);
            }
        });
    }

    private LeAudioTelecomBridge() {}

    private static final class TelecomSession {
        final Executor callExecutor;
        volatile CallControl callControl;
        volatile List<CallEndpoint> availableEndpoints = Collections.emptyList();
        volatile CallEndpoint currentEndpoint;
        volatile ParcelUuid lastAppRequestedWatchId;
        volatile int lastAndromedaEndpointType;
        volatile boolean firstClientEndpointRequestSeen;
        volatile boolean callActive;
        volatile boolean watchSelectedByUser;
        volatile boolean closed;

        TelecomSession(Executor callExecutor) {
            this.callExecutor = callExecutor != null ? callExecutor : DIRECT_EXECUTOR;
        }
    }

    public static void addCall(
            TelecomManager tm,
            CallAttributes attrs,
            Executor executor,
            OutcomeReceiver<CallControl, CallException> outcomeReceiver,
            CallControlCallback controlCallback,
            CallEventCallback eventCallback
    ) {
        if (tm == null) return;
        if (!LineSettings.fixLeAudioCalls()) {
            tm.addCall(attrs, executor, outcomeReceiver, controlCallback, eventCallback);
            return;
        }

        final TelecomSession session = new TelecomSession(executor);
        activeSession = session;

        OutcomeReceiver<CallControl, CallException> wrappedOutcome =
                new OutcomeReceiver<CallControl, CallException>() {
                    @Override
                    public void onResult(CallControl control) {
                        session.callControl = control;
                        steerOffInitialWatchIfNeeded(session);
                        if (outcomeReceiver != null) {
                            outcomeReceiver.onResult(control);
                        }
                    }

                    @Override
                    public void onError(CallException error) {
                        closeSession(session);
                        if (outcomeReceiver != null) {
                            outcomeReceiver.onError(error);
                        }
                    }
                };

        CallControlCallback wrappedControl = new CallControlCallback() {
            @Override
            public void onSetActive(Consumer<Boolean> wasCompleted) {
                session.callActive = true;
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
                session.callActive = true;
                if (controlCallback != null) {
                    controlCallback.onAnswer(videoState, wasCompleted);
                } else if (wasCompleted != null) {
                    wasCompleted.accept(Boolean.TRUE);
                }
            }

            @Override
            public void onDisconnect(DisconnectCause cause, Consumer<Boolean> wasCompleted) {
                closeSession(session);
                if (controlCallback != null) {
                    controlCallback.onDisconnect(cause, wasCompleted);
                } else if (wasCompleted != null) {
                    wasCompleted.accept(Boolean.TRUE);
                }
            }

            @Override
            public void onCallStreamingStarted(Consumer<Boolean> wasCompleted) {
                if (controlCallback != null) {
                    controlCallback.onCallStreamingStarted(wasCompleted);
                } else if (wasCompleted != null) {
                    wasCompleted.accept(Boolean.FALSE);
                }
            }
        };

        CallEventCallback wrappedEvents = new CallEventCallback() {
            @Override
            public void onCallEndpointChanged(CallEndpoint newEndpoint) {
                if (newEndpoint != null && LineSettings.fixLeAudioCalls() && !session.closed) {
                    CallEndpoint prev = session.currentEndpoint;
                    session.currentEndpoint = newEndpoint;
                    if (isWatchCallEndpoint(newEndpoint)) {
                        boolean requestedByApp = Objects.equals(
                                newEndpoint.getIdentifier(),
                                session.lastAppRequestedWatchId
                        );
                        boolean prevWasNonWatchBt = prev != null
                                && prev.getEndpointType() == CallEndpoint.TYPE_BLUETOOTH
                                && !isWatchCallEndpoint(prev);
                        boolean switchedDuringActiveCall = session.callActive
                                && prev != null
                                && !isWatchCallEndpoint(prev);
                        if (!requestedByApp && (prevWasNonWatchBt || switchedDuringActiveCall)) {
                            // The user switched to the watch from Wear OS or the system call chip.
                            session.watchSelectedByUser = true;
                        } else if (!session.watchSelectedByUser) {
                            steerOffInitialWatchIfNeeded(session);
                        }
                    } else {
                        session.watchSelectedByUser = false;
                        session.lastAppRequestedWatchId = null;
                    }
                }
                if (eventCallback != null) {
                    eventCallback.onCallEndpointChanged(newEndpoint);
                }
            }

            @Override
            public void onAvailableCallEndpointsChanged(List<CallEndpoint> endpoints) {
                if (endpoints != null) {
                    session.availableEndpoints = new ArrayList<>(endpoints);
                    if (LineSettings.fixLeAudioCalls() && !session.closed && !session.watchSelectedByUser) {
                        steerOffInitialWatchIfNeeded(session);
                    }
                }
                if (eventCallback != null) {
                    eventCallback.onAvailableCallEndpointsChanged(endpoints);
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
            public void onEvent(String event, Bundle extras) {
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
        TelecomSession session = sessionFor(control);
        if (session != null) {
            session.callActive = true;
        }
        control.answer(videoState, executor, callback);
    }

    public static void setActive(
            CallControl control,
            Executor executor,
            OutcomeReceiver<Void, CallException> callback
    ) {
        if (control == null) return;
        TelecomSession session = sessionFor(control);
        if (session != null) {
            session.callActive = true;
        }
        control.setActive(executor, callback);
    }

    public static void disconnect(
            CallControl control,
            DisconnectCause cause,
            Executor executor,
            OutcomeReceiver<Void, CallException> callback
    ) {
        if (control == null) return;
        TelecomSession session = sessionFor(control);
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
        if (!LineSettings.fixLeAudioCalls() || requested == null) {
            control.requestCallEndpointChange(requested, executor, callback);
            return;
        }

        TelecomSession session = sessionFor(control);
        if (session == null || session.closed) {
            control.requestCallEndpointChange(requested, executor, callback);
            return;
        }

        boolean isFirstRequest = !session.firstClientEndpointRequestSeen;
        session.firstClientEndpointRequestSeen = true;

        int requestedType = requested.getEndpointType();
        if (isFirstRequest
                && requestedType == CallEndpoint.TYPE_BLUETOOTH
                && (session.lastAndromedaEndpointType == CallEndpoint.TYPE_EARPIECE
                || session.lastAndromedaEndpointType == CallEndpoint.TYPE_SPEAKER)) {
            // Skip Core-Telecom's delayed starting-endpoint switch if the user already chose handset or speaker.
            completeSuccess(executor, callback);
            return;
        }

        CallEndpoint target = requested;
        if (requestedType == CallEndpoint.TYPE_BLUETOOTH) {
            CallEndpoint nonWatchBt = findNonWatchBluetoothEndpoint(session.availableEndpoints, null);
            if (isWatchCallEndpoint(requested) && nonWatchBt != null) {
                if (!session.watchSelectedByUser) {
                    target = nonWatchBt;
                } else {
                    target = resolveEndpoint(session.availableEndpoints, requested);
                }
            } else {
                target = resolveEndpoint(session.availableEndpoints, requested);
            }
            if (isWatchCallEndpoint(target)) {
                session.lastAppRequestedWatchId = target.getIdentifier();
            }
        } else {
            session.watchSelectedByUser = false;
            session.lastAppRequestedWatchId = null;
            target = resolveEndpoint(session.availableEndpoints, requested);
        }

        if (sameCallEndpoint(session.currentEndpoint, target)) {
            completeSuccess(executor, callback);
            return;
        }

        control.requestCallEndpointChange(target, executor, callback);
    }

    private static void syncFromAudioDevice(AudioDeviceInfo device) {
        TelecomSession session = activeSession;
        if (session == null || session.closed || device == null) return;

        int desiredType = endpointTypeForAudioDevice(device.getType());
        if (desiredType == 0) return;
        session.lastAndromedaEndpointType = desiredType;

        if (desiredType != CallEndpoint.TYPE_BLUETOOTH) {
            session.watchSelectedByUser = false;
            session.lastAppRequestedWatchId = null;
        } else if (session.watchSelectedByUser) {
            return;
        }

        // Before LINE's endpoint flow starts (during Core-Telecom's 2-second startup delay), apply
        // explicit route changes directly so switching to handset or speaker has no delay.
        if (session.firstClientEndpointRequestSeen) {
            return;
        }
        CallControl control = session.callControl;
        if (control == null) return;

        CallEndpoint matched;
        if (desiredType == CallEndpoint.TYPE_BLUETOOTH) {
            String preferredName = safeProductName(device);
            matched = findNonWatchBluetoothEndpoint(session.availableEndpoints, preferredName);
            if (matched == null) {
                matched = findEndpointByType(session.availableEndpoints, CallEndpoint.TYPE_BLUETOOTH);
            }
        } else {
            matched = findEndpointByType(session.availableEndpoints, desiredType);
        }
        if (matched == null || sameCallEndpoint(session.currentEndpoint, matched)) {
            return;
        }
        if (isWatchCallEndpoint(matched)) {
            session.lastAppRequestedWatchId = matched.getIdentifier();
        }
        try {
            control.requestCallEndpointChange(matched, session.callExecutor, NOOP_RECEIVER);
        } catch (Throwable ignored) {
        }
    }

    private static void steerOffInitialWatchIfNeeded(TelecomSession session) {
        if (session == null || session.closed || session.watchSelectedByUser) return;
        CallControl control = session.callControl;
        CallEndpoint current = session.currentEndpoint;
        if (control == null || current == null || !isWatchCallEndpoint(current)) return;
        CallEndpoint nonWatchBt = findNonWatchBluetoothEndpoint(session.availableEndpoints, null);
        if (nonWatchBt == null) return;
        try {
            control.requestCallEndpointChange(nonWatchBt, session.callExecutor, NOOP_RECEIVER);
        } catch (Throwable ignored) {
        }
    }

    private static TelecomSession sessionFor(CallControl control) {
        TelecomSession session = activeSession;
        if (session == null || session.closed) return null;
        CallControl activeControl = session.callControl;
        if (activeControl == null || activeControl == control) {
            return session;
        }
        return null;
    }

    private static void closeSession(TelecomSession session) {
        if (session == null) return;
        session.closed = true;
        if (activeSession == session) {
            activeSession = null;
        }
    }

    private static void completeSuccess(Executor executor, OutcomeReceiver<Void, CallException> callback) {
        if (callback == null) return;
        Executor exec = executor != null ? executor : DIRECT_EXECUTOR;
        try {
            exec.execute(() -> callback.onResult(null));
        } catch (Throwable ignored) {
            try {
                callback.onResult(null);
            } catch (Throwable ignoredInner) {
            }
        }
    }

    private static boolean isWatchCallEndpoint(CallEndpoint endpoint) {
        if (endpoint == null || endpoint.getEndpointType() != CallEndpoint.TYPE_BLUETOOTH) {
            return false;
        }
        String name = safeEndpointName(endpoint);
        return LeAudioBridge.isWatchEndpointName(name);
    }

    private static CallEndpoint findNonWatchBluetoothEndpoint(
            List<CallEndpoint> endpoints,
            String preferredName
    ) {
        if (endpoints == null || endpoints.isEmpty()) return null;
        CallEndpoint firstNonWatch = null;
        for (CallEndpoint ep : endpoints) {
            if (ep == null || ep.getEndpointType() != CallEndpoint.TYPE_BLUETOOTH) continue;
            if (isWatchCallEndpoint(ep)) continue;
            if (firstNonWatch == null) {
                firstNonWatch = ep;
            }
            if (preferredName != null && !preferredName.isEmpty()
                    && preferredName.equalsIgnoreCase(safeEndpointName(ep))) {
                return ep;
            }
        }
        return firstNonWatch;
    }

    private static CallEndpoint findEndpointByType(List<CallEndpoint> endpoints, int type) {
        if (endpoints == null || endpoints.isEmpty()) return null;
        for (CallEndpoint ep : endpoints) {
            if (ep != null && ep.getEndpointType() == type) {
                return ep;
            }
        }
        return null;
    }

    private static CallEndpoint resolveEndpoint(List<CallEndpoint> endpoints, CallEndpoint requested) {
        if (endpoints == null || endpoints.isEmpty() || requested == null) return requested;
        for (CallEndpoint ep : endpoints) {
            if (ep != null && Objects.equals(ep.getIdentifier(), requested.getIdentifier())) {
                return ep;
            }
        }
        int reqType = requested.getEndpointType();
        String reqName = safeEndpointName(requested);
        for (CallEndpoint ep : endpoints) {
            if (ep == null || ep.getEndpointType() != reqType) continue;
            if (reqType != CallEndpoint.TYPE_BLUETOOTH || reqName.equalsIgnoreCase(safeEndpointName(ep))) {
                return ep;
            }
        }
        return requested;
    }

    private static boolean sameCallEndpoint(CallEndpoint a, CallEndpoint b) {
        if (a == null || b == null) return false;
        if (a.getEndpointType() != b.getEndpointType()) return false;
        if (Objects.equals(a.getIdentifier(), b.getIdentifier())) {
            return true;
        }
        if (a.getEndpointType() != CallEndpoint.TYPE_BLUETOOTH) {
            return true;
        }
        String nameA = safeEndpointName(a);
        String nameB = safeEndpointName(b);
        return !nameA.isEmpty() && nameA.equalsIgnoreCase(nameB);
    }

    private static int endpointTypeForAudioDevice(int audioDeviceType) {
        switch (audioDeviceType) {
            case AUDIO_TYPE_BUILTIN_EARPIECE:
                return CallEndpoint.TYPE_EARPIECE;
            case AUDIO_TYPE_BUILTIN_SPEAKER:
                return CallEndpoint.TYPE_SPEAKER;
            case AUDIO_TYPE_WIRED_HEADSET:
            case AUDIO_TYPE_WIRED_HEADPHONES:
            case AUDIO_TYPE_USB_DEVICE:
            case AUDIO_TYPE_USB_ACCESSORY:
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

    private static String safeEndpointName(CallEndpoint endpoint) {
        if (endpoint == null) return "";
        try {
            CharSequence cs = endpoint.getEndpointName();
            return cs != null ? cs.toString().trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String safeProductName(AudioDeviceInfo device) {
        if (device == null) return "";
        try {
            CharSequence cs = device.getProductName();
            return cs != null ? cs.toString().trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }
}
