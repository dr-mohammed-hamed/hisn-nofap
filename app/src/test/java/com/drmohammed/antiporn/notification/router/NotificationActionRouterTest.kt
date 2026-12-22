package com.drmohammed.antiporn.notification.router

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NotificationActionRouterTest {

    @Test
    fun `parseApprovalsHubPayload parses lock unlock payload with ward and targetId`() {
        val target = NotificationActionRouter.parseApprovalsHubPayload("lock|ward-42|setting:incognito")
        assertEquals("ward-42", target.wardId)
        assertEquals("setting:incognito", target.targetLockId)
        assertNull(target.targetPackage)
    }

    @Test
    fun `parseApprovalsHubPayload preserves pipes inside lock targetId`() {
        val target = NotificationActionRouter.parseApprovalsHubPayload("lock|ward-42|app:limit|daily")
        assertEquals("ward-42", target.wardId)
        assertEquals("app:limit|daily", target.targetLockId)
        assertNull(target.targetPackage)
    }

    @Test
    fun `parseApprovalsHubPayload preserves legacy ward and package payload`() {
        val target = NotificationActionRouter.parseApprovalsHubPayload("ward-42|com.example.app")
        assertEquals("ward-42", target.wardId)
        assertEquals("com.example.app", target.targetPackage)
        assertNull(target.targetLockId)
    }

    @Test
    fun `parseApprovalsHubPayload handles ward-only and blank payloads`() {
        val wardOnly = NotificationActionRouter.parseApprovalsHubPayload("ward-42")
        assertEquals("ward-42", wardOnly.wardId)
        assertNull(wardOnly.targetPackage)
        assertNull(wardOnly.targetLockId)

        val empty = NotificationActionRouter.parseApprovalsHubPayload("   ")
        assertNull(empty.wardId)
        assertNull(empty.targetPackage)
        assertNull(empty.targetLockId)

        val nullPayload = NotificationActionRouter.parseApprovalsHubPayload(null)
        assertNull(nullPayload.wardId)
        assertNull(nullPayload.targetPackage)
        assertNull(nullPayload.targetLockId)
    }
}
