package com.drmohammed.antiporn.core.util

import android.app.AppOpsManager
import android.content.Context
import android.content.ContextWrapper
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageStatsAccessCheckerTest {

    private fun dummyContext(): Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
        override fun getSystemService(name: String): Any? = null
    }

    @Test
    fun hasUsageStatsPermission_returnsTrueOnlyForModeAllowed() {
        val context = dummyContext()
        try {
            UsageStatsAccessChecker.checkOpModeOverride = { AppOpsManager.MODE_ALLOWED }
            assertTrue(UsageStatsAccessChecker.hasUsageStatsPermission(context))

            UsageStatsAccessChecker.checkOpModeOverride = { AppOpsManager.MODE_IGNORED }
            assertFalse(UsageStatsAccessChecker.hasUsageStatsPermission(context))

            UsageStatsAccessChecker.checkOpModeOverride = { AppOpsManager.MODE_DEFAULT }
            assertFalse(UsageStatsAccessChecker.hasUsageStatsPermission(context))

            UsageStatsAccessChecker.checkOpModeOverride = { AppOpsManager.MODE_ERRORED }
            assertFalse(UsageStatsAccessChecker.hasUsageStatsPermission(context))
        } finally {
            UsageStatsAccessChecker.checkOpModeOverride = null
        }
    }

    @Test
    fun hasUsageStatsPermission_returnsFalseWhenAppOpsManagerIsNull() {
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
            override fun getSystemService(name: String): Any? = null
        }

        assertFalse(UsageStatsAccessChecker.hasUsageStatsPermission(context))
    }

    @Test
    fun hasUsageStatsPermission_returnsFalseWhenSystemServiceThrows() {
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
            override fun getSystemService(name: String): Any? {
                throw SecurityException("appops unavailable")
            }
        }

        assertFalse(UsageStatsAccessChecker.hasUsageStatsPermission(context))
    }
}
