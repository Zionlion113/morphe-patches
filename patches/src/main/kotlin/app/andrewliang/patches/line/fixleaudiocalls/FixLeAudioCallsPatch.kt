package app.andrewliang.patches.line.fixleaudiocalls

import app.andrewliang.patches.line.shared.lineSettingsExtensionPatch
import app.andrewliang.patches.line.shared.markLineSettingIncluded
import app.andrewliang.patches.shared.Constants.COMPATIBILITY_LINE
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val EXTENSION = "Lapp/andrewliang/extension/LeAudioBridge;"
private const val TELECOM_EXTENSION = "Lapp/andrewliang/extension/LeAudioTelecomBridge;"
private const val EXTENSION_PREFIX = "Lapp/andrewliang/extension/"
private const val AUDIO_MANAGER = "Landroid/media/AudioManager;"
private const val AUDIO_DEVICE_INFO = "Landroid/media/AudioDeviceInfo;"
private const val AUDIO_DEVICE_ARRAY = "[Landroid/media/AudioDeviceInfo;"
private const val LIST = "Ljava/util/List;"
private const val COLLECTION = "Ljava/util/Collection;"
private const val BLUETOOTH_ADAPTER = "Landroid/bluetooth/BluetoothAdapter;"
private const val BLUETOOTH_HEADSET = "Landroid/bluetooth/BluetoothHeadset;"
private const val BLUETOOTH_DEVICE = "Landroid/bluetooth/BluetoothDevice;"
private const val CALL_AUDIO_STATE = "Landroid/telecom/CallAudioState;"
private const val TELECOM_CONNECTION = "Landroid/telecom/Connection;"
private const val TELECOM_MANAGER = "Landroid/telecom/TelecomManager;"
private const val CALL_ATTRIBUTES = "Landroid/telecom/CallAttributes;"
private const val CALL_CONTROL = "Landroid/telecom/CallControl;"
private const val CALL_ENDPOINT = "Landroid/telecom/CallEndpoint;"
private const val CALL_CONTROL_CALLBACK = "Landroid/telecom/CallControlCallback;"
private const val CALL_EVENT_CALLBACK = "Landroid/telecom/CallEventCallback;"
private const val DISCONNECT_CAUSE = "Landroid/telecom/DisconnectCause;"
private const val OUTCOME_RECEIVER = "Landroid/os/OutcomeReceiver;"
private const val COMM_LISTENER = "Landroid/media/AudioManager\$OnCommunicationDeviceChangedListener;"
private const val EXECUTOR = "Ljava/util/concurrent/Executor;"
private const val CONTEXT = "Landroid/content/Context;"
private const val RECEIVER = "Landroid/content/BroadcastReceiver;"
private const val FILTER = "Landroid/content/IntentFilter;"
private const val STRING = "Ljava/lang/String;"
private const val HANDLER = "Landroid/os/Handler;"
private const val INTENT = "Landroid/content/Intent;"

private val CONTEXT_OWNERS = setOf(
    "Landroid/content/Context;",
    "Landroid/app/Application;",
    "Landroid/content/ContextWrapper;",
    "Landroid/app/Activity;",
    "Landroid/app/Service;",
)

@Suppress("unused")
val fixLeAudioCallsPatch = bytecodePatch(
    name = "[Call] Fix LE Audio Bluetooth calls",
    description = "Keeps Bluetooth LE Audio headsets connected during LINE voice and video calls by bridging " +
        "LINE's Classic HFP / SCO selection onto the active LE Audio headset.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_LINE)

    dependsOn(lineSettingsExtensionPatch)

    execute {
        val connectionOwners = mutableSetOf(TELECOM_CONNECTION)
        classDefForEach { classDef ->
            if (classDef.superclass == TELECOM_CONNECTION) {
                connectionOwners += classDef.type
            }
        }

        val targetClasses = mutableSetOf<String>()
        classDefForEach { classDef ->
            if (classDef.type.startsWith(EXTENSION_PREFIX)) {
                return@classDefForEach
            }
            if (classDef.methods.any { it.callsLeAudioBridgeTargets(connectionOwners) }) {
                targetClasses += classDef.type
            }
        }

        var replacedSites = 0
        targetClasses.forEach { type ->
            mutableClassDefBy(type).methods.forEach { method ->
                replacedSites += method.rerouteLeAudioBridgeCalls(connectionOwners)
            }
        }
        if (replacedSites == 0) {
            throw PatchException("No AudioManager SCO sites found in LINE")
        }

        markLineSettingIncluded("fixLeAudioCalls")
    }
}

