package app.andrewliang.patches.line.skipcustomsplash

import app.andrewliang.patches.line.shared.lineSettingsExtensionPatch
import app.andrewliang.patches.line.shared.markLineSettingIncluded
import app.andrewliang.patches.line.shared.readLineSetting
import app.andrewliang.patches.shared.Constants.COMPATIBILITY_LINE
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter

internal object CustomSplashCheckFingerprint : Fingerprint(
    definingClass = "Ljp/naver/line/android/customsplash/CustomSplashViewModel;",
    returnType = "Ljava/lang/Object;",
    filters = listOf(
        fieldAccess(
            definingClass = "Ljava/lang/Boolean;",
            name = "FALSE",
            opcode = Opcode.SGET_OBJECT,
        ),
    ),
    custom = { method, _ -> method.parameterTypes.size == 1 },
)

@Suppress("unused")
val skipCustomSplashPatch = bytecodePatch(
    name = "[General] Skip custom splash",
    description = "Skips LINE's extra promotional splash screen after Android's launch screen.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_LINE)

    dependsOn(lineSettingsExtensionPatch)

    execute {
        var patched = false

        CustomSplashCheckFingerprint.methodOrNull?.let { method ->
            val owner = mutableClassDefBy(method.definingClass)
            patched = injectSkipCustomSplash(owner, method)
        }

        if (!patched) {
            val viewModelTypes = mutableListOf<String>()
            classDefForEach { classDef ->
                if (classDef.type.endsWith("/CustomSplashViewModel;")) {
                    viewModelTypes += classDef.type
                }
            }
            for (vmType in viewModelTypes) {
                val vmClass = mutableClassDefByOrNull(vmType) ?: continue
                val vmPrefix = "${vmType.removeSuffix(";")}\$"
                val candidates = vmClass.methods.filter { method ->
                    !AccessFlags.STATIC.isSet(method.accessFlags) &&
                        method.name != "<init>" &&
                        method.returnType == "Ljava/lang/Object;" &&
                        method.parameterTypes.isNotEmpty() &&
                        (method.returnsBoxedBoolean() || method.delegatesToBooleanLambda(vmPrefix) { classDefByOrNull(it) })
                }
                val target = candidates.singleOrNull() ?: continue
                if (injectSkipCustomSplash(vmClass, target)) {
                    patched = true
                    break
                }
            }
        }

        // LINE 26.19.0 refactored or removed CustomSplashViewModel; skip cleanly when absent.
        if (patched) {
            markLineSettingIncluded("skipCustomSplash")
        }
    }
}

private fun injectSkipCustomSplash(owner: MutableClass, method: MutableMethod): Boolean {
    val impl = method.implementation ?: return false
    val paramTypes = method.parameterTypes.map { it.toString() }
    val isStatic = AccessFlags.STATIC.isSet(method.accessFlags)
    val ins = (if (isStatic) 0 else 1) + paramTypes.sumOf { if (it == "J" || it == "D") 2 else 1 }
    val locals = impl.registerCount - ins

    if (locals >= 1) {
        method.addInstructionsWithLabels(
            0,
            readLineSetting("skipCustomSplash", "v0") +
                """
                    if-eqz v0, :stock
                    sget-object v0, Ljava/lang/Boolean;->FALSE:Ljava/lang/Boolean;
                    return-object v0
                """,
            ExternalLabel("stock", method.getInstruction(0)),
        )
        return true
    }

    val backupName = "${method.name}\$morphe"
    val immutableParams = paramTypes.map { ImmutableMethodParameter(it, null, null) }
    val backupFlags = AccessFlags.PRIVATE.value or (if (isStatic) AccessFlags.STATIC.value else 0)
    val backupMethod = MutableMethod(
        ImmutableMethod(
            owner.type,
            backupName,
            immutableParams,
            method.returnType,
            backupFlags,
            null,
            null,
            impl,
        ),
    )
    val wrapper = MutableMethod(
        ImmutableMethod(
            owner.type,
            method.name,
            immutableParams,
            method.returnType,
            method.accessFlags,
            null,
            null,
            MutableMethodImplementation(ins + 1),
        ),
    )
    val descriptor = paramTypes.joinToString("")
    val invokeOp = if (isStatic) "invoke-static/range" else "invoke-direct/range"
    wrapper.addInstructions(
        0,
        """
            $invokeOp { v1 .. v$ins }, ${owner.type}->$backupName($descriptor)Ljava/lang/Object;
            move-result-object v0
            return-object v0
        """,
    )
    wrapper.addInstructionsWithLabels(
        0,
        readLineSetting("skipCustomSplash", "v0") +
            """
                if-eqz v0, :stock
                sget-object v0, Ljava/lang/Boolean;->FALSE:Ljava/lang/Boolean;
                return-object v0
            """,
        ExternalLabel("stock", wrapper.getInstruction(0)),
    )
    owner.methods.remove(method)
    owner.methods.add(backupMethod)
    owner.methods.add(wrapper)
    return true
}

