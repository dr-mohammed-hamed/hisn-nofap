package com.drmohammed.antiporn.banking

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.drawable.Drawable
import androidx.annotation.VisibleForTesting
import timber.log.Timber
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class BankingAppCategory {
    BANKING,
    ZERO_RATED_TELECOM
}

/**
 * نموذج بيانات يمثل تطبيقاً بنكياً مثبتاً على جهاز المستخدم.
 */
data class InstalledBankingApp(
    val packageName: String,
    val appName: String,
    val icon: Drawable,
    val category: BankingAppCategory = BankingAppCategory.BANKING
)

/**
 * السجل المرجعي المعتمد والحصري لحزم التطبيقات البنكية والمصرفية الموثوقة (Banking App Whitelist Registry).
 * 
 * يمنع حدوث أي ثغرة أمنية أو التفاف عبر تقييد وضع التخفي المؤقت (Banking Cloak)
 * وحصره حصرياً في الحزم المدرجة هنا في الكود (Hardcoded Immutable Set).
 */
object BankingAppRegistry {

    private const val TAG = "AntiPorn_BankingRegistry"
    private const val PURE_BANKING_CACHE_TTL_MS = 10L * 60L * 1000L
    private const val PURE_BANKING_EMPTY_RETRY_TTL_MS = 15_000L

    private data class PureBankingCacheSnapshot(
        val packages: Set<String>,
        val cachedAtMs: Long,
        val ttlMs: Long,
        val generation: Long
    )

    private val pureBankingCacheGen = AtomicLong(0L)
    private val pureBankingCache = AtomicReference<PureBankingCacheSnapshot?>(null)

    @VisibleForTesting
    @Volatile
    internal var categoryIntentQueryOverride: ((PackageManager, String) -> List<ResolveInfo>)? = null

    fun invalidateCache() {
        pureBankingCacheGen.incrementAndGet()
        pureBankingCache.set(null)
    }

    @VisibleForTesting
    fun resetForTesting() {
        invalidateCache()
        categoryIntentQueryOverride = null
    }

    private fun safeElapsedRealtimeMs(): Long {
        return try {
            com.drmohammed.antiporn.core.time.TrustedTimeProvider.elapsedRealtimeProvider()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading elapsedRealtime; falling back to nanoTime")
            System.nanoTime() / 1_000_000L
        }
    }

    /**
     * القائمة البيضاء الثابتة للحزم البنكية والمحافظ الرقمية المعتمدة (مصر والدول العربية).
     * ملاحظة: يُحفظ نص الحزمة بحالة الأحرف الأصلية (Exact Case) لضمان التوافق مع PackageManager و BankingCloakManager.
     */
    val ALLOWED_BANKING_PACKAGES: Set<String> = BankingPackageAllowlist.ALLOWED_BANKING_PACKAGES

    private val ALL_ALLOWED_LOWERCASE_TO_CANONICAL: Map<String, String> =
        ALLOWED_BANKING_PACKAGES.associateBy { it.lowercase(Locale.ROOT) }

    /**
     * مجموعة الحزم المعتمدة بأحرف صغيرة للتحقق السريع (O(1)) دون التأثر بحالة الأحرف.
     */
    private val ALLOWED_PACKAGES_LOWERCASE: Set<String> = ALL_ALLOWED_LOWERCASE_TO_CANONICAL.keys

    /**
     * Telecom operator packages eligible for temporary Local DNS VPN per-app bypass
     * so they can open via carrier zero-rating without internet or balance.
     */
    val ZERO_RATED_TELECOM_PACKAGES: Set<String> = BankingPackageAllowlist.ZERO_RATED_TELECOM_PACKAGES

    private val ZERO_RATED_TELECOM_LOWERCASE: Set<String> =
        ZERO_RATED_TELECOM_PACKAGES.map { it.lowercase(Locale.ROOT) }.toSet()

    private val PURE_BANKING_LOWERCASE_TO_CANONICAL: Map<String, String> =
        ALLOWED_BANKING_PACKAGES
            .filter { it.lowercase(Locale.ROOT) !in ZERO_RATED_TELECOM_LOWERCASE }
            .associateBy { it.lowercase(Locale.ROOT) }

    fun isZeroRatedTelecom(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return packageName.trim().lowercase(Locale.ROOT) in ZERO_RATED_TELECOM_LOWERCASE
    }

