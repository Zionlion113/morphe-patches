package app.andrewliang.patches.line.blursystembars

import app.andrewliang.patches.line.shared.LineApplicationOnCreateFingerprint
import app.andrewliang.patches.line.shared.lineSettingsExtensionPatch
import app.andrewliang.patches.line.shared.markLineSettingIncluded
import app.andrewliang.patches.shared.Constants.COMPATIBILITY_LINE
import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter

private const val EXTENSION = "Lapp/andrewliang/extension/BlurBars;"
private const val PIXEL_EXT = "Lapp/andrewliang/extension/PixelNativeEnhancements;"
private const val EXTENSION_PREFIX = "Lapp/andrewliang/extension/"
private const val COMPOSE_THEME_PREFIX = "Lcom/linecorp/line/compose/theme/"
private const val COMPOSE_DRAW_PREFIX = "Landroidx/compose/ui/draw/"
private const val COMPOSE_LAYOUT_PREFIX = "Landroidx/compose/ui/layout/"

@Suppress("unused")
val blurSystemBarsPatch = bytecodePatch(
    name = "[General] Transparent system bars with blur",
    description = "Removes the theme color blocks behind the status bar and the gesture bar on every screen: " +
        "the theme artwork fills them, and the bottom tabs keep their theme. In chats, the background fills " +
        "the window, the header and the input bar stay on top, and messages blur out behind them. The input " +
        "box has smooth rounded corners. Battery Saver shows a dark fade instead of the blur.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_LINE)

    dependsOn(lineSettingsExtensionPatch)

    execute {
        LineApplicationOnCreateFingerprint.method.addInstruction(
            0,
            "invoke-static { p0 }, $EXTENSION->init(Landroid/app/Application;)V",
        )

        val edgeToEdge = EdgeToEdgeWindowFingerprint.method
        var replaced = 0
        edgeToEdge.implementation!!.instructions.toList().forEachIndexed { index, instruction ->
            if (instruction.opcode != Opcode.INVOKE_VIRTUAL &&
                instruction.opcode != Opcode.INVOKE_VIRTUAL_RANGE
            ) {
                return@forEachIndexed
            }
            val reference = (instruction as ReferenceInstruction).reference as MethodReference
            if (reference.definingClass != "Landroid/view/Window;") return@forEachIndexed
            if (reference.name != "setNavigationBarColor" && reference.name != "setStatusBarColor") {
                return@forEachIndexed
            }
            when (instruction) {
                is FiveRegisterInstruction -> edgeToEdge.replaceInstruction(
                    index,
                    "invoke-static { v${instruction.registerC}, v${instruction.registerD} }, " +
                        "$EXTENSION->${reference.name}(Landroid/view/Window;I)V",
                )

                is RegisterRangeInstruction -> {
                    val endReg = instruction.startRegister + instruction.registerCount - 1
                    edgeToEdge.replaceInstruction(
                        index,
                        "invoke-static/range { v${instruction.startRegister} .. v$endReg }, " +
                            "$EXTENSION->${reference.name}(Landroid/view/Window;I)V",
                    )
                }

                else -> return@forEachIndexed
            }
            replaced++
        }
        if (replaced != 2) {
            throw PatchException("Expected 2 bar color calls in the edge-to-edge helper, found $replaced")
        }

        val topBar = ComposeTopBarFingerprint.methodOrNull ?: findComposeTopBarMethod()
        if (topBar != null) {
            patchComposeTopBar(topBar)
        } else {
            patchComposeThemeBackgroundFallback()
        }

        ChatHistorySkinOnDrawFingerprint.methodOrNull?.let { skinOnDraw ->
            val skinOnDrawInstructions = skinOnDraw.implementation!!.instructions
            val superDraw = skinOnDrawInstructions.indexOfLast { instruction ->
                instruction.opcode == Opcode.INVOKE_SUPER &&
                    ((instruction as? ReferenceInstruction)?.reference as? MethodReference)?.name == "onDraw"
            }
            if (superDraw >= 0) {
                val superRef = (skinOnDrawInstructions[superDraw] as ReferenceInstruction).reference as MethodReference
                val p0High = skinOnDraw.implementation!!.registerCount - 2 > 15
                if (!p0High) {
                    skinOnDraw.replaceInstruction(
                        superDraw,
                        "invoke-static { p0 }, $EXTENSION->layoutChatSkin(Landroid/widget/ImageView;)V",
                    )
                    skinOnDraw.addInstruction(
                        superDraw + 1,
                        "invoke-super { p0, p1 }, ${superRef.definingClass}->${superRef.name}(${superRef.parameterTypes.joinToString("")})${superRef.returnType}",
                    )
                } else {
                    skinOnDraw.replaceInstruction(
                        superDraw,
                        "invoke-static/range { p0 .. p0 }, $EXTENSION->layoutChatSkin(Landroid/widget/ImageView;)V",
                    )
                    skinOnDraw.addInstruction(
                        superDraw + 1,
                        "invoke-super/range { p0 .. p1 }, ${superRef.definingClass}->${superRef.name}(${superRef.parameterTypes.joinToString("")})${superRef.returnType}",
                    )
                }
            }
        }

        ChatHistorySkinAreaFingerprint.methodOrNull?.let { skinArea ->
            val regCount = skinArea.implementation?.registerCount ?: 0
            if (regCount >= 2) {
                skinArea.addInstructionsWithLabels(
                    0,
                    """
                        invoke-static/range { p0 .. p0 }, $EXTENSION->chatSkinArea(Landroid/widget/ImageView;)Landroid/util/Size;
                        move-result-object v0
                        if-eqz v0, :morphe_skin_area
                        return-object v0
                    """,
                    ExternalLabel("morphe_skin_area", skinArea.getInstruction(0)),
                )
            }
        }

        ChatHistorySkinLayoutFingerprint.methodOrNull?.let { skinLayout ->
            val regCount = skinLayout.implementation?.registerCount ?: 0
            if (regCount >= 2) {
                skinLayout.addInstructionsWithLabels(
                    0,
                    """
                        invoke-static/range { p0 .. p0 }, $EXTENSION->prepareChatSkin(Landroid/view/View;)Z
                        move-result v0
                        if-eqz v0, :morphe_skin_layout
                        return-void
                    """,
                    ExternalLabel("morphe_skin_layout", skinLayout.getInstruction(0)),
                )
            }
        }

        ChatHistoryRecyclerScrollOffsetFingerprint.methodOrNull?.let { scrollWithOffset ->
            val scrollRegs = scrollWithOffset.implementation?.registerCount ?: 0
            if (scrollRegs >= 3) {
                scrollWithOffset.addInstructions(
                    0,
                    """
                        invoke-static/range { p0 .. p2 }, $EXTENSION->adjustChatScrollOffset(Landroid/view/View;II)I
                        move-result p2
                    """,
                )
            }
        }

        ComposeColorResolverFingerprint.methodOrNull?.let { colorResolver ->
            val colorInsts = colorResolver.implementation?.instructions?.toList().orEmpty()
            val getColorIdx = colorInsts.indexOfFirst { inst ->
                (inst.opcode == Opcode.INVOKE_VIRTUAL || inst.opcode == Opcode.INVOKE_VIRTUAL_RANGE) &&
                    inst.methodRef()?.let { ref ->
                        ref.definingClass == "Landroid/content/res/Resources;" &&
                            ref.name == "getColor" &&
                            ref.parameterTypes.size == 2 &&
                            ref.returnType == "I"
                    } == true
            }
            if (getColorIdx >= 0) {
                val inst = colorInsts[getColorIdx]
                when (inst) {
                    is FiveRegisterInstruction -> if (
                        inst.registerCount == 3 &&
                        inst.registerC <= 15 &&
                        inst.registerD <= 15 &&
                        inst.registerE <= 15
                    ) {
                        colorResolver.replaceInstruction(
                            getColorIdx,
                            "invoke-static { v${inst.registerC}, v${inst.registerD}, v${inst.registerE} }, " +
                                "$EXTENSION->getComposeColor(Landroid/content/res/Resources;ILandroid/content/res/Resources\$Theme;)I",
                        )
                    }

                    is RegisterRangeInstruction -> if (inst.registerCount == 3) {
                        val endReg = inst.startRegister + 2
                        colorResolver.replaceInstruction(
                            getColorIdx,
                            "invoke-static/range { v${inst.startRegister} .. v$endReg }, " +
                                "$EXTENSION->getComposeColor(Landroid/content/res/Resources;ILandroid/content/res/Resources\$Theme;)I",
                        )
                    }
                }
            }
        }

        mutableClassDefByOrNull("Lcom/linecorp/line/compose/theme/i;")?.let { composeThemeClass ->
            for (method in composeThemeClass.methods.toList()) {
                // Slot mapping matches gh6.j fields:
                // 1 = icon/dot (h, i), 2 = background (b, f), 3 = stroke (c, d), 4 = text (j, k)
                val slot = when (method.name) {
                    "h", "i" -> 1
                    "b", "f" -> 2
                    "c", "d" -> 3
                    "j", "k" -> 4
                    else -> 0
                }
                val paramTypes = method.parameterTypes.map { it.toString() }
                if (slot == 0 ||
                    !AccessFlags.STATIC.isSet(method.accessFlags) ||
                    method.returnType != "J" ||
                    paramTypes.isEmpty() ||
                    paramTypes[0] != "Ljava/util/Set;"
                ) {
                    continue
                }
                val impl = method.implementation ?: continue
                val ins = paramTypes.sumOf { if (it == "J" || it == "D") 2 else 1 }
                val labelName = "morphe_compose_theme_${method.name}"

                if (impl.registerCount - ins >= 2 && impl.registerCount - ins <= 15) {
                    method.addInstructionsWithLabels(
                        0,
                        """
                            const/4 v0, $slot
                            invoke-static { p0, v0 }, $EXTENSION->overrideComposeThemeColor(Ljava/util/Set;I)I
                            move-result v0
                            if-eqz v0, :$labelName
                            invoke-static { v0 }, $EXTENSION->argbToComposeColor(I)J
                            move-result-wide v0
                            return-wide v0
                        """,
                        ExternalLabel(labelName, method.getInstruction(0)),
                    )
                } else {
                    val backupName = "${method.name}\$morphe"
                    val immutableParams = paramTypes.map { ImmutableMethodParameter(it, null, null) }
                    val backupMethod = MutableMethod(
                        ImmutableMethod(
                            composeThemeClass.type,
                            backupName,
                            immutableParams,
                            method.returnType,
                            AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                            null,
                            null,
                            impl,
                        ),
                    )
                    val wrapper = MutableMethod(
                        ImmutableMethod(
                            composeThemeClass.type,
                            method.name,
                            immutableParams,
                            method.returnType,
                            method.accessFlags,
                            null,
                            null,
                            MutableMethodImplementation(ins + 2),
                        ),
                    )
                    val descriptor = paramTypes.joinToString("")
                    wrapper.addInstructions(
                        0,
                        """
                            invoke-static/range { v2 .. v${ins + 1} }, ${composeThemeClass.type}->$backupName($descriptor)J
                            move-result-wide v0
                            return-wide v0
                        """,
                    )
                    wrapper.addInstructionsWithLabels(
                        0,
                        """
                            const/4 v0, $slot
                            invoke-static { v2, v0 }, $EXTENSION->overrideComposeThemeColor(Ljava/util/Set;I)I
                            move-result v0
                            if-eqz v0, :$labelName
                            invoke-static { v0 }, $EXTENSION->argbToComposeColor(I)J
                            move-result-wide v0
                            return-wide v0
                        """,
                        ExternalLabel(labelName, wrapper.getInstruction(0)),
                    )
                    composeThemeClass.methods.remove(method)
                    composeThemeClass.methods.add(backupMethod)
                    composeThemeClass.methods.add(wrapper)
                }
            }
        }

        val windowOwners = mutableSetOf<String>()
        classDefForEach { classDef ->
            if (classDef.type.startsWith(EXTENSION_PREFIX) ||
                classDef.type.startsWith("Lcom/linecorp/voip") ||
                classDef.type.startsWith("Lcom/linecorp/andromeda") ||
                classDef.type.startsWith("Ljp/naver/line/android/activity/call")
            ) {
                return@classDefForEach
            }
            if (classDef.methods.any { it.callsModalShow() }) {
                windowOwners += classDef.type
            }
        }
        windowOwners.forEach { type ->
            mutableClassDefByOrNull(type)?.methods?.forEach { method ->
                method.rerouteModalShow { candidate -> isKnownDialogType(candidate) }
            }
        }

        markLineSettingIncluded("blurSystemBars")
    }
}

