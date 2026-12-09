package com.drmohammed.antiporn.cloud.fcm

import android.content.Context
import android.content.ContextWrapper
import com.drmohammed.antiporn.core.locale.AppLanguage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class FcmTopicSubscriptionManagerTest {

    @Test
    fun resolveDesiredLanguageTopic_returnsLangArWhenArabicActive() {
        assertEquals(
            FcmTopicSubscriptionManager.TOPIC_LANG_AR,
            FcmTopicSubscriptionManager.resolveDesiredLanguageTopic(
                selectedLanguage = AppLanguage.ARABIC,
                contextLanguage = "en",
                defaultLocaleLanguage = "en"
            )
        )
        assertEquals(
            FcmTopicSubscriptionManager.TOPIC_LANG_AR,
            FcmTopicSubscriptionManager.resolveDesiredLanguageTopic(
                selectedLanguage = AppLanguage.SYSTEM,
                contextLanguage = "ar",
                defaultLocaleLanguage = "en"
            )
        )
        assertEquals(
            FcmTopicSubscriptionManager.TOPIC_LANG_AR,
            FcmTopicSubscriptionManager.resolveDesiredLanguageTopic(
                selectedLanguage = AppLanguage.SYSTEM,
                contextLanguage = null,
                defaultLocaleLanguage = "ar-EG"
            )
        )
    }

    @Test
    fun resolveDesiredLanguageTopic_returnsLangEnWhenEnglishActive() {
        assertEquals(
            FcmTopicSubscriptionManager.TOPIC_LANG_EN,
            FcmTopicSubscriptionManager.resolveDesiredLanguageTopic(
                selectedLanguage = AppLanguage.ENGLISH,
                contextLanguage = "ar",
                defaultLocaleLanguage = "ar"
            )
        )
        assertEquals(
            FcmTopicSubscriptionManager.TOPIC_LANG_EN,
            FcmTopicSubscriptionManager.resolveDesiredLanguageTopic(
                selectedLanguage = AppLanguage.SYSTEM,
                contextLanguage = "en",
                defaultLocaleLanguage = "ar"
            )
        )
        assertEquals(
            FcmTopicSubscriptionManager.TOPIC_LANG_EN,
            FcmTopicSubscriptionManager.resolveDesiredLanguageTopic(
                selectedLanguage = AppLanguage.SYSTEM,
                contextLanguage = null,
                defaultLocaleLanguage = "en-US"
            )
        )
    }

    @Test
    fun syncTopicsSuspend_returnsFalseGracefullyWhenFirebaseNotInitialized() = runBlocking {
        val fakeContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }

        val result = FcmTopicSubscriptionManager.syncTopicsSuspend(fakeContext)
        assertFalse("Expected false when FirebaseApp is not initialized", result)
    }
}