    fun getCategory(packageName: String?): BankingAppCategory {
        return if (isZeroRatedTelecom(packageName)) {
            BankingAppCategory.ZERO_RATED_TELECOM
        } else {
            BankingAppCategory.BANKING
        }
    }

    /**
     * التحقق مما إذا كانت الحزمة تنتمي للقائمة المرجعية المعتمدة.
     */
    fun isAllowed(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return packageName.trim().lowercase(Locale.ROOT) in ALLOWED_PACKAGES_LOWERCASE
    }

    internal fun resolveLaunchablePackagesFromPm(
        pm: PackageManager,
        candidateCanonicalByLower: Map<String, String>
    ): Pair<Set<String>, Boolean> = BankingLaunchablePackageResolver.resolveLaunchablePackagesFromPm(
        pm = pm,
        candidateCanonicalByLower = candidateCanonicalByLower,
        categoryIntentQueryOverride = categoryIntentQueryOverride
    )

    /**
     * Returns installed packages from [ALLOWED_BANKING_PACKAGES] whose category is
     * [BankingAppCategory.BANKING] (excluding [BankingAppCategory.ZERO_RATED_TELECOM]),
     * without loading app labels or icons. Cached for 10 minutes (15 seconds for empty or
     * partial-error results) and invalidated on package changes.
     */
    fun getInstalledPureBankingPackages(context: Context): Set<String> {
        val nowMs = safeElapsedRealtimeMs()
        val startGen = pureBankingCacheGen.get()
        val cached = pureBankingCache.get()
        if (cached != null &&
            cached.generation == startGen &&
            nowMs - cached.cachedAtMs in 0 until cached.ttlMs
        ) {
            return cached.packages
        }

        val appContext = context.applicationContext ?: context
        val pm = try {
            appContext.packageManager
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Unable to access PackageManager for pure banking query")
            null
        } ?: return emptySet()

        val (found, hadTransientError) = resolveLaunchablePackagesFromPm(pm, PURE_BANKING_LOWERCASE_TO_CANONICAL)
        val immutableResult = found.toSet()
        if (!hadTransientError || immutableResult.isNotEmpty()) {
            val ttlMs = if (immutableResult.isEmpty() || hadTransientError) {
                PURE_BANKING_EMPTY_RETRY_TTL_MS
            } else {
                PURE_BANKING_CACHE_TTL_MS
            }
            val snapshot = PureBankingCacheSnapshot(
                packages = immutableResult,
                cachedAtMs = nowMs,
                ttlMs = ttlMs,
                generation = startGen
            )
            while (pureBankingCacheGen.get() == startGen) {
                val current = pureBankingCache.get()
                if (current != null && current.generation > startGen) break
                if (pureBankingCache.compareAndSet(current, snapshot)) break
            }
            if (pureBankingCacheGen.get() != startGen) {
                pureBankingCache.compareAndSet(snapshot, null)
            }
        }
        return immutableResult
    }

    /**
     * Returns `(packageName, appName)` for the primary installed banking app (InstaPay first,
     * then alphabetical by app name) without decoding app icons.
     */
    fun findPrimaryInstalledBankingAppMetadata(context: Context): Pair<String, String>? {
        val appContext = context.applicationContext ?: context
        val pm = try {
            appContext.packageManager
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Unable to access PackageManager for banking metadata query")
            null
        } ?: return null

        return BankingLaunchablePackageResolver.findPrimaryInstalledBankingAppMetadata(
            pm = pm,
            candidateCanonicalByLower = ALL_ALLOWED_LOWERCASE_TO_CANONICAL,
            categoryIntentQueryOverride = categoryIntentQueryOverride
        )
    }

    /**
     * استخراج قائمة التطبيقات البنكية المثبتة فعلياً على جهاز المستخدم والمطابقة للقائمة المرجعية.
     */
    fun getInstalledBankingApps(context: Context): List<InstalledBankingApp> {
        val appContext = context.applicationContext ?: context
        val pm = try {
            appContext.packageManager
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Unable to access PackageManager for banking apps query")
            null
        } ?: return emptyList()

        return BankingLaunchablePackageResolver.getInstalledBankingApps(
            pm = pm,
            candidateCanonicalByLower = ALL_ALLOWED_LOWERCASE_TO_CANONICAL,
            categoryIntentQueryOverride = categoryIntentQueryOverride,
            categoryResolver = ::getCategory
        )
    }
}
