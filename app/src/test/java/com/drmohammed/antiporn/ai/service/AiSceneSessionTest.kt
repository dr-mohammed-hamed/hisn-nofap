package com.drmohammed.antiporn.ai.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiSceneSessionTest {

    private var clockMs = 1_000L
    private fun createSession() = AiSceneSession(clockMs = { clockMs })

    @Test
    fun sceneEntry_activatesSessionAndIssuesValidToken() {
        val session = createSession()
        assertFalse(session.isSceneActive())
        assertNull(session.issueFrameToken())

        val result = session.onTargetEnteredOrChanged(
            targetPackage = "com.browser.first",
            windowId = 10,
            displayId = 0,
            rotation = 0,
            sourceWidth = 416,
            sourceHeight = 924,
            windowBounds = AiSceneSession.SceneWindowBounds(0, 0, 1080, 2400),
            captureSource = AiSceneSession.CaptureSource.MEDIA_PROJECTION
        )

        assertTrue(result.transitioned)
        assertEquals(AiSceneSession.TransitionReason.SCENE_ENTERED, result.reason)
        assertTrue(session.isSceneActive())

        val token = session.issueFrameToken(capturedAtMs = 1_050L)
        assertNotNull(token)
        assertTrue(session.isTokenCurrent(token ?: error("Expected token")))
    }

    @Test
    fun switchingBetweenTwoTargetedApps_transitionsSceneAndInvalidatesOldToken() {
        val session = createSession()
        session.onTargetEnteredOrChanged(
            targetPackage = "com.browser.first",
            windowId = 10,
            captureSource = AiSceneSession.CaptureSource.MEDIA_PROJECTION
        )
        val firstToken = session.issueFrameToken() ?: error("Expected token")

        clockMs = 1_500L
        val switch = session.onTargetEnteredOrChanged(
            targetPackage = "com.browser.second",
            windowId = 20,
            captureSource = AiSceneSession.CaptureSource.MEDIA_PROJECTION
        )

        assertTrue(switch.transitioned)
        assertEquals(AiSceneSession.TransitionReason.PACKAGE_CHANGED, switch.reason)
        assertFalse(session.isTokenCurrent(firstToken))
        assertNotEquals(firstToken.sceneGenerationId, switch.identity.sceneGenerationId)
    }

    @Test
    fun repeatedEventsForSameTargetAndWindow_doNotRecreateScene() {
        val session = createSession()
        val first = session.onTargetEnteredOrChanged(
            targetPackage = "com.browser.first",
            windowId = 10,
            displayId = 0,
            rotation = 0
        )
        val token = session.issueFrameToken() ?: error("Expected token")

        val repeat = session.onTargetEnteredOrChanged(
            targetPackage = "com.browser.first",
            windowId = 10,
            displayId = 0,
            rotation = 0,
            sourceWidth = 416,
            sourceHeight = 924
        )

        assertFalse(repeat.transitioned)
        assertEquals(AiSceneSession.TransitionReason.UNCHANGED, repeat.reason)
        assertEquals(first.identity.sceneGenerationId, repeat.identity.sceneGenerationId)
        assertTrue(session.isTokenCurrent(token))
    }

    @Test
    fun displayRotationOrWindowChange_transitionsSceneAndInvalidatesToken() {
        val session = createSession()
        session.onTargetEnteredOrChanged(targetPackage = "com.browser.first", windowId = 1, displayId = 0, rotation = 0)
        val t1 = session.issueFrameToken() ?: error("Expected token")

        val rot = session.onTargetEnteredOrChanged(targetPackage = "com.browser.first", windowId = 1, displayId = 0, rotation = 1)
        assertTrue(rot.transitioned)
        assertEquals(AiSceneSession.TransitionReason.ROTATION_CHANGED, rot.reason)
        assertFalse(session.isTokenCurrent(t1))

        val t2 = session.issueFrameToken() ?: error("Expected token")
        val win = session.onTargetEnteredOrChanged(targetPackage = "com.browser.first", windowId = 2, displayId = 0, rotation = 1)
        assertTrue(win.transitioned)
        assertEquals(AiSceneSession.TransitionReason.WINDOW_CHANGED, win.reason)
        assertFalse(session.isTokenCurrent(t2))
    }

    @Test
    fun invalidatePolicyAndWorkerChanges_rejectStaleTokens() {
        val session = createSession()
        session.onTargetEnteredOrChanged(targetPackage = "com.browser.first", windowId = 1)
        val tokenBeforePolicy = session.issueFrameToken() ?: error("Expected token")

        assertTrue(session.updatePolicyRevision(2L))
        assertFalse(session.isTokenCurrent(tokenBeforePolicy))

        val tokenBeforeWorker = session.issueFrameToken() ?: error("Expected token")
        assertTrue(session.updateWorkerId(5L))
        assertFalse(session.isTokenCurrent(tokenBeforeWorker))

        val tokenBeforeInvalidate = session.issueFrameToken() ?: error("Expected token")
        session.invalidate(AiSceneSession.InvalidationReason.CONSENT_REVOKED)
        assertFalse(session.isSceneActive())
        assertFalse(session.isTokenCurrent(tokenBeforeInvalidate))
        assertEquals(AiSceneSession.InvalidationReason.CONSENT_REVOKED, session.lastInvalidationReason())
    }

    @Test
    fun isNoisePackageOrOverlay_ignoresSelfAndImeWindows() {
        assertTrue(AiSceneSession.isNoisePackageOrOverlay("com.drmohammed.antiporn", "com.drmohammed.antiporn"))
        assertTrue(AiSceneSession.isNoisePackageOrOverlay("com.google.android.inputmethod.latin", "com.drmohammed.antiporn"))
        assertTrue(AiSceneSession.isNoisePackageOrOverlay("com.any.pkg", "com.drmohammed.antiporn", isImeWindow = true))
        assertFalse(AiSceneSession.isNoisePackageOrOverlay("com.browser.first", "com.drmohammed.antiporn"))
    }

    @Test
    fun r05_captureSourceOrGeometryMismatch_rejectsStaleToken() {
        val session = createSession()
        session.onTargetEnteredOrChanged(
            targetPackage = "com.browser.first",
            windowId = 10,
            sourceWidth = 416,
            sourceHeight = 924,
            windowBounds = AiSceneSession.SceneWindowBounds(0, 100, 1080, 2300),
            captureSource = AiSceneSession.CaptureSource.MEDIA_PROJECTION
        )
        val token = session.issueFrameToken() ?: error("Expected token")
        assertTrue(session.isTokenCurrent(token))

        val wrongSource = token.copy(captureSource = AiSceneSession.CaptureSource.CLEAN_WINDOW)
        assertFalse(session.isTokenCurrent(wrongSource))

        val wrongGeom = token.copy(windowBounds = AiSceneSession.SceneWindowBounds(0, 200, 1080, 2200))
        assertFalse(session.isTokenCurrent(wrongGeom))

        val wrongSize = token.copy(sourceWidth = 924, sourceHeight = 416)
        assertFalse(session.isTokenCurrent(wrongSize))
    }
}
