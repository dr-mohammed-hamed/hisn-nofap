package com.drmohammed.antiporn.plus.domain

import android.content.ContextWrapper
import android.content.pm.PackageManager
import com.drmohammed.antiporn.plus.model.PlusIconId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlusIconSwitcherTest {

    private class FakeContext : ContextWrapper(null) {
        override fun getPackageName(): String = "com.drmohammed.antiporn"
        override fun getApplicationContext(): android.content.Context = this
    }

    private data class SetCall(val className: String, val state: Int, val flags: Int)

    @Test
    fun aliasMap_containsAllEightUniqueNonEmptyEntries() {
        assertEquals(PlusIconId.entries.size, PlusIconSwitcher.ALIAS_MAP.size)
        assertEquals(8, PlusIconSwitcher.ALIAS_MAP.size)
        val values = PlusIconSwitcher.ALIAS_MAP.values
        assertEquals(values.size, values.toSet().size)
        values.forEach { alias ->
            assertTrue("Alias must not be blank", alias.isNotBlank())
            assertTrue("Alias must use Launcher prefix", alias.startsWith("com.drmohammed.antiporn.Launcher"))
        }
    }

    @Test
    fun applyIcon_enablesTargetFirstThenDisablesAllOthersWithDontKillApp() {
        val switcher = PlusIconSwitcher(FakeContext())
        val calls = mutableListOf<SetCall>()
        switcher.componentSetter = { _, className, state, flags ->
            calls.add(SetCall(className, state, flags))
        }

        val ok = switcher.applyIcon(PlusIconId.STEALTH_NOTES)

        assertTrue(ok)
        assertEquals(8, calls.size)

        val first = calls.first()
        assertEquals("com.drmohammed.antiporn.LauncherStealthNotes", first.className)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, first.state)
        assertEquals(PackageManager.DONT_KILL_APP, first.flags)

        val others = calls.drop(1)
        assertEquals(7, others.size)
        others.forEach { call ->
            assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, call.state)
            assertEquals(PackageManager.DONT_KILL_APP, call.flags)
            assertTrue(call.className != first.className)
        }
    }

    @Test
    fun applyIcon_abortsDisablingOthersWhenEnablingTargetFails() {
        val switcher = PlusIconSwitcher(FakeContext())
        val calls = mutableListOf<SetCall>()
        switcher.componentSetter = { _, className, state, flags ->
            calls.add(SetCall(className, state, flags))
            if (state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                throw SecurityException("Simulated PM error")
            }
        }

        val ok = switcher.applyIcon(PlusIconId.PLUS_GOLD)

        assertFalse(ok)
        assertEquals(1, calls.size)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, calls.first().state)
    }

    @Test
    fun reconcileIconForEntitlement_revertsToDefaultWhenPlusExpires() {
        val switcher = PlusIconSwitcher(FakeContext())
        val states = mutableMapOf(
            "com.drmohammed.antiporn.LauncherDefault" to PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            "com.drmohammed.antiporn.LauncherStealthCalculator" to PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        )
        val calls = mutableListOf<SetCall>()
        switcher.componentStateGetter = { _, className ->
            states[className] ?: PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        switcher.componentSetter = { _, className, state, flags ->
            calls.add(SetCall(className, state, flags))
            states[className] = state
        }

        val ok = switcher.reconcileIconForEntitlement(
            isPlusActive = false,
            savedIcon = PlusIconId.STEALTH_CALCULATOR
        )

        assertTrue(ok)
        // Check-before-write skips the 6 aliases that are already DISABLED.
        assertEquals(2, calls.size)
        assertEquals("com.drmohammed.antiporn.LauncherDefault", calls.first().className)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, calls.first().state)
        assertEquals("com.drmohammed.antiporn.LauncherStealthCalculator", calls.last().className)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, calls.last().state)
        assertEquals(PlusIconId.DEFAULT, switcher.currentActiveIcon())
    }

    @Test
    fun reconcileIconForEntitlement_noOpsWhenFreeAndAlreadyDefault() {
        val switcher = PlusIconSwitcher(FakeContext())
        val calls = mutableListOf<SetCall>()
        switcher.componentStateGetter = { _, className ->
            if (className == "com.drmohammed.antiporn.LauncherDefault") {
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
        }
        switcher.componentSetter = { _, className, state, flags ->
            calls.add(SetCall(className, state, flags))
        }

        val ok = switcher.reconcileIconForEntitlement(
            isPlusActive = false,
            savedIcon = PlusIconId.DEFAULT
        )

        assertTrue(ok)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun currentActiveIcon_prefersExplicitlyEnabledAliasOverDefaultState() {
        val switcher = PlusIconSwitcher(FakeContext())
        switcher.componentStateGetter = { _, className ->
            when (className) {
                "com.drmohammed.antiporn.LauncherDefault" -> PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                "com.drmohammed.antiporn.LauncherStealthNotes" -> PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else -> PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
        }

        assertEquals(PlusIconId.STEALTH_NOTES, switcher.currentActiveIcon())
    }

    @Test
    fun applyIcon_returnsFalseWhenDisablingAnotherAliasFails() {
        val switcher = PlusIconSwitcher(FakeContext())
        switcher.componentStateGetter = { _, className ->
            when (className) {
                "com.drmohammed.antiporn.LauncherDefault" -> PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else -> PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
        }
        switcher.componentSetter = { _, className, state, _ ->
            if (state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED &&
                className == "com.drmohammed.antiporn.LauncherDefault"
            ) {
                throw SecurityException("Simulated disable error")
            }
        }

        val ok = switcher.applyIcon(PlusIconId.PLUS_EMERALD)

        assertFalse(ok)
    }
}
