package com.drmohammed.antiporn.ui.accountability

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

class AppIconResolverTest {

    @Before
    fun setUp() {
        AppIconPlayStoreClient.clearNegativeMissCache()
    }

    @Test
    fun testColorIndexBoundarySafeguard() {
        val avatarColorsSize = 12
        val testHashes = intArrayOf(
            Int.MIN_VALUE,
            Int.MIN_VALUE + 1,
            -1234567,
            -1,
            0,
            1,
            1234567,
            Int.MAX_VALUE - 1,
            Int.MAX_VALUE
        )

        for (h in testHashes) {
            val colorIndex = (h and 0x7FFFFFFF) % avatarColorsSize
            assertTrue("Color index must be >= 0, was $colorIndex for hash $h", colorIndex >= 0)
            assertTrue("Color index must be < $avatarColorsSize, was $colorIndex for hash $h", colorIndex < avatarColorsSize)
        }
    }

    @Test
    fun testPackageSanitization() {
        val packageName = "com.example.app:name/sub#123"
        val safeName = packageName.replace("[^a-zA-Z0-9._-]".toRegex(), "_")
        assertEquals("com.example.app_name_sub_123", safeName)
    }

    @Test
    fun testClearSafeExecution() {
        // Must execute cleanly without exceptions
        AppIconResolver.clear()
    }

    @Test
    fun testAvatarCacheKeyDeterminism() {
        val appName = "YouTube Music"
        val pkg = "com.google.android.apps.youtube.music"
        val avatarColorsSize = 12
        val colorIndex1 = (pkg.hashCode() and 0x7FFFFFFF) % avatarColorsSize
        val letter1 = appName.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar() ?: '?'
        val key1 = "${letter1}_${colorIndex1}"

        val colorIndex2 = (pkg.hashCode() and 0x7FFFFFFF) % avatarColorsSize
        val letter2 = appName.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar() ?: '?'
        val key2 = "${letter2}_${colorIndex2}"

        assertEquals("Y", letter1.toString())
        assertEquals(key1, key2)
    }

    @Test
    fun testBuildCacheKeyIsolation() {
        val pkg = "com.whatsapp"
        val localKey = AppIconResolver.buildCacheKey(pkg, isLocalMode = true)
        val remoteKey = AppIconResolver.buildCacheKey(pkg, isLocalMode = false)

        assertEquals("local:$pkg", localKey)
        assertEquals("remote:$pkg", remoteKey)
        assertNotEquals(localKey, remoteKey)
    }

    @Test
    fun testResolveScopeSubdirSeparation() {
        val localSubdir = AppIconResolver.resolveScopeSubdir(isLocalMode = true)
        val remoteSubdir = AppIconResolver.resolveScopeSubdir(isLocalMode = false)

        assertEquals("local", localSubdir)
        assertEquals("remote", remoteSubdir)
        assertNotEquals(localSubdir, remoteSubdir)
    }

    @Test
    fun testShouldUseLocalPackageManagerGate() {
        assertTrue(AppIconResolver.shouldUseLocalPackageManager(isLocalMode = true))
        assertFalse(AppIconResolver.shouldUseLocalPackageManager(isLocalMode = false))
    }

    @Test
    fun testShouldUseLocalFallbackAfterRemoteMissGate() {
        assertTrue(AppIconResolver.shouldUseLocalFallbackAfterRemoteMiss(isLocalMode = false))
        assertFalse(AppIconResolver.shouldUseLocalFallbackAfterRemoteMiss(isLocalMode = true))
    }

    @Test
    fun testPlayStoreNegativeMissCacheTtl() {
        val pkg = "com.private.enterprise.app"
        val t0 = 1_000_000L

        assertFalse(AppIconPlayStoreClient.isNegativeCached(pkg, t0))

        AppIconPlayStoreClient.recordNegativeMiss(pkg, t0)

        assertTrue(AppIconPlayStoreClient.isNegativeCached(pkg, t0))
        assertTrue(
            AppIconPlayStoreClient.isNegativeCached(
                pkg,
                t0 + AppIconPlayStoreClient.NEGATIVE_MISS_TTL_MS - 1L
            )
        )
        assertFalse(
            AppIconPlayStoreClient.isNegativeCached(
                pkg,
                t0 + AppIconPlayStoreClient.NEGATIVE_MISS_TTL_MS
            )
        )
    }

    @Test
    fun testIsAllowedIconUrlValidation() {
        assertTrue(AppIconPlayStoreClient.isAllowedIconUrl("https://play-lh.googleusercontent.com/abc=s128"))
        assertTrue(AppIconPlayStoreClient.isAllowedIconUrl("https://lh3.googleusercontent.com/xyz"))
        assertTrue(AppIconPlayStoreClient.isAllowedIconUrl("https://yt3.ggpht.com/icon"))

        assertFalse(AppIconPlayStoreClient.isAllowedIconUrl("http://play-lh.googleusercontent.com/abc"))
        assertFalse(AppIconPlayStoreClient.isAllowedIconUrl("file:///etc/passwd"))
        assertFalse(AppIconPlayStoreClient.isAllowedIconUrl("https://evil.com/icon.png"))
        assertFalse(AppIconPlayStoreClient.isAllowedIconUrl("https://googleusercontent.com.evil.com/icon.png"))
        assertFalse(AppIconPlayStoreClient.isAllowedIconUrl("not a url"))
    }

    @Test
    fun testFetchIconRejectsInvalidPackageName() = runBlocking {
        var called = false
        val result = AppIconPlayStoreClient.fetchIcon("com.example&evil=1") {
            called = true
            fakeConnection(HttpURLConnection.HTTP_OK)
        }
        assertNull(result)
        assertFalse(called)
    }

    @Test
    fun testFetchIconRecordsNegativeMissOn404ButNotIOException() = runBlocking {
        val pkg404 = "com.missing.app"
        assertNull(
            AppIconPlayStoreClient.fetchIcon(pkg404) {
                fakeConnection(HttpURLConnection.HTTP_NOT_FOUND)
            }
        )
        assertTrue(AppIconPlayStoreClient.isNegativeCached(pkg404))

        val pkgIo = "com.network.fail"
        assertNull(
            AppIconPlayStoreClient.fetchIcon(pkgIo) {
                throw IOException("Network timeout")
            }
        )
        assertFalse(AppIconPlayStoreClient.isNegativeCached(pkgIo))
    }

    @Test
    fun testFetchIconCancellationDoesNotPoisonNegativeMissCache() = runBlocking {
        val pkg = "com.cancelled.app"
        var threwCancellation = false
        try {
            AppIconPlayStoreClient.fetchIcon(pkg) {
                throw CancellationException("Scrolled away")
            }
        } catch (_: CancellationException) {
            threwCancellation = true
        }
        assertTrue(threwCancellation)
        assertFalse(AppIconPlayStoreClient.isNegativeCached(pkg))
    }

    private fun fakeConnection(statusCode: Int): HttpURLConnection =
        object : HttpURLConnection(URL("https://play.google.com/store/apps/details")) {
            override fun connect() {}
            override fun disconnect() {}
            override fun usingProxy(): Boolean = false
            override fun getResponseCode(): Int = statusCode
            override fun getInputStream(): InputStream = InputStream.nullInputStream()
        }
}