private fun Method.returnsBoxedBoolean(): Boolean {
    val instructions = implementation?.instructions ?: return false
    val booleanRegs = HashSet<Int>()
    var pendingBooleanMoveResult = false

    for (inst in instructions) {
        when (inst.opcode) {
            Opcode.SGET_OBJECT -> {
                pendingBooleanMoveResult = false
                val reg = (inst as? OneRegisterInstruction)?.registerA ?: continue
                val field = (inst as? ReferenceInstruction)?.reference as? FieldReference
                if (field?.definingClass == "Ljava/lang/Boolean;" &&
                    (field.name == "FALSE" || field.name == "TRUE")
                ) {
                    booleanRegs.add(reg)
                } else {
                    booleanRegs.remove(reg)
                }
            }

            Opcode.INVOKE_STATIC,
            Opcode.INVOKE_STATIC_RANGE,
            Opcode.INVOKE_VIRTUAL,
            Opcode.INVOKE_VIRTUAL_RANGE,
            Opcode.INVOKE_DIRECT,
            Opcode.INVOKE_DIRECT_RANGE,
            Opcode.INVOKE_INTERFACE,
            Opcode.INVOKE_INTERFACE_RANGE,
            -> {
                val ref = (inst as? ReferenceInstruction)?.reference as? MethodReference
                pendingBooleanMoveResult = ref?.returnType == "Ljava/lang/Boolean;"
            }

            Opcode.MOVE_RESULT_OBJECT -> {
                val reg = (inst as? OneRegisterInstruction)?.registerA ?: continue
                if (pendingBooleanMoveResult) {
                    booleanRegs.add(reg)
                } else {
                    booleanRegs.remove(reg)
                }
                pendingBooleanMoveResult = false
            }

            Opcode.RETURN_OBJECT -> {
                pendingBooleanMoveResult = false
                val reg = (inst as? OneRegisterInstruction)?.registerA ?: continue
                if (reg in booleanRegs) return true
            }

            else -> {
                pendingBooleanMoveResult = false
            }
        }
    }
    return false
}

private fun Method.delegatesToBooleanLambda(
    innerPrefix: String,
    resolveClass: (String) -> com.android.tools.smali.dexlib2.iface.ClassDef?,
): Boolean {
    val instructions = implementation?.instructions ?: return false
    for (inst in instructions) {
        if (inst.opcode != Opcode.NEW_INSTANCE) continue
        val type = ((inst as? ReferenceInstruction)?.reference as? TypeReference)?.type ?: continue
        if (!type.startsWith(innerPrefix)) continue
        val innerClass = resolveClass(type) ?: continue
        if (innerClass.methods.any { it.returnType == "Ljava/lang/Object;" && it.returnsBoxedBoolean() }) {
            return true
        }
    }
    return false
}