private fun Instruction.isComposePaintCall(): Boolean {
    if (opcode != Opcode.INVOKE_STATIC && opcode != Opcode.INVOKE_STATIC_RANGE) return false
    val ref = methodRef() ?: return false
    return ref.definingClass.startsWith(COMPOSE_DRAW_PREFIX) &&
        ref.returnType.startsWith("L") &&
        ref.parameterTypes.size >= 5 &&
        ref.parameterTypes[0].toString() == ref.returnType &&
        ref.parameterTypes.any { it.toString() == "F" }
}

private fun Instruction.isComposeBackgroundCall(modifierType: String): Boolean {
    if (opcode != Opcode.INVOKE_STATIC && opcode != Opcode.INVOKE_STATIC_RANGE) return false
    val ref = methodRef() ?: return false
    return ref.returnType == modifierType &&
        ref.parameterTypes.size >= 2 &&
        ref.parameterTypes[0].toString() == modifierType &&
        ref.parameterTypes[1].toString() == "J"
}

private fun BytecodePatchContext.findComposeTopBarMethod(): MutableMethod? {
    val candidates = mutableListOf<Pair<String, Method>>()
    classDefForEach { classDef ->
        if (!classDef.type.startsWith("Lcom/linecorp/") &&
            !classDef.type.startsWith("Ljp/naver/line/")
        ) {
            return@classDefForEach
        }
        for (method in classDef.methods) {
            if (!AccessFlags.STATIC.isSet(method.accessFlags) || method.returnType != "V") continue
            val params = method.parameterTypes
            if (params.size < 4 || params.first().toString() != "J" || params.last().toString() != "I") {
                continue
            }
            val insts = method.implementation?.instructions?.toList() ?: continue
            val paintInst = insts.firstOrNull { it.isComposePaintCall() } ?: continue
            val modifierType = paintInst.methodRef()!!.returnType
            val hasBg = insts.any { it.isComposeBackgroundCall(modifierType) }
            val hasTheme = classDef.type.startsWith(COMPOSE_THEME_PREFIX) ||
                insts.any { it.methodRef()?.definingClass?.startsWith(COMPOSE_THEME_PREFIX) == true }
            if (hasBg && hasTheme) {
                candidates += classDef.type to method
            }
        }
    }
    val match = candidates.singleOrNull() ?: candidates.firstOrNull {
        it.first.startsWith(COMPOSE_THEME_PREFIX)
    } ?: return null
    val (ownerType, target) = match
    val targetParams = target.parameterTypes.map { it.toString() }
    return mutableClassDefByOrNull(ownerType)?.methods?.firstOrNull { m ->
        m.name == target.name &&
            m.returnType == target.returnType &&
            m.parameterTypes.map { it.toString() } == targetParams
    }
}

