package com.drmohammed.antiporn.notification.preferences

import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NotificationPreferenceResolverTest {

    @Test
    fun resolve_criticalChannel_alwaysReturnsNullEvenWithExplicitGroup() {
        NotificationCategory.entries.forEach { category ->
            assertNull(
                NotificationPreferenceGroup.resolve(
                    category = category,
                    channelId = NotificationRegistry.CHANNEL_ID_CRITICAL_ALERTS,
                    explicitGroup = NotificationPreferenceGroup.CURFEW
                )
            )
        }
    }

    @Test
    fun resolve_guardianApprovalsSystemAi_alwaysReturnNull() {
        val mandatoryCategories = listOf(
            NotificationCategory.GUARDIAN,
            NotificationCategory.APPROVALS,
            NotificationCategory.SYSTEM,
            NotificationCategory.AI
        )
        mandatoryCategories.forEach { category ->
            assertNull(
                NotificationPreferenceGroup.resolve(
                    category = category,
                    channelId = NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS
                )
            )
        }
    }

    @Test
    fun resolve_curfewOtaAnnouncements_mapToMatchingGroups() {
        assertEquals(
            NotificationPreferenceGroup.CURFEW,
            NotificationPreferenceGroup.resolve(
                category = NotificationCategory.CURFEW,
                channelId = NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS
            )
        )
        assertEquals(
            NotificationPreferenceGroup.OTA,
            NotificationPreferenceGroup.resolve(
                category = NotificationCategory.OTA,
                channelId = NotificationRegistry.CHANNEL_ID_OTA
            )
        )
        assertEquals(
            NotificationPreferenceGroup.ANNOUNCEMENTS,
            NotificationPreferenceGroup.resolve(
                category = NotificationCategory.ANNOUNCEMENTS,
                channelId = NotificationRegistry.CHANNEL_ID_ANNOUNCEMENTS
            )
        )
    }

    @Test
    fun resolve_shieldsOnInfoQuiet_mapsToQuietShields() {
        assertEquals(
            NotificationPreferenceGroup.QUIET_SHIELDS,
            NotificationPreferenceGroup.resolve(
                category = NotificationCategory.SHIELDS,
                channelId = NotificationRegistry.CHANNEL_ID_INFO_QUIET
            )
        )
    }

    @Test
    fun resolve_shieldsOnProtectionEventsWithoutExplicitGroup_returnsNullForSafety() {
        assertNull(
            NotificationPreferenceGroup.resolve(
                category = NotificationCategory.SHIELDS,
                channelId = NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS
            )
        )
    }

    @Test
    fun resolve_explicitGroup_overridesDefaultCategoryMapping() {
        assertEquals(
            NotificationPreferenceGroup.APP_TIMERS,
            NotificationPreferenceGroup.resolve(
                category = NotificationCategory.SHIELDS,
                channelId = NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
                explicitGroup = NotificationPreferenceGroup.APP_TIMERS
            )
        )
        assertEquals(
            NotificationPreferenceGroup.WAQFA,
            NotificationPreferenceGroup.resolve(
                category = NotificationCategory.SHIELDS,
                channelId = NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
                explicitGroup = NotificationPreferenceGroup.WAQFA
            )
        )
        assertEquals(
            NotificationPreferenceGroup.WARD_SELF_CONTROL,
            NotificationPreferenceGroup.resolve(
                category = NotificationCategory.GUARDIAN,
                channelId = NotificationRegistry.CHANNEL_ID_WARD_SELF_CONTROL,
                explicitGroup = NotificationPreferenceGroup.WARD_SELF_CONTROL
            )
        )
    }

    @Test
    fun resolve_guardianOnCriticalChannel_remainsMandatoryEvenWithWardSelfControl() {
        assertNull(
            NotificationPreferenceGroup.resolve(
                category = NotificationCategory.GUARDIAN,
                channelId = NotificationRegistry.CHANNEL_ID_CRITICAL_ALERTS,
                explicitGroup = NotificationPreferenceGroup.WARD_SELF_CONTROL
            )
        )
    }
}
