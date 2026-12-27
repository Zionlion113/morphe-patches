package app.andrewliang.patches.line.blockwatchcalls

import app.andrewliang.patches.line.shared.lineSettingsExtensionPatch
import app.andrewliang.patches.line.shared.markLineSettingIncluded
import app.andrewliang.patches.shared.Constants.COMPATIBILITY_LINE
import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter

private const val EXTENSION_PREFIX = "Lapp/andrewliang/extension/"
private const val BLOCKER = "Lapp/andrewliang/extension/WatchCallBlocker;"
private const val BRIDGE = "Lapp/andrewliang/extension/WatchTelecomBridge;"
private const val CONNECTION = "Landroid/telecom/Connection;"
private const val ADD_CALL_SIG =
    "Landroid/telecom/TelecomManager;->addCall(" +
        "Landroid/telecom/CallAttributes;" +
        "Ljava/util/concurrent/Executor;" +
        "Landroid/os/OutcomeReceiver;" +
        "Landroid/telecom/CallControlCallback;" +
        "Landroid/telecom/CallEventCallback;)V"

/**
 * Stops LINE voice and video calls from sending audio to a connected smartwatch.
 *
 * LINE picks the first Bluetooth endpoint in its Telecom list (`ep7/b.c`) and puts Classic
 * Bluetooth SCO (`7`) ahead of LE Audio (`26`) in Andromeda (`andromeda/audio/o`). When a
 * hands-free smartwatch such as Pixel Watch connects, LINE selects the watch instead of earbuds.
 *
 * The patch removes smartwatch devices from `BluetoothProfile.getConnectedDevices`, `AudioManager`
 * lists and callbacks, and Telecom `CallEndpoint` callbacks. It also moves active Telecom calls
 * off any watch endpoint.
 */