private fun Instruction.leAudioBridgeTarget(connectionOwners: Set<String>): String? {
    if (opcode != Opcode.INVOKE_VIRTUAL && opcode != Opcode.INVOKE_VIRTUAL_RANGE) return null
    val ref = (this as? ReferenceInstruction)?.reference as? MethodReference ?: return null
    val params = ref.parameterTypes.joinToString("")

    if (ref.definingClass == TELECOM_MANAGER) {
        if (ref.name == "addCall" &&
            params == "$CALL_ATTRIBUTES$EXECUTOR$OUTCOME_RECEIVER$CALL_CONTROL_CALLBACK$CALL_EVENT_CALLBACK" &&
            ref.returnType == "V"
        ) {
            return "$TELECOM_EXTENSION->addCall(" +
                "$TELECOM_MANAGER$CALL_ATTRIBUTES$EXECUTOR$OUTCOME_RECEIVER$CALL_CONTROL_CALLBACK$CALL_EVENT_CALLBACK" +
                ")V"
        }
        return null
    }

    if (ref.definingClass == CALL_CONTROL) {
        return when {
            ref.name == "answer" &&
                params == "I$EXECUTOR$OUTCOME_RECEIVER" &&
                ref.returnType == "V" ->
                "$TELECOM_EXTENSION->answer(${CALL_CONTROL}I$EXECUTOR$OUTCOME_RECEIVER)V"

            ref.name == "setActive" &&
                params == "$EXECUTOR$OUTCOME_RECEIVER" &&
                ref.returnType == "V" ->
                "$TELECOM_EXTENSION->setActive($CALL_CONTROL$EXECUTOR$OUTCOME_RECEIVER)V"

            ref.name == "disconnect" &&
                params == "$DISCONNECT_CAUSE$EXECUTOR$OUTCOME_RECEIVER" &&
                ref.returnType == "V" ->
                "$TELECOM_EXTENSION->disconnect($CALL_CONTROL$DISCONNECT_CAUSE$EXECUTOR$OUTCOME_RECEIVER)V"

            ref.name == "requestCallEndpointChange" &&
                params == "$CALL_ENDPOINT$EXECUTOR$OUTCOME_RECEIVER" &&
                ref.returnType == "V" ->
                "$TELECOM_EXTENSION->requestCallEndpointChange($CALL_CONTROL$CALL_ENDPOINT$EXECUTOR$OUTCOME_RECEIVER)V"

            else -> null
        }
    }

    if (ref.definingClass == BLUETOOTH_ADAPTER) {
        if (ref.name == "getProfileConnectionState" && params == "I" && ref.returnType == "I") {
            return "$EXTENSION->getProfileConnectionState(${BLUETOOTH_ADAPTER}I)I"
        }
        return null
    }

    if (ref.definingClass == BLUETOOTH_HEADSET) {
        return when {
            ref.name == "getConnectedDevices" && params.isEmpty() && ref.returnType == LIST ->
                "$EXTENSION->getConnectedDevices($BLUETOOTH_HEADSET)$LIST"

            ref.name == "getConnectionState" && params == BLUETOOTH_DEVICE && ref.returnType == "I" ->
                "$EXTENSION->getConnectionState($BLUETOOTH_HEADSET$BLUETOOTH_DEVICE)I"

            ref.name == "isAudioConnected" && params == BLUETOOTH_DEVICE && ref.returnType == "Z" ->
                "$EXTENSION->isAudioConnected($BLUETOOTH_HEADSET$BLUETOOTH_DEVICE)Z"

            else -> null
        }
    }

    if (ref.definingClass == CALL_AUDIO_STATE) {
        if (ref.name == "getSupportedBluetoothDevices" && params.isEmpty() && ref.returnType == COLLECTION) {
            return "$EXTENSION->getSupportedBluetoothDevices($CALL_AUDIO_STATE)$COLLECTION"
        }
        return null
    }

    if (ref.definingClass in connectionOwners) {
        if (ref.name == "requestBluetoothAudio" && params == BLUETOOTH_DEVICE && ref.returnType == "V") {
            return "$EXTENSION->requestBluetoothAudio($TELECOM_CONNECTION$BLUETOOTH_DEVICE)V"
        }
        return null
    }

    if (ref.definingClass == AUDIO_MANAGER) {
        return when {
            ref.name == "getDevices" && params == "I" && ref.returnType == AUDIO_DEVICE_ARRAY ->
                "$EXTENSION->getDevices(${AUDIO_MANAGER}I)$AUDIO_DEVICE_ARRAY"

            ref.name == "getAvailableCommunicationDevices" && params.isEmpty() && ref.returnType == LIST ->
                "$EXTENSION->getAvailableCommunicationDevices($AUDIO_MANAGER)$LIST"

            ref.name == "startBluetoothSco" && params.isEmpty() && ref.returnType == "V" ->
                "$EXTENSION->startBluetoothSco($AUDIO_MANAGER)V"

            ref.name == "stopBluetoothSco" && params.isEmpty() && ref.returnType == "V" ->
                "$EXTENSION->stopBluetoothSco($AUDIO_MANAGER)V"

            ref.name == "setBluetoothScoOn" && params == "Z" && ref.returnType == "V" ->
                "$EXTENSION->setBluetoothScoOn(${AUDIO_MANAGER}Z)V"

            ref.name == "isBluetoothScoOn" && params.isEmpty() && ref.returnType == "Z" ->
                "$EXTENSION->isBluetoothScoOn($AUDIO_MANAGER)Z"

            ref.name == "setCommunicationDevice" &&
                params == AUDIO_DEVICE_INFO &&
                ref.returnType == "Z" ->
                "$EXTENSION->setCommunicationDevice($AUDIO_MANAGER$AUDIO_DEVICE_INFO)Z"

            ref.name == "getCommunicationDevice" &&
                params.isEmpty() &&
                ref.returnType == AUDIO_DEVICE_INFO ->
                "$EXTENSION->getCommunicationDevice($AUDIO_MANAGER)$AUDIO_DEVICE_INFO"

            ref.name == "clearCommunicationDevice" && params.isEmpty() && ref.returnType == "V" ->
                "$EXTENSION->clearCommunicationDevice($AUDIO_MANAGER)V"

            ref.name == "addOnCommunicationDeviceChangedListener" &&
                params == "$EXECUTOR$COMM_LISTENER" &&
                ref.returnType == "V" ->
                "$EXTENSION->addOnCommunicationDeviceChangedListener($AUDIO_MANAGER$EXECUTOR$COMM_LISTENER)V"

            ref.name == "removeOnCommunicationDeviceChangedListener" &&
                params == COMM_LISTENER &&
                ref.returnType == "V" ->
                "$EXTENSION->removeOnCommunicationDeviceChangedListener($AUDIO_MANAGER$COMM_LISTENER)V"

            ref.name == "setSpeakerphoneOn" && params == "Z" && ref.returnType == "V" ->
                "$EXTENSION->setSpeakerphoneOn(${AUDIO_MANAGER}Z)V"

            ref.name == "setMode" && params == "I" && ref.returnType == "V" ->
                "$EXTENSION->setMode(${AUDIO_MANAGER}I)V"

            else -> null
        }
    }

    if (ref.definingClass in CONTEXT_OWNERS) {
        return when {
            ref.name == "registerReceiver" && params == "$RECEIVER$FILTER" && ref.returnType == INTENT ->
                "$EXTENSION->registerReceiver($CONTEXT$RECEIVER$FILTER)$INTENT"

            ref.name == "registerReceiver" && params == "$RECEIVER${FILTER}I" && ref.returnType == INTENT ->
                "$EXTENSION->registerReceiver($CONTEXT$RECEIVER${FILTER}I)$INTENT"

            ref.name == "registerReceiver" &&
                params == "$RECEIVER$FILTER$STRING$HANDLER" &&
                ref.returnType == INTENT ->
                "$EXTENSION->registerReceiver($CONTEXT$RECEIVER$FILTER$STRING$HANDLER)$INTENT"

            ref.name == "registerReceiver" &&
                params == "$RECEIVER$FILTER$STRING${HANDLER}I" &&
                ref.returnType == INTENT ->
                "$EXTENSION->registerReceiver($CONTEXT$RECEIVER$FILTER$STRING${HANDLER}I)$INTENT"

            ref.name == "unregisterReceiver" && params == RECEIVER && ref.returnType == "V" ->
                "$EXTENSION->unregisterReceiver($CONTEXT$RECEIVER)V"

            else -> null
        }
    }

    return null
}