private fun BytecodePatchContext.patchComposeTopBar(topBar: MutableMethod) {
    val instructions = topBar.implementation?.instructions?.toList() ?: return
    val drawIndex = instructions.indexOfFirst { it.isComposePaintCall() }
    if (drawIndex < 0) return

    val drawInst = instructions[drawIndex]
    val drawRef = drawInst.methodRef() ?: return
    val modifierType = drawRef.returnType

    val colorIndex = (0 until drawIndex).firstOrNull { instructions[it].isComposeBackgroundCall(modifierType) }
        ?: instructions.indices.firstOrNull { instructions[it].isComposeBackgroundCall(modifierType) }

    // Optional Group A: move theme header artwork modifier outside statusBarsPadding when registers fit 4-bit invoke.
    val moveArtwork = instructions.getOrNull(drawIndex + 1) as? OneRegisterInstruction
    val artworkRegister = if (moveArtwork?.opcode == Opcode.MOVE_RESULT_OBJECT) moveArtwork.registerA else -1
    if (artworkRegister in 0..15) {
        val thenIndex = (drawIndex + 1 until instructions.size).firstOrNull { i ->
            val inst = instructions[i]
            inst.opcode == Opcode.INVOKE_INTERFACE &&
                inst.methodRef()?.let { it.definingClass == modifierType && it.parameterTypes.size == 1 } == true
        }
        val thenCall = thenIndex?.let { instructions[it] as? FiveRegisterInstruction }
        val moveThen = thenIndex?.let { instructions.getOrNull(it + 1) as? OneRegisterInstruction }
        val thenResult = if (moveThen?.opcode == Opcode.MOVE_RESULT_OBJECT) moveThen.registerA else -1
        val outerIndex = if (thenIndex != null) {
            (thenIndex + 1 until instructions.size).firstOrNull { i ->
                val inst = instructions[i]
                val ref = inst.methodRef()
                inst.opcode == Opcode.INVOKE_STATIC &&
                    ref != null &&
                    ref.returnType == modifierType &&
                    ref.parameterTypes.size == 2 &&
                    ref.parameterTypes[0].toString() == modifierType &&
                    (inst as? FiveRegisterInstruction)?.registerC == artworkRegister
            }
        } else {
            null
        }
        val insets = outerIndex?.let { instructions.getOrNull(it - 1) as? FiveRegisterInstruction }
        val emptyCompanionPrefix = "${modifierType.removeSuffix(";")}\$"
        val empty = instructions.firstOrNull { inst ->
            inst.opcode == Opcode.SGET_OBJECT &&
                inst.fieldRef()?.definingClass?.startsWith(emptyCompanionPrefix) == true
        }?.fieldRef()

        if (thenIndex != null &&
            thenCall != null &&
            thenCall.registerC <= 15 &&
            thenCall.registerD <= 15 &&
            thenResult in 0..15 &&
            outerIndex != null &&
            insets != null &&
            insets.opcode == Opcode.INVOKE_DIRECT &&
            insets.registerCount == 3 &&
            insets.registerE <= 15 &&
            empty != null
        ) {
            val freeRegister = insets.registerE
            topBar.addInstructions(
                outerIndex,
                """
                    sget-object v$freeRegister, $empty
                    invoke-static { v$artworkRegister, v$freeRegister }, $EXTENSION->composeInnerModifier(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;
                    move-result-object v$artworkRegister
                    check-cast v$artworkRegister, $modifierType
                """,
            )
            topBar.replaceInstruction(
                thenIndex,
                "invoke-interface { v${thenCall.registerC}, v$thenResult }, ${(thenCall as Instruction).methodRef()}",
            )
            topBar.addInstructions(
                thenIndex,
                """
                    invoke-static { v$artworkRegister, v${thenCall.registerD} }, $EXTENSION->composeOuterModifier(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;
                    move-result-object v$thenResult
                    check-cast v$thenResult, $modifierType
                """,
            )
        }
    }

    // Optional Group B: switch ContentScale to ContentScale.Crop when the header stretches behind the status bar.
    if (drawInst is RegisterRangeInstruction) {
        val layoutParamIdx = drawRef.parameterTypes.indexOfFirst {
            it.toString().startsWith(COMPOSE_LAYOUT_PREFIX)
        }.let { found ->
            if (found >= 0) found else if (drawRef.parameterTypes.size > 3) 3 else -1
        }
        if (layoutParamIdx >= 0) {
            var regOffset = 0
            for (p in 0 until layoutParamIdx) {
                val t = drawRef.parameterTypes[p].toString()
                regOffset += if (t == "J" || t == "D") 2 else 1
            }
            val scaleRegister = drawInst.startRegister + regOffset
            val contentScaleType = drawRef.parameterTypes[layoutParamIdx].toString()
            val scaleIndex = (drawIndex - 1 downTo 0).firstOrNull { i ->
                val inst = instructions[i]
                inst.opcode == Opcode.SGET_OBJECT && (inst as OneRegisterInstruction).registerA == scaleRegister
            }
            if (scaleIndex != null && (colorIndex == null || scaleIndex > colorIndex)) {
                val scaleField = instructions[scaleIndex].fieldRef()
                val nextInst = instructions.getOrNull(scaleIndex + 1)
                val crop = scaleField?.let { classDefByOrNull(it.definingClass)?.staticFields?.firstOrNull() }
                if (scaleField != null &&
                    crop != null &&
                    crop.type != scaleField.type &&
                    nextInst is OneRegisterInstruction &&
                    nextInst.registerA == scaleRegister + 1 &&
                    nextInst.opcode.name.startsWith("const")
                ) {
                    topBar.addInstructions(
                        scaleIndex + 1,
                        """
                            sget-object v${scaleRegister + 1}, ${crop.definingClass}->${crop.name}:${crop.type}
                            invoke-static/range { v$scaleRegister .. v${scaleRegister + 1} }, $EXTENSION->composeArtworkScale(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;
                            move-result-object v$scaleRegister
                            check-cast v$scaleRegister, $contentScaleType
                        """,
                    )
                }
            }
        }
    }

    // Group C: clear solid status bar color block in Compose top bar.
    if (colorIndex != null) {
        injectComposeStatusBarColor(topBar, instructions[colorIndex], colorIndex)
    }
}