@Suppress("unused")
val blockWatchCallsPatch = bytecodePatch(
    name = "[Call] Block smartwatch call audio",
    description = "Stops LINE voice and video calls from sending audio to a connected smartwatch, " +
        "so calls stay on your earbuds or phone.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_LINE)

    dependsOn(lineSettingsExtensionPatch)

    execute {
        val connectionOwners = mutableSetOf(CONNECTION)
        val connectionSubclasses = mutableListOf<String>()
        classDefForEach { classDef ->
            if (!classDef.type.startsWith(EXTENSION_PREFIX) && classDef.superclass == CONNECTION) {
                connectionOwners += classDef.type
                connectionSubclasses += classDef.type
            }
        }

        val interfaceRewrites = mapOf(
            "Landroid/bluetooth/BluetoothProfile;->getConnectedDevices()Ljava/util/List;" to
                "$BLOCKER->getProfileConnectedDevices(Landroid/bluetooth/BluetoothProfile;)Ljava/util/List;",
        )

        val virtualRewrites = buildMap {
            put(
                ADD_CALL_SIG,
                "$BRIDGE->addCall(" +
                    "Landroid/telecom/TelecomManager;" +
                    "Landroid/telecom/CallAttributes;" +
                    "Ljava/util/concurrent/Executor;" +
                    "Landroid/os/OutcomeReceiver;" +
                    "Landroid/telecom/CallControlCallback;" +
                    "Landroid/telecom/CallEventCallback;)V",
            )
            put(
                "Landroid/telecom/CallControl;->requestCallEndpointChange(" +
                    "Landroid/telecom/CallEndpoint;" +
                    "Ljava/util/concurrent/Executor;" +
                    "Landroid/os/OutcomeReceiver;)V",
                "$BRIDGE->requestCallEndpointChange(" +
                    "Landroid/telecom/CallControl;" +
                    "Landroid/telecom/CallEndpoint;" +
                    "Ljava/util/concurrent/Executor;" +
                    "Landroid/os/OutcomeReceiver;)V",
            )
            put(
                "Landroid/telecom/CallControl;->answer(" +
                    "ILjava/util/concurrent/Executor;Landroid/os/OutcomeReceiver;)V",
                "$BRIDGE->answer(" +
                    "Landroid/telecom/CallControl;ILjava/util/concurrent/Executor;Landroid/os/OutcomeReceiver;)V",
            )
            put(
                "Landroid/telecom/CallControl;->setActive(" +
                    "Ljava/util/concurrent/Executor;Landroid/os/OutcomeReceiver;)V",
                "$BRIDGE->setActive(" +
                    "Landroid/telecom/CallControl;Ljava/util/concurrent/Executor;Landroid/os/OutcomeReceiver;)V",
            )
            put(
                "Landroid/telecom/CallControl;->disconnect(" +
                    "Landroid/telecom/DisconnectCause;" +
                    "Ljava/util/concurrent/Executor;" +
                    "Landroid/os/OutcomeReceiver;)V",
                "$BRIDGE->disconnect(" +
                    "Landroid/telecom/CallControl;" +
                    "Landroid/telecom/DisconnectCause;" +
                    "Ljava/util/concurrent/Executor;" +
                    "Landroid/os/OutcomeReceiver;)V",
            )
            put(
                "Landroid/bluetooth/BluetoothAdapter;->getProfileConnectionState(I)I",
                "$BLOCKER->getProfileConnectionState(Landroid/bluetooth/BluetoothAdapter;I)I",
            )
            put(
                "Landroid/bluetooth/BluetoothHeadset;->getConnectedDevices()Ljava/util/List;",
                "$BLOCKER->getHeadsetConnectedDevices(Landroid/bluetooth/BluetoothHeadset;)Ljava/util/List;",
            )
            put(
                "Landroid/bluetooth/BluetoothHeadset;->getConnectionState(Landroid/bluetooth/BluetoothDevice;)I",
                "$BLOCKER->getConnectionState(Landroid/bluetooth/BluetoothHeadset;Landroid/bluetooth/BluetoothDevice;)I",
            )
            put(
                "Landroid/bluetooth/BluetoothHeadset;->isAudioConnected(Landroid/bluetooth/BluetoothDevice;)Z",
                "$BLOCKER->isAudioConnected(Landroid/bluetooth/BluetoothHeadset;Landroid/bluetooth/BluetoothDevice;)Z",
            )
            put(
                "Landroid/telecom/CallAudioState;->getSupportedBluetoothDevices()Ljava/util/Collection;",
                "$BLOCKER->getSupportedBluetoothDevices(Landroid/telecom/CallAudioState;)Ljava/util/Collection;",
            )
            for (owner in connectionOwners) {
                put(
                    "$owner->requestBluetoothAudio(Landroid/bluetooth/BluetoothDevice;)V",
                    "$BLOCKER->requestBluetoothAudio(Landroid/telecom/Connection;Landroid/bluetooth/BluetoothDevice;)V",
                )
            }
            put(
                "Landroid/media/AudioManager;->getDevices(I)[Landroid/media/AudioDeviceInfo;",
                "$BLOCKER->getDevices(Landroid/media/AudioManager;I)[Landroid/media/AudioDeviceInfo;",
            )
            put(
                "Landroid/media/AudioManager;->getAvailableCommunicationDevices()Ljava/util/List;",
                "$BLOCKER->getAvailableCommunicationDevices(Landroid/media/AudioManager;)Ljava/util/List;",
            )
            put(
                "Landroid/media/AudioManager;->registerAudioDeviceCallback(" +
                    "Landroid/media/AudioDeviceCallback;Landroid/os/Handler;)V",
                "$BLOCKER->registerAudioDeviceCallback(" +
                    "Landroid/media/AudioManager;Landroid/media/AudioDeviceCallback;Landroid/os/Handler;)V",
            )
            put(
                "Landroid/media/AudioManager;->unregisterAudioDeviceCallback(" +
                    "Landroid/media/AudioDeviceCallback;)V",
                "$BLOCKER->unregisterAudioDeviceCallback(" +
                    "Landroid/media/AudioManager;Landroid/media/AudioDeviceCallback;)V",
            )
            put(
                "Landroid/media/AudioManager;->setCommunicationDevice(Landroid/media/AudioDeviceInfo;)Z",
                "$BLOCKER->setCommunicationDevice(Landroid/media/AudioManager;Landroid/media/AudioDeviceInfo;)Z",
            )
            put(
                "Landroid/media/AudioManager;->startBluetoothSco()V",
                "$BLOCKER->startBluetoothSco(Landroid/media/AudioManager;)V",
            )
            put(
                "Landroid/media/AudioManager;->setBluetoothScoOn(Z)V",
                "$BLOCKER->setBluetoothScoOn(Landroid/media/AudioManager;Z)V",
            )
            put(
                "Landroid/media/AudioManager;->isBluetoothScoOn()Z",
                "$BLOCKER->isBluetoothScoOn(Landroid/media/AudioManager;)Z",
            )
        }

        val classesToRewrite = mutableListOf<String>()
        classDefForEach { classDef ->
            if (classDef.type.startsWith(EXTENSION_PREFIX)) return@classDefForEach
            val hasMatch = classDef.methods.any { method ->
                method.implementation?.instructions?.any { insn ->
                    val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
                        ?: return@any false
                    val key = ref.toString()
                    when (insn.opcode) {
                        Opcode.INVOKE_VIRTUAL, Opcode.INVOKE_VIRTUAL_RANGE -> key in virtualRewrites
                        Opcode.INVOKE_INTERFACE, Opcode.INVOKE_INTERFACE_RANGE -> key in interfaceRewrites
                        else -> false
                    }
                } == true
            }
            if (hasMatch) {
                classesToRewrite += classDef.type
            }
        }

        var addCallRewrites = 0
        var totalRewrites = 0

        for (classType in classesToRewrite) {
            val mutableClass = mutableClassDefBy(classType)
            for (method in mutableClass.methods) {
                val instructions = method.implementation?.instructions?.toList() ?: continue
                for ((index, insn) in instructions.withIndex()) {
                    val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: continue
                    val key = ref.toString()
                    val target = when (insn.opcode) {
                        Opcode.INVOKE_VIRTUAL, Opcode.INVOKE_VIRTUAL_RANGE -> virtualRewrites[key]
                        Opcode.INVOKE_INTERFACE, Opcode.INVOKE_INTERFACE_RANGE -> interfaceRewrites[key]
                        else -> null
                    } ?: continue

                    val replacement = when (insn) {
                        is FiveRegisterInstruction -> {
                            val regs = listOf(
                                insn.registerC,
                                insn.registerD,
                                insn.registerE,
                                insn.registerF,
                                insn.registerG,
                            ).take(insn.registerCount).joinToString(", ") { "v$it" }
                            "invoke-static {$regs}, $target"
                        }

                        is RegisterRangeInstruction -> {
                            val start = insn.startRegister
                            val end = start + insn.registerCount - 1
                            "invoke-static/range {v$start .. v$end}, $target"
                        }

                        else -> continue
                    }

                    method.replaceInstruction(index, replacement)
                    totalRewrites++
                    if (key == ADD_CALL_SIG) {
                        addCallRewrites++
                    }
                }
            }
        }

        check(addCallRewrites > 0) { "could not find TelecomManager.addCall in LINE" }
        check(totalRewrites > 0) { "could not find audio or Telecom call sites in LINE" }

        for (owner in connectionSubclasses) {
            val mutableClass = mutableClassDefBy(owner)
            val existing = mutableClass.methods.firstOrNull { method ->
                method.name == "onCallAudioStateChanged" &&
                    method.returnType == "V" &&
                    method.parameterTypes.size == 1 &&
                    method.parameterTypes[0].toString() == "Landroid/telecom/CallAudioState;"
            }
            if (existing != null) {
                existing.addInstruction(
                    0,
                    "invoke-static/range {p0 .. p1}, " +
                        "$BLOCKER->onConnectionAudioStateChanged(" +
                        "Landroid/telecom/Connection;Landroid/telecom/CallAudioState;)V",
                )
            } else {
                val overrideMethod = MutableMethod(
                    ImmutableMethod(
                        owner,
                        "onCallAudioStateChanged",
                        listOf(ImmutableMethodParameter("Landroid/telecom/CallAudioState;", null, null)),
                        "V",
                        AccessFlags.PUBLIC.value,
                        null,
                        null,
                        MutableMethodImplementation(2),
                    ),
                )
                overrideMethod.addInstructions(
                    0,
                    """
                        invoke-static/range {p0 .. p1}, $BLOCKER->onConnectionAudioStateChanged(Landroid/telecom/Connection;Landroid/telecom/CallAudioState;)V
                        return-void
                    """,
                )
                mutableClass.methods.add(overrideMethod)
            }
        }

        markLineSettingIncluded("blockWatchCalls")
    }
}