private fun Method.callsLeAudioBridgeTargets(connectionOwners: Set<String>): Boolean =
    implementation?.instructions?.any { it.leAudioBridgeTarget(connectionOwners) != null } == true

private fun MutableMethod.rerouteLeAudioBridgeCalls(connectionOwners: Set<String>): Int {
    if (name == "registerReceiver" || name == "unregisterReceiver") return 0
    val sites = (implementation ?: return 0).instructions.withIndex()
        .mapNotNull { (index, instruction) ->
            val target = instruction.leAudioBridgeTarget(connectionOwners) ?: return@mapNotNull null
            Triple(index, instruction, target)
        }
    var count = 0
    sites.asReversed().forEach { (index, instruction, target) ->
        val replacement = when (instruction) {
            is RegisterRangeInstruction -> {
                val endReg = instruction.startRegister + instruction.registerCount - 1
                "invoke-static/range { v${instruction.startRegister} .. v$endReg }, $target"
            }

            is FiveRegisterInstruction -> {
                val regs = buildList {
                    if (instruction.registerCount >= 1) add("v${instruction.registerC}")
                    if (instruction.registerCount >= 2) add("v${instruction.registerD}")
                    if (instruction.registerCount >= 3) add("v${instruction.registerE}")
                    if (instruction.registerCount >= 4) add("v${instruction.registerF}")
                    if (instruction.registerCount >= 5) add("v${instruction.registerG}")
                }.joinToString(", ")
                "invoke-static { $regs }, $target"
            }

            else -> return@forEach
        }
        replaceInstruction(index, replacement)
        count++
    }
    return count
}