private fun BytecodePatchContext.patchComposeThemeBackgroundFallback() {
    val themeClasses = mutableListOf<String>()
    classDefForEach { classDef ->
        if (classDef.type.startsWith(COMPOSE_THEME_PREFIX)) {
            themeClasses += classDef.type
        }
    }
    for (type in themeClasses) {
        val cls = mutableClassDefByOrNull(type) ?: continue
        for (method in cls.methods) {
            if (!AccessFlags.STATIC.isSet(method.accessFlags) || method.returnType != "V") continue
            val params = method.parameterTypes
            if (params.isEmpty() || params.first().toString() != "J" || params.last().toString() != "I") continue
            val insts = method.implementation?.instructions?.toList() ?: continue
            val callsThemeColor = insts.any { inst ->
                inst.methodRef()?.let {
                    it.definingClass.startsWith(COMPOSE_THEME_PREFIX) && it.returnType == "J"
                } == true
            }
            if (!callsThemeColor) continue
            val bgIdx = insts.indexOfFirst { inst ->
                (inst.opcode == Opcode.INVOKE_STATIC || inst.opcode == Opcode.INVOKE_STATIC_RANGE) &&
                    inst.methodRef()?.let { ref ->
                        ref.returnType.startsWith("Landroidx/compose/ui/") &&
                            ref.parameterTypes.size >= 2 &&
                            ref.parameterTypes[0].toString() == ref.returnType &&
                            ref.parameterTypes[1].toString() == "J"
                    } == true
            }
            if (bgIdx >= 0) {
                injectComposeStatusBarColor(method, insts[bgIdx], bgIdx)
                return
            }
        }
    }
}

