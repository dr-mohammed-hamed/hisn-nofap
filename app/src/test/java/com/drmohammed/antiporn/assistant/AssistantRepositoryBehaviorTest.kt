package com.drmohammed.antiporn.assistant

import com.drmohammed.antiporn.assistant.domain.AssistantMode
import com.drmohammed.antiporn.assistant.domain.AssistantTone
import com.drmohammed.antiporn.assistant.domain.AssistantVerbosity
import com.drmohammed.antiporn.assistant.domain.SendMessageOutcome
import org.junit.Assert.assertEquals
import org.junit.Test

class AssistantRepositoryBehaviorTest {

    @Test
    fun `AssistantMode fromWireName falls back to CHAT for unknown values`() {
        assertEquals(AssistantMode.URGE, AssistantMode.fromWireName("urge"))
        assertEquals(AssistantMode.LOOPHOLE_AUDIT, AssistantMode.fromWireName(" LOOPHOLE_AUDIT "))
        assertEquals(AssistantMode.DO_SETUP, AssistantMode.fromWireName("do_setup"))
        assertEquals(AssistantMode.RECOVERY_COACH, AssistantMode.fromWireName("recovery_coach"))
        assertEquals(AssistantMode.CHAT, AssistantMode.fromWireName("unknown"))
        assertEquals(AssistantMode.CHAT, AssistantMode.fromWireName(null))
    }

    @Test
    fun `AssistantVerbosity and AssistantTone fromWireName fall back to defaults`() {
        assertEquals(AssistantVerbosity.CONCISE, AssistantVerbosity.fromWireName("concise"))
        assertEquals(AssistantVerbosity.BALANCED, AssistantVerbosity.fromWireName("unknown"))
        assertEquals(AssistantTone.DIRECT, AssistantTone.fromWireName("direct"))
        assertEquals(AssistantTone.SUPPORTIVE, AssistantTone.fromWireName(null))
    }

    @Test
    fun `SendMessageOutcome Error carries failedUserText for draft recovery`() {
        val err = SendMessageOutcome.Error(502, "Upstream failed", failedUserText = "My unsent prompt")
        val paused = SendMessageOutcome.ServicePaused("Paused", failedUserText = "Urge draft")
        val limited = SendMessageOutcome.RateLimited(30, "Too fast", failedUserText = "Rate draft")

        assertEquals("My unsent prompt", err.failedUserText)
        assertEquals("Urge draft", paused.failedUserText)
        assertEquals("Rate draft", limited.failedUserText)
    }
}
