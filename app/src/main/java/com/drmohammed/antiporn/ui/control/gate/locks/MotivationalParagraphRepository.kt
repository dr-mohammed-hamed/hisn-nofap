package com.drmohammed.antiporn.ui.control.gate.locks

import android.content.Context
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber
import java.io.InputStream
import java.util.Locale
import kotlin.random.Random

data class MotivationalParagraphItem(
    val id: String,
    val arabic: String,
    val english: String
) {
    fun textForLanguage(languageCode: String): String =
        if (languageCode.lowercase(Locale.ROOT).startsWith("ar")) arabic else english
}

class MotivationalParagraphRepository @VisibleForTesting internal constructor(
    private val assetStreamProvider: () -> InputStream
) {
    constructor(context: Context) : this(
        assetStreamProvider = {
            (context.applicationContext ?: context).assets.open(ASSET_FILE_NAME)
        }
    )

    private val loadMutex = Mutex()

    @Volatile
    private var cachedItems: List<MotivationalParagraphItem>? = null

    suspend fun loadParagraphs(): List<MotivationalParagraphItem> = withContext(Dispatchers.IO) {
        cachedItems?.let { return@withContext it }
        loadMutex.withLock {
            cachedItems?.let { return@withLock it }
            val loaded = try {
                assetStreamProvider().use { stream ->
                    val raw = stream.bufferedReader(Charsets.UTF_8).readText()
                    parseJson(raw)
                }
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed to load $ASSET_FILE_NAME, using fallback")
                emptyList()
            }
            val result = loaded.ifEmpty { listOf(FALLBACK_ITEM) }
            cachedItems = result
            result
        }
    }

    suspend fun pickRandomParagraph(
        languageCode: String = Locale.getDefault().language,
        excludeId: String? = null
    ): MotivationalParagraphItem {
        val all = loadParagraphs()
        val candidates = if (all.size > 1 && !excludeId.isNullOrBlank()) {
            all.filterNot { it.id == excludeId }.ifEmpty { all }
        } else {
            all
        }
        return candidates[Random.nextInt(candidates.size)]
    }

    fun normalizeForComparison(raw: String): String {
        val stripped = raw
            .replace(ARABIC_TASHKEEL_REGEX, "")
            .replace(ALEF_VARIANTS_REGEX, "ا")
            .replace('ة', 'ه')
            .replace('ى', 'ي')
            .replace(PUNCTUATION_REGEX, "")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
        return stripped.lowercase(Locale.ROOT)
    }

    private fun parseJson(raw: String): List<MotivationalParagraphItem> {
        val root = JSONObject(raw)
        val array = root.optJSONArray("paragraphs") ?: return emptyList()
        val items = ArrayList<MotivationalParagraphItem>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val id = obj.optString("id").trim()
            val ar = obj.optString("ar").trim()
            val en = obj.optString("en").trim()
            if (id.isNotEmpty() && ar.isNotEmpty() && en.isNotEmpty()) {
                items.add(MotivationalParagraphItem(id = id, arabic = ar, english = en))
            }
        }
        return items
    }

    companion object {
        private const val TAG = "MotivationalParagraphRepo"
        const val ASSET_FILE_NAME = "self_control_paragraphs.json"
        private val ARABIC_TASHKEEL_REGEX = Regex("[\\u064B-\\u065F\\u0670]")
        private val ALEF_VARIANTS_REGEX = Regex("[أإآ]")
        private val PUNCTUATION_REGEX = Regex("[،,.؛;:!؟?\\-_\"'\\u060C\\u061B\\u061F]")
        private val WHITESPACE_REGEX = Regex("\\s+")

        private val FALLBACK_ITEM = MotivationalParagraphItem(
            id = "fallback",
            arabic = "وقتي أمانة غالية لن أفرط فيها من أجل متعة عابرة سرعان ما تترك في نفسي الندم والفتور، فأنا أصنع مستقبلي اليوم بقراراتي الواعية وانضباطي المستمر.",
            english = "My time is a precious trust that I refuse to trade for fleeting distraction that leaves only regret and fatigue. I build my future today through deliberate choices and steady discipline."
        )
    }
}