private fun injectComposeStatusBarColor(method: MutableMethod, colorCall: Instruction, colorIndex: Int) {
    when (colorCall) {
        is FiveRegisterInstruction -> if (colorCall.registerD <= 15 && colorCall.registerE <= 15) {
            method.addInstructions(
                colorIndex,
                """
                    invoke-static { v${colorCall.registerD}, v${colorCall.registerE} }, $EXTENSION->composeStatusBarColor(J)J
                    move-result-wide v${colorCall.registerD}
                """,
            )
        }

        is RegisterRangeInstruction -> {
            val jLow = colorCall.startRegister + 1
            if (jLow in 0..254) {
                method.addInstructions(
                    colorIndex,
                    """
                        invoke-static/range { v$jLow .. v${jLow + 1} }, $EXTENSION->composeStatusBarColor(J)J
                        move-result-wide v$jLow
                    """,
                )
            }
        }
    }
}

private val KNOWN_DIALOG_SUPERCLASSES = setOf(
    "Landroid/app/Dialog;",
    "Landroid/app/AlertDialog;",
    "Landroidx/appcompat/app/AppCompatDialog;",
    "Landroidx/appcompat/app/AlertDialog;",
    "Landroidx/activity/ComponentDialog;",
    "Lcom/google/android/material/bottomsheet/BottomSheetDialog;",
)

