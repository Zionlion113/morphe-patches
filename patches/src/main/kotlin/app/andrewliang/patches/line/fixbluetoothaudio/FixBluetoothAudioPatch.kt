package app.andrewliang.patches.line.fixbluetoothaudio

import app.andrewliang.patches.line.shared.LineApplicationOnCreateFingerprint
import app.andrewliang.patches.line.shared.lineSettingsExtensionPatch
import app.andrewliang.patches.line.shared.markLineSettingIncluded
import app.andrewliang.patches.shared.Constants.COMPATIBILITY_LINE
import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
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

private const val EXTENSION = "Lapp/andrewliang/extension/BluetoothAudioFix;"
private const val EXTENSION_PREFIX = "Lapp/andrewliang/extension/"
private const val AUDIO_MANAGER = "Landroid/media/AudioManager;"

@Suppress("unused")
val fixBluetoothAudioPatch = bytecodePatch(
    name = "[Call] Fix Bluetooth call audio",
    description = "Routes voice and video calls to Bluetooth and LE Audio headsets when a call starts or a " +
        "headset connects mid-call, and clears hands-free call mode after hangup.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_LINE)

    dependsOn(lineSettingsExtensionPatch)

    execute {
        LineApplicationOnCreateFingerprint.method.addInstruction(
            0,
            "invoke-static { p0 }, $EXTENSION->init(Landroid/app/Application;)V",
        )

        val audioCallers = mutableSetOf<String>()
        classDefForEach { classDef ->
            if (classDef.type.startsWith(EXTENSION_PREFIX)) return@classDefForEach
            if (classDef.methods.any { it.callsAudioManagerRouting() }) {
                audioCallers += classDef.type
            }
        }

        var replacedSites = 0
        audioCallers.forEach { type ->
            mutableClassDefBy(type).methods.forEach { method ->
                replacedSites += method.rerouteAudioManagerCalls()
            }
        }
        if (replacedSites == 0) {
            throw PatchException("No AudioManager call-routing sites found in LINE")
        }

        markLineSettingIncluded("fixBluetoothAudio")
    }
}

private fun Instruction.audioManagerTarget(): String? {
    if (opcode != Opcode.INVOKE_VIRTUAL && opcode != Opcode.INVOKE_VIRTUAL_RANGE) return null
    val ref = (this as? ReferenceInstruction)?.reference as? MethodReference ?: return null
    if (ref.definingClass != AUDIO_MANAGER) return null
    val params = ref.parameterTypes.joinToString("")
    return when {
        ref.name == "setMode" && params == "I" && ref.returnType == "V" ->
            "$EXTENSION->setMode(${AUDIO_MANAGER}I)V"

        ref.name == "startBluetoothSco" && params.isEmpty() && ref.returnType == "V" ->
            "$EXTENSION->startBluetoothSco($AUDIO_MANAGER)V"

        ref.name == "stopBluetoothSco" && params.isEmpty() && ref.returnType == "V" ->
            "$EXTENSION->stopBluetoothSco($AUDIO_MANAGER)V"

        ref.name == "setBluetoothScoOn" && params == "Z" && ref.returnType == "V" ->
            "$EXTENSION->setBluetoothScoOn(${AUDIO_MANAGER}Z)V"

        ref.name == "setSpeakerphoneOn" && params == "Z" && ref.returnType == "V" ->
            "$EXTENSION->setSpeakerphoneOn(${AUDIO_MANAGER}Z)V"

        ref.name == "isBluetoothScoOn" && params.isEmpty() && ref.returnType == "Z" ->
            "$EXTENSION->isBluetoothScoOn($AUDIO_MANAGER)Z"

        ref.name == "setCommunicationDevice" &&
            params == "Landroid/media/AudioDeviceInfo;" &&
            ref.returnType == "Z" ->
            "$EXTENSION->setCommunicationDevice(${AUDIO_MANAGER}Landroid/media/AudioDeviceInfo;)Z"

        ref.name == "clearCommunicationDevice" && params.isEmpty() && ref.returnType == "V" ->
            "$EXTENSION->clearCommunicationDevice($AUDIO_MANAGER)V"

        else -> null
    }
}

private fun Method.callsAudioManagerRouting(): Boolean =
    implementation?.instructions?.any { it.audioManagerTarget() != null } == true

private fun MutableMethod.rerouteAudioManagerCalls(): Int {
    val sites = (implementation ?: return 0).instructions.withIndex()
        .mapNotNull { (index, instruction) ->
            val target = instruction.audioManagerTarget() ?: return@mapNotNull null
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
