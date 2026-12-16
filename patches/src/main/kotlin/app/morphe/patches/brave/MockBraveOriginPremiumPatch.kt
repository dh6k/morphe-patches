package app.morphe.patches.brave

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.removeInstructions
import app.morphe.patcher.methodCall
import app.morphe.patcher.opcode
import app.morphe.patcher.string
import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.lang.reflect.InvocationTargetException
import java.util.logging.Logger

private const val ORIGIN_PREFERENCES_CLASS =
    "Lorg/chromium/chrome/browser/settings/BraveOriginPreferences;"

private const val PREFERENCE_CLASS =
    "Landroidx/preference/Preference;"

private const val PREFERENCE_ON_CHANGE_LISTENER_CLASS =
    "Landroidx/preference/Preference\$OnPreferenceChangeListener;"

// SharedPreferences key prefix for feature disable flags written by the preference change listener
// and read by the feature gatekeeper methods.
// Key: "brave_origin_off_<policyKey>", value: true = user disabled this feature.
internal const val PREF_PREFIX = "brave_origin_off_"

private val LOGGER = Logger.getLogger("BraveOriginPatch")

internal val ORIGIN_SWITCH_KEYS: List<String> = listOf(
    "rewards_switch",
    "privacy_preserving_analytics_switch",
    "email_aliases_switch",
    "leo_ai_switch",
    "news_switch",
    "statistics_reporting_switch",
    "vpn_switch",
    "wallet_switch",
    "web_discovery_project_switch",
)

internal enum class GatekeeperPolarity {
    /** Method returns true when the feature is disabled (e.g. isDisabledByPolicy). */
    RETURNS_TRUE_WHEN_DISABLED,

    /** Method returns true when the feature is enabled (e.g. isEnabled / feature flag check). */
    RETURNS_TRUE_WHEN_ENABLED,
}

internal data class OriginGatekeeperSpec(
    val switchKey: String,
    val policyKey: String,
    val anchorString: String,
    val polarity: GatekeeperPolarity,
    val parameters: List<String>? = null,
) {
    fun toFingerprint(): Fingerprint =
        if (parameters != null) {
            Fingerprint(
                returnType = "Z",
                parameters = parameters,
                strings = listOf(anchorString),
            )
        } else {
            Fingerprint(
                returnType = "Z",
                strings = listOf(anchorString),
            )
        }
}

internal val ORIGIN_GATEKEEPER_SPECS: List<OriginGatekeeperSpec> = listOf(
    OriginGatekeeperSpec(
        switchKey = "rewards_switch",
        policyKey = "BraveRewardsDisabled",
        anchorString = "brave.rewards.disabled_by_policy",
        polarity = GatekeeperPolarity.RETURNS_TRUE_WHEN_DISABLED,
    ),
    OriginGatekeeperSpec(
        switchKey = "news_switch",
        policyKey = "BraveNewsDisabled",
        anchorString = "brave.news.disabled_by_policy",
        polarity = GatekeeperPolarity.RETURNS_TRUE_WHEN_DISABLED,
    ),
    OriginGatekeeperSpec(
        switchKey = "wallet_switch",
        policyKey = "BraveWalletDisabled",
        anchorString = "brave.wallet.disabled_by_policy",
        polarity = GatekeeperPolarity.RETURNS_TRUE_WHEN_DISABLED,
    ),
    OriginGatekeeperSpec(
        switchKey = "vpn_switch",
        policyKey = "BraveVPNDisabled",
        anchorString = "brave.brave_vpn.disabled_by_policy",
        polarity = GatekeeperPolarity.RETURNS_TRUE_WHEN_DISABLED,
    ),
    OriginGatekeeperSpec(
        switchKey = "leo_ai_switch",
        policyKey = "BraveAIChatEnabled",
        anchorString = "brave.ai_chat.enabled_by_policy",
        polarity = GatekeeperPolarity.RETURNS_TRUE_WHEN_DISABLED,
    ),
    OriginGatekeeperSpec(
        switchKey = "leo_ai_switch",
        policyKey = "BraveAIChatEnabled",
        anchorString = "AIChat",
        polarity = GatekeeperPolarity.RETURNS_TRUE_WHEN_ENABLED,
        parameters = emptyList(),
    ),
    OriginGatekeeperSpec(
        switchKey = "privacy_preserving_analytics_switch",
        policyKey = "BraveP3AEnabled",
        anchorString = "brave.p3a.enabled",
        polarity = GatekeeperPolarity.RETURNS_TRUE_WHEN_ENABLED,
    ),
    OriginGatekeeperSpec(
        switchKey = "email_aliases_switch",
        policyKey = "BraveEmailAliasesEnabled",
        anchorString = "brave.email_aliases.enabled",
        polarity = GatekeeperPolarity.RETURNS_TRUE_WHEN_ENABLED,
    ),
    OriginGatekeeperSpec(
        switchKey = "statistics_reporting_switch",
        policyKey = "BraveStatsPingEnabled",
        anchorString = "brave.stats.reporting_enabled",
        polarity = GatekeeperPolarity.RETURNS_TRUE_WHEN_ENABLED,
    ),
    OriginGatekeeperSpec(
        switchKey = "web_discovery_project_switch",
        policyKey = "BraveWebDiscoveryEnabled",
        anchorString = "brave.web_discovery_enabled",
        polarity = GatekeeperPolarity.RETURNS_TRUE_WHEN_ENABLED,
    ),
)