private fun BytecodePatchContext.isKnownDialogType(type: String): Boolean {
    if (type in KNOWN_DIALOG_SUPERCLASSES) return true
    var current: String? = type
    var depth = 0
    while (current != null && depth < 8) {
        if (current in KNOWN_DIALOG_SUPERCLASSES) return true
        if (current == "Ljava/lang/Object;" || current.endsWith("DialogFragment;")) return false
        current = classDefByOrNull(current)?.superclass
        depth++
    }
    return false
}

private fun Instruction.modalShowTarget(): String? {
    if (opcode != Opcode.INVOKE_VIRTUAL && opcode != Opcode.INVOKE_VIRTUAL_RANGE) return null
    val ref = methodRef() ?: return null
    if (ref.returnType != "V") return null
    val params = ref.parameterTypes.joinToString("")
    return when {
        ref.name == "show" && params.isEmpty() && !ref.definingClass.endsWith("DialogFragment;") && (
            ref.definingClass in KNOWN_DIALOG_SUPERCLASSES || ref.definingClass.endsWith("Dialog;")
            ) ->
            "$PIXEL_EXT->showBlurredDialog(Landroid/app/Dialog;)V"

        ref.definingClass == "Landroid/widget/PopupWindow;" &&
            ref.name == "showAtLocation" &&
            params == "Landroid/view/View;III" ->
            "$PIXEL_EXT->showPopupAtLocation(Landroid/widget/PopupWindow;Landroid/view/View;III)V"

        ref.definingClass == "Landroid/widget/PopupWindow;" &&
            ref.name == "showAsDropDown" &&
            params == "Landroid/view/View;" ->
            "$PIXEL_EXT->showPopupAsDropDown(Landroid/widget/PopupWindow;Landroid/view/View;)V"

        ref.definingClass == "Landroid/widget/PopupWindow;" &&
            ref.name == "showAsDropDown" &&
            params == "Landroid/view/View;II" ->
            "$PIXEL_EXT->showPopupAsDropDown(Landroid/widget/PopupWindow;Landroid/view/View;II)V"

        ref.definingClass == "Landroid/widget/PopupWindow;" &&
            ref.name == "showAsDropDown" &&
            params == "Landroid/view/View;III" ->
            "$PIXEL_EXT->showPopupAsDropDown(Landroid/widget/PopupWindow;Landroid/view/View;III)V"

        else -> null
    }
}

private fun Method.callsModalShow(): Boolean =
    implementation?.instructions?.any { it.modalShowTarget() != null } == true

private fun MutableMethod.rerouteModalShow(isDialogType: (String) -> Boolean) {
    if ((name == "show" && parameterTypes.isEmpty()) ||
        name == "showAtLocation" ||
        name == "showAsDropDown"
    ) {
        return
    }
    val sites = (implementation ?: return).instructions.withIndex()
        .mapNotNull { (index, instruction) ->
            val target = instruction.modalShowTarget() ?: return@mapNotNull null
            Triple(index, instruction, target)
        }
    sites.asReversed().forEach { (index, instruction, target) ->
        if (target.endsWith("showBlurredDialog(Landroid/app/Dialog;)V")) {
            val defining = instruction.methodRef()!!.definingClass
            if (!isDialogType(defining)) {
                return@forEach
            }
        }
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
    }
}

private fun Instruction.methodRef(): MethodReference? =
    (this as? ReferenceInstruction)?.reference as? MethodReference

private fun Instruction.fieldRef(): FieldReference? =
    (this as? ReferenceInstruction)?.reference as? FieldReference
