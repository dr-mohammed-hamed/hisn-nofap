package com.drmohammed.antiporn.pageshield.rules

import android.view.accessibility.AccessibilityNodeInfo
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import com.drmohammed.antiporn.pageshield.registry.PageEvaluationContext

/**
 * Hard-coded, non-overridable safety guard that blocks Page Shield from ever triggering
 * on authentication, 2FA, password entry, Android System Settings, or Hisn's own screens.
 *
 * Remote JSON rules CANNOT disable or bypass this guard.
 */
object PageShieldAuthExclusionGuard {

    private val EXCLUDED_PACKAGE_PREFIXES = setOf(
        "com.android.settings",
        "com.google.android.gms",
        "com.google.android.gsf",
        "com.android.systemui",
        "com.drmohammed.antiporn"
    )

    private val EXCLUDED_CLASS_FRAGMENTS = setOf(
        "LoginActivity",
        "AuthActivity",
        "TwoFactor",
        "PasswordActivity",
        "Credential",
        "BiometricPrompt",
        "ConfirmDeviceCredential",
        "SettingsActivity"
    )

    private const val MAX_SCAN_NODES = 80
    private const val MAX_SCAN_DEPTH = 6

    fun isExcluded(context: PageEvaluationContext): Boolean {
        val pkg = context.event?.packageName?.toString().orEmpty()
        if (isExcludedPackageOrClass(pkg, context.className)) {
            return true
        }
        val root = context.rootNode() ?: return false
        val rootPkg = root.packageName?.toString().orEmpty()
        if (isExcludedPackageOrClass(rootPkg, null)) {
            return true
        }
        return containsPasswordField(root)
    }

    internal fun isExcludedPackageOrClass(packageName: String?, className: String?): Boolean {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isNotEmpty() && EXCLUDED_PACKAGE_PREFIXES.any {
                pkg.equals(it, ignoreCase = true) || pkg.startsWith("$it.", ignoreCase = true)
            }
        ) {
            return true
        }
        val cls = className?.trim().orEmpty()
        if (cls.isNotEmpty() && EXCLUDED_CLASS_FRAGMENTS.any { cls.contains(it, ignoreCase = true) }) {
            return true
        }
        return false
    }

    private fun containsPasswordField(root: AccessibilityNodeInfo): Boolean {
        return AccessibilityTreeWalker.traverse(
            root = root,
            maxDepth = MAX_SCAN_DEPTH,
            maxNodes = MAX_SCAN_NODES,
            skipSensitiveNodes = false
        ) { node ->
            node.isPassword && node.isVisibleToUser
        }
    }
}