internal val purchaseDataHookFingerprint = Fingerprint(
    returnType = "V",
    parameters = listOf(
        "Ljava/lang/String;",
        "Lorg/chromium/chrome/browser/profiles/Profile;",
    ),
    strings = listOf(
        "brave.origin.product_id_android",
    ),
)

// Const-string literals referenced by a method body. Used for custom matchers
// that must tolerate Brave's log-string drift (e.g. "... profile is null" →
// "... prefs are unavailable") while still anchoring on stable pref keys.
private fun Method.constStrings(): List<String> =
    implementation?.instructions?.mapNotNull { instruction ->
        ((instruction as? ReferenceInstruction)?.reference as? StringReference)?.string
    } ?: emptyList()

internal fun decodeResourcesIfSupported(context: Any, pattern: String): Boolean {
    val methods = context.javaClass.methods
    val singleStringDecode = methods.firstOrNull { method ->
        method.name == "decode" &&
            method.parameterTypes.size == 1 &&
            method.parameterTypes[0] == String::class.java
    }
    if (singleStringDecode != null) {
        try {
            singleStringDecode.invoke(context, pattern)
            return true
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
    }
    val varargDecode = methods.firstOrNull { method ->
        method.name == "decode" &&
            method.parameterTypes.size == 1 &&
            method.parameterTypes[0] == Array<String>::class.java
    }
    if (varargDecode != null) {
        try {
            varargDecode.invoke(context, arrayOf(pattern))
            return true
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
    }
    return false
}

internal fun applyOriginSwitchDefaults(
    doc: Document,
    switches: Collection<String> = ORIGIN_SWITCH_KEYS,
): Int {
    var updatedCount = 0
    val elements = doc.getElementsByTagName("*")
    for (i in 0 until elements.length) {
        val node = elements.item(i) as? Element ?: continue
        val key = node.getAttribute("android:key").takeIf { it.isNotEmpty() }
            ?: node.getAttribute("key")
        if (key in switches) {
            when {
                node.hasAttribute("android:defaultValue") ->
                    node.setAttribute("android:defaultValue", "true")
                node.hasAttribute("defaultValue") ->
                    node.setAttribute("defaultValue", "true")
                else ->
                    node.setAttribute("android:defaultValue", "true")
            }
            updatedCount++
        }
    }
    return updatedCount
}

internal fun matchesRequestCredentialSummaryStrings(consts: List<String>): Boolean =
    consts.any { it.contains("requestCredentialSummary") } &&
        consts.any {
            it.contains("SkusService", ignoreCase = true) &&
                it.contains("credential summary", ignoreCase = true)
        }

internal fun requestCredentialSummarySmali(isStatic: Boolean): String {
    val valueReg = if (isStatic) "p0" else "p1"
    val callbackReg = if (isStatic) "p1" else "p2"
    return """
        sget-object $valueReg, Ljava/lang/Boolean;->TRUE:Ljava/lang/Boolean;
        invoke-interface {$callbackReg, $valueReg}, Lorg/chromium/base/Callback;->onResult(Ljava/lang/Object;)V
        return-void
    """.trimIndent()
}

internal fun constSmallIntSmali(register: Int, value: Int): String {
    if (register !in 0..255) {
        throw PatchException("Register index out of range for const instruction: v$register")
    }
    if (value !in -8..7) {
        throw PatchException("Constant value out of range for const/4: $value")
    }
    val literal = if (value >= 0) "0x${value.toString(16)}" else "-0x${(-value).toString(16)}"
    return if (register <= 15) {
        "const/4 v$register, $literal"
    } else {
        "const/16 v$register, $literal"
    }
}

internal fun parameterWordCount(isStatic: Boolean, parameterTypes: List<CharSequence>): Int {
    val receiverWords = if (isStatic) 0 else 1
    return parameterTypes.fold(receiverWords) { acc, type ->
        val desc = type.toString()
        acc + if (desc == "J" || desc == "D") 2 else 1
    }
}

internal fun localRegisterCount(
    registerCount: Int,
    isStatic: Boolean,
    parameterTypes: List<CharSequence>,
): Int = registerCount - parameterWordCount(isStatic, parameterTypes)

internal fun requireLocalRegisters(
    method: Method,
    minLocals: Int,
    label: String,
) {
    val registerCount = method.implementation?.registerCount
        ?: throw PatchException("$label: method ${method.definingClass}->${method.name} has no implementation")
    val isStatic = AccessFlags.STATIC.isSet(method.accessFlags)
    val locals = localRegisterCount(registerCount, isStatic, method.parameterTypes)
    if (locals < minLocals) {
        throw PatchException(
            "$label: method ${method.definingClass}->${method.name} has only $locals local registers " +
                "(registerCount=$registerCount), requires at least $minLocals",
        )
    }
}

internal fun resolveRestartInvokeSmali(
    definingClass: String,
    methodName: String,
    parameterTypes: List<String>,
    onSkipLog: (String) -> Unit = { message -> LOGGER.warning(message) },
): String = when {
    parameterTypes.isEmpty() ->
        "invoke-virtual {p0}, $definingClass->$methodName()V"
    parameterTypes == listOf("I", "I") -> {
        onSkipLog(
            "Skipping parameterized Brave Origin UI snackbar helper $definingClass->$methodName(II)V; " +
                "toggle state is persisted via SharedPreferences.",
        )
        ""
    }
    else ->
        throw PatchException(
            "Unsupported Brave Origin restart/UI helper signature: " +
                "$definingClass->$methodName(${parameterTypes.joinToString("")})V",
        )
}

internal fun isPreferenceListenerField(
    definingClass: String,
    fieldType: String,
    ownerInterfaces: Set<String>,
): Boolean {
    if (definingClass != PREFERENCE_CLASS) return false
    return fieldType == PREFERENCE_ON_CHANGE_LISTENER_CLASS || fieldType in ownerInterfaces
}

// Helper smali: reads from default SharedPreferences using 2-register contains()
// (v0 and v1 only). Preference listener removes key on toggle ON and writes key
// on toggle OFF, so contains() = true means the user disabled this feature.
// Uses android.app.ActivityThread.currentApplication() to get Context without
// needing a reference — pure AOSP API available on all Android versions.
internal fun gatekeeperSmali(
    prefKey: String,
    polarity: GatekeeperPolarity = GatekeeperPolarity.RETURNS_TRUE_WHEN_DISABLED,
): String {
    val invertLine = when (polarity) {
        GatekeeperPolarity.RETURNS_TRUE_WHEN_DISABLED -> ""
        GatekeeperPolarity.RETURNS_TRUE_WHEN_ENABLED -> "\nxor-int/lit8 v0, v0, 0x1"
    }
    return """
        invoke-static {}, Landroid/app/ActivityThread;->currentApplication()Landroid/app/Application;
        move-result-object v0
        invoke-static {v0}, Landroid/preference/PreferenceManager;->getDefaultSharedPreferences(Landroid/content/Context;)Landroid/content/SharedPreferences;
        move-result-object v0
        const-string v1, "${PREF_PREFIX}${prefKey}"
        invoke-interface {v0, v1}, Landroid/content/SharedPreferences;->contains(Ljava/lang/String;)Z
        move-result v0$invertLine
        return v0
    """.trimIndent()
}

private fun braveCompatibility(
    name: String,
    packageName: String,
    experimental: Boolean = false,
    version: String? = null,
) = Compatibility(
    name = name,
    packageName = packageName,
    apkFileType = ApkFileType.APKM,
    appIconColor = 0xFF4500,
    targets = listOf(AppTarget(version = version, isExperimental = experimental)),
)

private fun braveCompatibilities() = listOf(
    braveCompatibility("Brave Browser", "com.brave.browser", version = null),
    braveCompatibility("Brave Beta", "com.brave.browser_beta", experimental = true),
    braveCompatibility("Brave Nightly", "com.brave.browser_nightly", experimental = true),
)

// Sets XML defaultValue="true" on all Origin preference switches so they
// display as ON before b5() runs. Merged from EnableBraveOriginPatch.
private val braveOriginResourcePatch = resourcePatch(
    name = "Brave Origin Resource Defaults",
    description = "Sets Origin preference switches to enabled by default.",
    default = false,
) {
    compatibleWith(*braveCompatibilities().toTypedArray())
    execute {
        // The preferences XML filename is obfuscated and changes between Brave versions.
        // Find the correct file by scanning all res/xml/*.xml files for our switch keys.
        // Morphe Patcher 2.3.0+ decodes resources on request, so decode res/xml/** first
        // when the context supports it.
        decodeResourcesIfSupported(this, "res/xml/**")
        val xmlDir = get("res/xml")
        val targetFile = xmlDir.listFiles()
            ?.filter { it.extension == "xml" }
            ?.firstOrNull { file ->
                file.readText().contains("rewards_switch")
            } ?: throw PatchException(
            "Failed to locate Brave Origin preferences XML containing rewards_switch in ${xmlDir.absolutePath}",
        )

        document(targetFile.absolutePath).use { doc ->
            applyOriginSwitchDefaults(doc, ORIGIN_SWITCH_KEYS)
        }
    }
}

@Suppress("unused")
val braveOriginPatch = bytecodePatch(
    name = "Brave Origin",
    description = "Unlocks Brave Origin and enables feature toggle controls.",
    default = true,
) {
    compatibleWith(*braveCompatibilities().toTypedArray())

    dependsOn(braveOriginResourcePatch)

    execute {

        // ── 1. getIsSubscriptionActive(Profile) → true ──────────────────────────────
        // Brave 1.97.x rotated the null-profile log literal
        // ("getIsSubscriptionActive profile is null" →
        // "getIsSubscriptionActive prefs are unavailable"), so anchor on the stable
        // pref fragment and deprioritize the log literal.
        Fingerprint(
            returnType = "Z",
            parameters = listOf("Lorg/chromium/chrome/browser/profiles/Profile;"),
            custom = { method, _ ->
                val consts = method.constStrings()
                consts.any { it == "brave.origin.subscription_active_android" } &&
                    consts.any { it.contains("getIsSubscriptionActive") }
            },
        ).method.addInstructions(0, "const/4 v0, 0x1\nreturn v0")

        // ── 2. v42.d(Profile) → true ──────────────────────────────────────────────────
        val hasValidSubscriptionTokensFingerprint = Fingerprint(
            returnType = "Z",
            parameters = listOf("Lorg/chromium/chrome/browser/profiles/Profile;"),
            strings = listOf(
                "brave.origin.order_id_android",
                "brave.origin.purchase_token_android",
            ),
        )
        hasValidSubscriptionTokensFingerprint.method.addInstructions(0, "const/4 v0, 0x1\nreturn v0")

        // ── 3. v42.b() → true ─────────────────────────────────────────────────────────
        Fingerprint(
            returnType = "Z",
            parameters = emptyList(),
            strings = listOf("brave_origin_credential_summary_cached"),
        ).method.addInstructions(0, "const/4 v0, 0x1\nreturn v0")

        // ── 4. v42.a(String, Profile) → skip ──────────────────────────────────────────
        purchaseDataHookFingerprint.method.addInstructions(0, "return-void")

        // ── 4b. showOriginSettingsForRestart() → no-op ───────────────────────────────
        Fingerprint(
            definingClass = "Lorg/chromium/chrome/browser/brave_origin/BraveOriginSettingsLauncherHelper;",
            name = "showOriginSettingsForRestart",
            returnType = "V",
            parameters = emptyList(),
        ).method.addInstructions(0, "return-void")

        // ── 5. requestCredentialSummary(Profile, Callback) → fire TRUE immediately ──
        // Same log-literal drift family as step 1 (1.97.x: "... profile is null" →
        // "... profile is null or destroyed"), so match on stable fragments.
        val requestCredentialSummaryMethod = Fingerprint(
            returnType = "V",
            parameters = listOf(
                "Lorg/chromium/chrome/browser/profiles/Profile;",
                "Lorg/chromium/base/Callback;",
            ),
            custom = { method, _ ->
                matchesRequestCredentialSummaryStrings(method.constStrings())
            },
        ).method
        val requestCredentialSummaryIsStatic =
            AccessFlags.STATIC.isSet(requestCredentialSummaryMethod.accessFlags)
        requestCredentialSummaryMethod.addInstructions(
            0,
            requestCredentialSummarySmali(requestCredentialSummaryIsStatic),
        )

        // ── 6. Origin preferences setup: force v42.d call-site result = false ─────────
        val validSubscriptionClass = hasValidSubscriptionTokensFingerprint.originalClassDef.type
        val validSubscriptionMethod = hasValidSubscriptionTokensFingerprint.originalMethod.name
        val q4Fingerprint = Fingerprint(
            definingClass = ORIGIN_PREFERENCES_CLASS,
            returnType = "V",
            parameters = listOf("Ljava/lang/String;", "Landroid/os/Bundle;"),
            filters = listOf(
                methodCall(
                    definingClass = validSubscriptionClass,
                    name = validSubscriptionMethod,
                    parameters = listOf("Lorg/chromium/chrome/browser/profiles/Profile;"),
                    returnType = "Z",
                ),
            ),
        )
        val validCheckIndex = q4Fingerprint.instructionMatches.first().index
        val q4Method = q4Fingerprint.method
        val q4Instructions = q4Method.implementation?.instructions?.toList()
            ?: throw PatchException("Origin preferences setup method has no implementation")
        val moveResultIndex = validCheckIndex + 1
        if (moveResultIndex >= q4Instructions.size) {
            throw PatchException("Missing MOVE_RESULT after subscription check at index $validCheckIndex")
        }
        val moveResultInstruction = q4Instructions[moveResultIndex]
        if (moveResultInstruction.opcode != Opcode.MOVE_RESULT ||
            moveResultInstruction !is OneRegisterInstruction
        ) {
            throw PatchException(
                "Expected MOVE_RESULT at index $moveResultIndex, found ${moveResultInstruction.opcode}",
            )
        }
        val resultReg = moveResultInstruction.registerA
        q4Method.addInstructions(validCheckIndex + 2, constSmallIntSmali(resultReg, 0))

        // ── 6b. Origin preferences setup: disable restart prompt loop ─────────────────
        val q4RestartPromptFingerprint = Fingerprint(
            definingClass = ORIGIN_PREFERENCES_CLASS,
            returnType = "V",
            parameters = listOf("Ljava/lang/String;", "Landroid/os/Bundle;"),
            filters = listOf(
                string("show_restart_prompt"),
                opcode(Opcode.IPUT_BOOLEAN),
            ),
        )
        val j0PutIndex = q4RestartPromptFingerprint.instructionMatches[1].index
        val j0PutMethod = q4RestartPromptFingerprint.method
        val j0PutInstructions = j0PutMethod.implementation?.instructions?.toList()
            ?: throw PatchException("Origin preferences restart prompt method has no implementation")
        if (j0PutIndex !in j0PutInstructions.indices) {
            throw PatchException("Restart prompt IPUT_BOOLEAN index $j0PutIndex out of bounds")
        }
        val j0PutInstruction = j0PutInstructions[j0PutIndex]
        if (j0PutInstruction.opcode != Opcode.IPUT_BOOLEAN ||
            j0PutInstruction !is TwoRegisterInstruction
        ) {
            throw PatchException(
                "Expected IPUT_BOOLEAN at index $j0PutIndex, found ${j0PutInstruction.opcode}",
            )
        }
        val j0PutReg = j0PutInstruction.registerA
        j0PutMethod.addInstructions(j0PutIndex, constSmallIntSmali(j0PutReg, 0))

        // ── 7. Preference change listener: persist toggle state + show snackbar ────────
        //
        //  Strategy: use Android SharedPreferences (SDK-only, no defpackage.* refs).
        //  Key: "brave_origin_off_<policyKey>", value: true = feature disabled.
        //  For *Disabled keys (Rewards/News/VPN/Wallet): store !switchValue
        //    → switch OFF means disabled = true.
        //  For *Enabled keys (P3A/EmailAliases/Stats/WebDisc/AiChat): store !switchValue too
        //    → we normalize all keys as "off=true means feature disabled".
        //
        //  The gatekeeper methods below read these SharedPreferences keys via
        //  contains() to enforce user state across all 9 Origin switches.
        //
        //  Obfuscated method and field names change between Brave versions. Resolve
        //  them from stable switch/policy strings and the original listener bytecode.
        val policyKeyFingerprint = Fingerprint(
            definingClass = ORIGIN_PREFERENCES_CLASS,
            returnType = "Ljava/lang/String;",
            parameters = listOf("Ljava/lang/String;"),
            strings = listOf(
                "rewards_switch",
                "BraveRewardsDisabled",
                "wallet_switch",
                "BraveWalletDisabled",
            ),
        )
        val policyKeyMethod = policyKeyFingerprint.originalMethod

        val d1Fingerprint = Fingerprint(
            definingClass = ORIGIN_PREFERENCES_CLASS,
            returnType = "Z",
            parameters = listOf(PREFERENCE_CLASS, "Ljava/lang/Object;"),
            filters = listOf(methodCall(policyKeyMethod)),
        )
        val d1Instructions = d1Fingerprint.originalMethod.implementation?.instructions
            ?: throw PatchException("Origin preference change listener has no implementation")
        val lockField = d1Instructions
            .firstOrNull { instruction ->
                if (instruction.opcode != Opcode.IGET_BOOLEAN) return@firstOrNull false
                val reference = (instruction as? ReferenceInstruction)?.reference as? FieldReference
                    ?: return@firstOrNull false
                reference.definingClass == ORIGIN_PREFERENCES_CLASS && reference.type == "Z"
            }
            ?.let { (it as ReferenceInstruction).reference as FieldReference }
            ?: throw PatchException("Failed to resolve boolean lock field on $ORIGIN_PREFERENCES_CLASS")
        val preferenceKeyField = d1Instructions
            .firstOrNull { instruction ->
                if (instruction.opcode != Opcode.IGET_OBJECT) return@firstOrNull false
                val reference = (instruction as? ReferenceInstruction)?.reference as? FieldReference
                    ?: return@firstOrNull false
                reference.definingClass == PREFERENCE_CLASS &&
                    reference.type == "Ljava/lang/String;"
            }
            ?.let { (it as ReferenceInstruction).reference as FieldReference }
            ?: throw PatchException("Failed to resolve key String field on $PREFERENCE_CLASS")

        // 1.98.x: bl2.a(Z)V still logs "Failed to set policy value for ", but the
        // follow-up call on BraveOriginPreferences drifted from a no-arg void to
        // p5(II)V (resource-id snackbar). Emit invoke-virtual for no-arg, log
        // explicitly when skipping the known (II)V UI snackbar variant, and fail
        // fast with PatchException on any unknown signature.
        val restartPromptFingerprint = Fingerprint(
            strings = listOf("Failed to set policy value for "),
        )
        val restartPromptMethod = restartPromptFingerprint.originalMethod
            .implementation
            ?.instructions
            ?.mapNotNull { instruction ->
                (instruction as? ReferenceInstruction)?.reference as? MethodReference
            }
            ?.firstOrNull {
                it.definingClass == ORIGIN_PREFERENCES_CLASS && it.returnType == "V"
            }
            ?: throw PatchException("Failed to resolve Brave Origin restart/UI helper")
        val restartInvokeSmali = resolveRestartInvokeSmali(
            definingClass = restartPromptMethod.definingClass,
            methodName = restartPromptMethod.name,
            parameterTypes = restartPromptMethod.parameterTypes.map { it.toString() },
        )

        val d1Method = d1Fingerprint.method
        requireLocalRegisters(d1Method, minLocals = 4, label = "step 7 preference change listener")
        d1Method.apply {
            removeInstructions(0, implementation!!.instructions.count())
            addInstructionsWithLabels(
                0,
                """
                    iget-boolean v0, p0, ${lockField.definingClass}->${lockField.name}:${lockField.type}
                    if-eqz v0, :not_locked
                    const/4 v0, 0x0
                    return v0
                    :not_locked
                    iget-object v0, p1, ${preferenceKeyField.definingClass}->${preferenceKeyField.name}:${preferenceKeyField.type}
                    invoke-static {v0}, ${policyKeyMethod.definingClass}->${policyKeyMethod.name}(Ljava/lang/String;)Ljava/lang/String;
                    move-result-object v0
                    if-eqz v0, :no_key
                    check-cast p2, Ljava/lang/Boolean;
                    invoke-virtual {p2}, Ljava/lang/Boolean;->booleanValue()Z
                    move-result v1
                    xor-int/lit8 v1, v1, 0x1
                    invoke-static {}, Landroid/app/ActivityThread;->currentApplication()Landroid/app/Application;
                    move-result-object v2
                    const-string v3, "$PREF_PREFIX"
                    invoke-virtual {v3, v0}, Ljava/lang/String;->concat(Ljava/lang/String;)Ljava/lang/String;
                    move-result-object v3
                    invoke-static {v2}, Landroid/preference/PreferenceManager;->getDefaultSharedPreferences(Landroid/content/Context;)Landroid/content/SharedPreferences;
                    move-result-object v2
                    invoke-interface {v2}, Landroid/content/SharedPreferences;->edit()Landroid/content/SharedPreferences${'$'}Editor;
                    move-result-object v2
                    if-nez v1, :write_disabled
                    invoke-interface {v2, v3}, Landroid/content/SharedPreferences${'$'}Editor;->remove(Ljava/lang/String;)Landroid/content/SharedPreferences${'$'}Editor;
                    move-result-object v2
                    goto :write_done
                    :write_disabled
                    invoke-interface {v2, v3, v1}, Landroid/content/SharedPreferences${'$'}Editor;->putBoolean(Ljava/lang/String;Z)Landroid/content/SharedPreferences${'$'}Editor;
                    move-result-object v2
                    :write_done
                    invoke-interface {v2}, Landroid/content/SharedPreferences${'$'}Editor;->apply()V
                    $restartInvokeSmali
                    :no_key
                    const/4 v0, 0x1
                    return v0
                """,
            )
        }

        // ── 8. Switch binder: retain listener assignment, skip native policy read ──────
        //
        //  The original method already assigns this listener with a valid in-DEX field
        //  reference. Verify the IPUT_OBJECT targets Preference's change-listener field,
        //  then return immediately after that instruction to skip the native read.
        val b5Fingerprint = Fingerprint(
            definingClass = ORIGIN_PREFERENCES_CLASS,
            returnType = "V",
            parameters = listOf("Ljava/lang/String;"),
            filters = listOf(
                opcode(Opcode.IPUT_OBJECT),
                methodCall(policyKeyMethod),
            ),
        )
        val listenerPutIndex = b5Fingerprint.instructionMatches.first().index
        val b5Method = b5Fingerprint.method
        val b5Instructions = b5Method.implementation?.instructions?.toList()
            ?: throw PatchException("Origin switch binder method has no implementation")
        if (listenerPutIndex !in b5Instructions.indices) {
            throw PatchException("Listener IPUT_OBJECT index $listenerPutIndex out of bounds")
        }
        val listenerPutInstruction = b5Instructions[listenerPutIndex]
        val listenerField = (listenerPutInstruction as? ReferenceInstruction)?.reference as? FieldReference
            ?: throw PatchException("Expected FieldReference at listener IPUT_OBJECT index $listenerPutIndex")
        val ownerInterfaces = b5Fingerprint.originalClassDef.interfaces.toSet()
        if (listenerPutInstruction.opcode != Opcode.IPUT_OBJECT ||
            !isPreferenceListenerField(listenerField.definingClass, listenerField.type, ownerInterfaces)
        ) {
            throw PatchException(
                "Unexpected listener IPUT_OBJECT field " +
                    "${listenerField.definingClass}->${listenerField.name}:${listenerField.type} " +
                    "at index $listenerPutIndex",
            )
        }
        b5Method.addInstructions(listenerPutIndex + 1, "return-void")

        // ── 9. Gatekeeper patches: read SharedPreferences to enforce all 9 switches ───
        //
        //  Every gatekeeper fingerprint pins returnType = "Z", verifies at least
        //  2 local registers, and uses 2-register SharedPreferences.contains().
        for (spec in ORIGIN_GATEKEEPER_SPECS) {
            val gatekeeperMethod = spec.toFingerprint().method
            requireLocalRegisters(
                method = gatekeeperMethod,
                minLocals = 2,
                label = "step 9 gatekeeper ${spec.switchKey} (${spec.anchorString})",
            )
            gatekeeperMethod.apply {
                removeInstructions(0, implementation!!.instructions.count())
                addInstructions(0, gatekeeperSmali(spec.policyKey, spec.polarity))
            }
        }
    }
}
