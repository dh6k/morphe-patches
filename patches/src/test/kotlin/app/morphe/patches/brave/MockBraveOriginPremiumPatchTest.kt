package app.morphe.patches.brave

import app.morphe.patcher.patch.PatchException
import app.morphe.patches.declaredField
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21c
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableTypeReference
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MockBraveOriginPremiumPatchTest {
    @Test
    fun `constStrings extracts string literals and ignores non-string or abstract methods`() {
        val methodWithStrings = ImmutableMethod(
            "Lorg/chromium/chrome/browser/brave_origin/OriginHelper;",
            "getIsSubscriptionActive",
            listOf(ImmutableMethodParameter("Lorg/chromium/chrome/browser/profiles/Profile;", emptySet(), null)),
            "Z",
            AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
            emptySet(),
            emptySet(),
            ImmutableMethodImplementation(
                3,
                listOf(
                    ImmutableInstruction21c(
                        Opcode.CONST_STRING,
                        0,
                        ImmutableStringReference("brave.origin.subscription_active_android"),
                    ),
                    ImmutableInstruction21c(
                        Opcode.CONST_CLASS,
                        1,
                        ImmutableTypeReference("Ljava/lang/String;"),
                    ),
                    ImmutableInstruction21c(
                        Opcode.CONST_STRING,
                        1,
                        ImmutableStringReference("getIsSubscriptionActive prefs are unavailable"),
                    ),
                    ImmutableInstruction10x(Opcode.RETURN_VOID),
                ),
                emptyList(),
                emptyList(),
            ),
        )
        assertEquals(
            listOf(
                "brave.origin.subscription_active_android",
                "getIsSubscriptionActive prefs are unavailable",
            ),
            methodWithStrings.constStrings(),
        )

        val abstractMethod = ImmutableMethod(
            "Lorg/chromium/chrome/browser/brave_origin/OriginHelper;",
            "abstractCheck",
            emptyList<ImmutableMethodParameter>(),
            "Z",
            AccessFlags.PUBLIC.value or AccessFlags.ABSTRACT.value,
            emptySet(),
            emptySet(),
            null,
        )
        assertEquals(emptyList(), abstractMethod.constStrings())
    }

    @Test
    fun `requireLocalRegisters enforces minimum locals and rejects missing implementation`() {
        val validStatic = ImmutableMethod(
            "Ltest/Gatekeeper;",
            "isDisabled",
            listOf(ImmutableMethodParameter("Lorg/chromium/chrome/browser/profiles/Profile;", emptySet(), null)),
            "Z",
            AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
            emptySet(),
            emptySet(),
            ImmutableMethodImplementation(3, listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)), emptyList(), emptyList()),
        )
        requireLocalRegisters(validStatic, minLocals = 2, label = "valid gatekeeper")

        val tooFewLocals = ImmutableMethod(
            "Ltest/Gatekeeper;",
            "isDisabled",
            listOf(ImmutableMethodParameter("Lorg/chromium/chrome/browser/profiles/Profile;", emptySet(), null)),
            "Z",
            AccessFlags.PUBLIC.value,
            emptySet(),
            emptySet(),
            ImmutableMethodImplementation(3, listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)), emptyList(), emptyList()),
        )
        assertFailsWith<PatchException> {
            requireLocalRegisters(tooFewLocals, minLocals = 2, label = "insufficient locals")
        }

        val noImpl = ImmutableMethod(
            "Ltest/Gatekeeper;",
            "isDisabled",
            emptyList<ImmutableMethodParameter>(),
            "Z",
            AccessFlags.PUBLIC.value or AccessFlags.ABSTRACT.value,
            emptySet(),
            emptySet(),
            null,
        )
        assertFailsWith<PatchException> {
            requireLocalRegisters(noImpl, minLocals = 2, label = "missing impl")
        }
    }

    @Test
    fun `step 4 fingerprint expects String then Profile parameter order`() {
        assertEquals("V", purchaseDataHookFingerprint.declaredField("returnType"))
        assertEquals(
            listOf(
                "Ljava/lang/String;",
                "Lorg/chromium/chrome/browser/profiles/Profile;",
            ),
            purchaseDataHookFingerprint.declaredField("parameters"),
        )
    }

    @Test
    fun `step 5 string matcher tolerates SkusService log literal drift`() {
        assertTrue(
            matchesRequestCredentialSummaryStrings(
                listOf(
                    "requestCredentialSummary profile is null or destroyed",
                    "SkusService is null, cannot request credential summary",
                ),
            ),
        )
        assertTrue(
            matchesRequestCredentialSummaryStrings(
                listOf(
                    "requestCredentialSummary: profile unavailable",
                    "SkusService unavailable while requesting credential summary",
                ),
            ),
        )
        assertFalse(
            matchesRequestCredentialSummaryStrings(
                listOf("requestCredentialSummary profile is null"),
            ),
        )
    }

    @Test
    fun `step 5 callback registers adjust for static versus instance methods`() {
        val staticSmali = requestCredentialSummarySmali(isStatic = true)
        assertTrue(staticSmali.contains("sget-object p0, Ljava/lang/Boolean;->TRUE:Ljava/lang/Boolean;"))
        assertTrue(staticSmali.contains("invoke-interface {p1, p0}, Lorg/chromium/base/Callback;->onResult(Ljava/lang/Object;)V"))
        assertTrue(staticSmali.contains("return-void"))

        val instanceSmali = requestCredentialSummarySmali(isStatic = false)
        assertTrue(instanceSmali.contains("sget-object p1, Ljava/lang/Boolean;->TRUE:Ljava/lang/Boolean;"))
        assertTrue(instanceSmali.contains("invoke-interface {p2, p1}, Lorg/chromium/base/Callback;->onResult(Ljava/lang/Object;)V"))
        assertFalse(instanceSmali.contains("p0"))
        assertTrue(instanceSmali.contains("return-void"))
    }

    @Test
    fun `constSmallIntSmali selects const_4 or const_16 by register width`() {
        assertEquals("const/4 v0, 0x0", constSmallIntSmali(0, 0))
        assertEquals("const/4 v15, 0x1", constSmallIntSmali(15, 1))
        assertEquals("const/16 v16, 0x0", constSmallIntSmali(16, 0))
        assertEquals("const/16 v255, 0x1", constSmallIntSmali(255, 1))
        assertFailsWith<PatchException> { constSmallIntSmali(-1, 0) }
        assertFailsWith<PatchException> { constSmallIntSmali(256, 0) }
        assertFailsWith<PatchException> { constSmallIntSmali(0, 8) }
    }

    @Test
    fun `localRegisterCount accounts for receiver and wide parameter words`() {
        assertEquals(2, localRegisterCount(registerCount = 2, isStatic = true, parameterTypes = emptyList()))
        assertEquals(2, localRegisterCount(registerCount = 3, isStatic = true, parameterTypes = listOf("LProfile;")))
        assertEquals(4, localRegisterCount(registerCount = 7, isStatic = false, parameterTypes = listOf("LPreference;", "Ljava/lang/Object;")))
        assertEquals(1, localRegisterCount(registerCount = 4, isStatic = false, parameterTypes = listOf("J")))
        assertEquals(0, localRegisterCount(registerCount = 2, isStatic = true, parameterTypes = listOf("D")))
    }

    @Test
    fun `resolveRestartInvokeSmali emits no-arg call, logs known snackbar skip, and rejects unknown signatures`() {
        assertEquals(
            "invoke-virtual {p0}, Lorg/chromium/chrome/browser/settings/BraveOriginPreferences;->c5()V",
            resolveRestartInvokeSmali(
                definingClass = "Lorg/chromium/chrome/browser/settings/BraveOriginPreferences;",
                methodName = "c5",
                parameterTypes = emptyList(),
            ),
        )

        val logged = mutableListOf<String>()
        assertEquals(
            "",
            resolveRestartInvokeSmali(
                definingClass = "Lorg/chromium/chrome/browser/settings/BraveOriginPreferences;",
                methodName = "p5",
                parameterTypes = listOf("I", "I"),
                onSkipLog = { logged += it },
            ),
        )
        assertEquals(1, logged.size)
        assertTrue(logged.single().contains("p5(II)V"))

        assertFailsWith<PatchException> {
            resolveRestartInvokeSmali(
                definingClass = "Lorg/chromium/chrome/browser/settings/BraveOriginPreferences;",
                methodName = "x5",
                parameterTypes = listOf("Ljava/lang/String;"),
            )
        }
    }

    @Test
    fun `isPreferenceListenerField validates Preference defining class and listener interface type`() {
        assertTrue(
            isPreferenceListenerField(
                definingClass = "Landroidx/preference/Preference;",
                fieldType = "Landroidx/preference/Preference\$OnPreferenceChangeListener;",
                ownerInterfaces = emptySet(),
            ),
        )
        assertTrue(
            isPreferenceListenerField(
                definingClass = "Landroidx/preference/Preference;",
                fieldType = "Lnzc;",
                ownerInterfaces = setOf("Lnzc;"),
            ),
        )
        assertFalse(
            isPreferenceListenerField(
                definingClass = "Lorg/chromium/chrome/browser/settings/BraveOriginPreferences;",
                fieldType = "Lnzc;",
                ownerInterfaces = setOf("Lnzc;"),
            ),
        )
        assertFalse(
            isPreferenceListenerField(
                definingClass = "Landroidx/preference/Preference;",
                fieldType = "Ljava/lang/String;",
                ownerInterfaces = setOf("Lnzc;"),
            ),
        )
    }

    @Test
    fun `applyOriginSwitchDefaults updates existing attributes and adds android defaultValue when missing`() {
        val xml = """
            <PreferenceScreen xmlns:android="http://schemas.android.com/apk/res/android">
                <SwitchPreference android:key="rewards_switch" android:defaultValue="false" />
                <SwitchPreference key="news_switch" defaultValue="false" />
                <SwitchPreference android:key="wallet_switch" />
                <SwitchPreference android:key="unrelated_switch" android:defaultValue="false" />
            </PreferenceScreen>
        """.trimIndent()
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(ByteArrayInputStream(xml.toByteArray()))

        val updated = applyOriginSwitchDefaults(doc, ORIGIN_SWITCH_KEYS)
        assertEquals(3, updated)

        val switches = doc.getElementsByTagName("SwitchPreference")
        val byKey = (0 until switches.length)
            .map { switches.item(it) as Element }
            .associateBy { it.getAttribute("android:key").ifEmpty { it.getAttribute("key") } }

        assertEquals("true", byKey.getValue("rewards_switch").getAttribute("android:defaultValue"))
        assertEquals("true", byKey.getValue("news_switch").getAttribute("defaultValue"))
        assertEquals("true", byKey.getValue("wallet_switch").getAttribute("android:defaultValue"))
        assertEquals("false", byKey.getValue("unrelated_switch").getAttribute("android:defaultValue"))
    }

    @Test
    fun `gatekeepers pin boolean return type and exact parameters for real Java gatekeepers`() {
        assertEquals(9, ORIGIN_SWITCH_KEYS.size)
        assertEquals(6, ORIGIN_GATEKEEPER_SPECS.size)
        assertEquals(
            setOf(
                "rewards_switch",
                "news_switch",
                "wallet_switch",
                "vpn_switch",
                "leo_ai_switch",
            ),
            ORIGIN_GATEKEEPER_SPECS.map { it.switchKey }.toSet(),
        )

        val nonGatekeeperAnchors = setOf(
            "brave.email_aliases.enabled",
            "brave.p3a.enabled",
            "brave.stats.reporting_enabled",
            "brave.web_discovery_enabled",
        )
        val preferenceChangeParams = listOf("Landroidx/preference/Preference;", "Ljava/lang/Object;")

        for (spec in ORIGIN_GATEKEEPER_SPECS) {
            assertFalse(
                spec.anchorString in nonGatekeeperAnchors,
                "Gatekeeper ${spec.switchKey} must not target non-gatekeeper pref ${spec.anchorString}",
            )

            val fingerprint = spec.toFingerprint()
            assertEquals(
                "Z",
                fingerprint.declaredField("returnType"),
                "Gatekeeper ${spec.switchKey} (${spec.anchorString}) must pin returnType=Z",
            )
            val params = fingerprint.declaredField("parameters")
            assertEquals(
                spec.parameters,
                params,
                "Gatekeeper ${spec.switchKey} (${spec.anchorString}) must pin exact parameters",
            )
            assertFalse(
                params == preferenceChangeParams,
                "Gatekeeper ${spec.switchKey} must never match OnPreferenceChangeListener",
            )

            val smali = gatekeeperSmali(spec.policyKey, spec.polarity)
            assertTrue(
                smali.contains("Landroid/content/SharedPreferences;->contains(Ljava/lang/String;)Z"),
                "Gatekeeper ${spec.switchKey} must use 2-register contains()",
            )
            assertTrue(
                smali.contains("\"${PREF_PREFIX}${spec.policyKey}\""),
                "Gatekeeper ${spec.switchKey} must preserve PREF_PREFIX key format",
            )
            assertFalse(
                smali.contains("v2"),
                "Gatekeeper ${spec.switchKey} must not require v2",
            )
            if (spec.polarity == GatekeeperPolarity.RETURNS_TRUE_WHEN_ENABLED) {
                assertTrue(smali.contains("xor-int/lit8 v0, v0, 0x1"))
            } else {
                assertFalse(smali.contains("xor-int/lit8"))
            }
        }
    }
}
