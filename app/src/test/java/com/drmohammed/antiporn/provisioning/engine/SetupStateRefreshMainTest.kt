package com.drmohammed.antiporn.provisioning.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationTargetException

class SetupStateRefreshMainTest {

    private class Sdk30OnlyDpm {
        var noArgCalls = 0
        fun forceUpdateUserSetupComplete() {
            noArgCalls++
        }
    }

    private class Sdk31PlusDpm {
        val userIdCalls = mutableListOf<Int>()
        fun forceUpdateUserSetupComplete(userId: Int) {
            userIdCalls += userId
        }
    }

    private class DualOverloadDpm {
        var noArgCalls = 0
        val userIdCalls = mutableListOf<Int>()
        fun forceUpdateUserSetupComplete() {
            noArgCalls++
        }
        fun forceUpdateUserSetupComplete(userId: Int) {
            userIdCalls += userId
        }
    }

    private fun invokeParseUserId(args: Array<String>?): Int {
        val method = SetupStateRefreshMain::class.java.getDeclaredMethod("parseUserId", Array<String>::class.java)
        method.isAccessible = true
        return try {
            method.invoke(null, args) as Int
        } catch (ite: InvocationTargetException) {
            throw ite.targetException ?: ite
        }
    }

    private fun invokeForceUpdate(dpm: Any, userId: Int, sdkInt: Int) {
        val method = SetupStateRefreshMain::class.java.getDeclaredMethod(
            "invokeForceUpdate",
            Any::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType
        )
        method.isAccessible = true
        try {
            method.invoke(null, dpm, userId, sdkInt)
        } catch (ite: InvocationTargetException) {
            throw ite.targetException ?: ite
        }
    }

    @Test
    fun parseUserId_handlesDefaultsValidAndRejectsInvalid() {
        assertEquals(0, invokeParseUserId(null))
        assertEquals(0, invokeParseUserId(emptyArray()))
        assertEquals(0, invokeParseUserId(arrayOf("  ")))
        assertEquals(10, invokeParseUserId(arrayOf(" 10 ")))

        val negativeFailed = runCatching { invokeParseUserId(arrayOf("-1")) }.exceptionOrNull()
        assertTrue(negativeFailed is IllegalArgumentException)

        val nonNumericFailed = runCatching { invokeParseUserId(arrayOf("abc")) }.exceptionOrNull()
        assertTrue(nonNumericFailed is NumberFormatException)
    }

    @Test
    fun invokeForceUpdate_prefersApiMatchedOverloadAndFallsBack() {
        val sdk30Dpm = Sdk30OnlyDpm()
        invokeForceUpdate(sdk30Dpm, 0, 31)
        assertEquals(1, sdk30Dpm.noArgCalls)

        val sdk31Dpm = Sdk31PlusDpm()
        invokeForceUpdate(sdk31Dpm, 0, 30)
        assertEquals(listOf(0), sdk31Dpm.userIdCalls)

        val dual = DualOverloadDpm()
        invokeForceUpdate(dual, 0, 30)
        invokeForceUpdate(dual, 5, 31)
        assertEquals(1, dual.noArgCalls)
        assertEquals(listOf(5), dual.userIdCalls)
    }
}
