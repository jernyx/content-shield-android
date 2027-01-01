package com.example.contentshield

import android.accessibilityservice.AccessibilityService
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.view.accessibility.AccessibilityEvent
import android.util.Log

class BlockerAccessibilityService : AccessibilityService() {

    private lateinit var dpm: DevicePolicyManager
    private lateinit var adminComponent: ComponentName
    private var lastHandledPackage: String? = null

    private val settingsPackages = setOf(
        "com.android.settings",
        "com.samsung.android.settings",
        "com.miui.securitycenter"
    )

    // Anchor text unique to the "Reset" screen on your device (heading + first list item).
    private val resetScreenAnchors = listOf(
        "Reset all settings",
        "Reset accessibility settings"
    )

    // Maps browser package names to their URL bar view IDs.
    // Fallback: scan all nodes for text starting with "http" or a known domain pattern.
    private val browserUrlBarIds = mapOf(
        "com.android.chrome"            to "com.android.chrome:id/url_bar",
        "com.chrome.beta"               to "com.chrome.beta:id/url_bar",
        "com.chrome.dev"                to "com.chrome.dev:id/url_bar",
        "com.chrome.canary"             to "com.chrome.canary:id/url_bar",
        "org.mozilla.firefox"           to "org.mozilla.firefox:id/mozac_browser_toolbar_url_view",
        "org.mozilla.firefox_beta"      to "org.mozilla.firefox_beta:id/mozac_browser_toolbar_url_view",
        "org.mozilla.fenix"             to "org.mozilla.fenix:id/mozac_browser_toolbar_url_view",
        "com.microsoft.emmx"            to "com.microsoft.emmx:id/url_bar",          // Edge
        "com.opera.browser"             to "com.opera.browser:id/url_field",
        "com.opera.mini.native"         to "com.opera.mini.native:id/url_field",
        "com.brave.browser"             to "com.brave.browser:id/url_bar",
        "com.duckduckgo.mobile.android" to "com.duckduckgo.mobile.android:id/omnibarTextInput",
        "com.sec.android.app.sbrowser"  to "com.sec.android.app.sbrowser:id/location_bar_edit_text", // Samsung
        "com.UCMobile.intl"             to "com.UCMobile.intl:id/webview_tab_url",    // UC Browser
        "com.kiwibrowser.browser"       to "com.kiwibrowser.browser:id/url_bar"
    )

    override fun onServiceConnected() {
        super.onServiceConnected()
        dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        adminComponent = ComponentName(this, MyDeviceAdminReceiver::class.java)
    }

    private fun getServiceDisplayLabel(): String {
        return try {
            val appInfo = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(appInfo).toString()
        } catch (e: Exception) {
            "Content Shield"
        }
    }

    private fun screenContainsSwitch(rootNode: android.view.accessibility.AccessibilityNodeInfo): Boolean {
        val switchNodes = rootNode.findAccessibilityNodeInfosByViewId("android:id/switch_widget")
        if (switchNodes.isNotEmpty()) {
            switchNodes.forEach { it.recycle() }
            return true
        }
        return hasSwitchClass(rootNode)
    }

    private fun hasSwitchClass(node: android.view.accessibility.AccessibilityNodeInfo): Boolean {
        if (node.className?.toString()?.contains("Switch") == true) return true
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = hasSwitchClass(child)
            child.recycle()
            if (found) return true
        }
        return false
    }

    // Returns the current URL visible in the browser's address bar, or null if not found.
    private fun extractBrowserUrl(pkg: String, rootNode: android.view.accessibility.AccessibilityNodeInfo): String? {
        // Try known view ID first (fast, zero tree traversal)
        val viewId = browserUrlBarIds[pkg]
        if (viewId != null) {
            val nodes = rootNode.findAccessibilityNodeInfosByViewId(viewId)
            if (nodes.isNotEmpty()) {
                val text = nodes[0].text?.toString()
                nodes.forEach { it.recycle() }
                if (!text.isNullOrBlank()) return text
            }
        }
        // Fallback: walk the tree looking for a node whose text looks like a URL.
        // This handles unknown browsers and Chrome's pre-fetch / reader-mode states.
        return findUrlInTree(rootNode)
    }

    private fun findUrlInTree(node: android.view.accessibility.AccessibilityNodeInfo): String? {
        val text = node.text?.toString()
        if (!text.isNullOrBlank() && looksLikeUrl(text)) return text
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findUrlInTree(child)
            child.recycle()
            if (found != null) return found
        }
        return null
    }

    private fun looksLikeUrl(text: String): Boolean {
        val t = text.trim()
        return t.startsWith("http://") || t.startsWith("https://") ||
                Regex("^[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}(/.*)?$").matches(t)
    }

    // Returns true if the URL matches a blocked entry that is not temporarily unblocked.
    // "example.com" blocks the whole site, including its subdomains.
    // "example.com/path" blocks only that path and what is under it.
    private fun isUrlBlocked(rawUrl: String, blockedUrls: Set<String>, prefs: android.content.SharedPreferences): Boolean {
        if (blockedUrls.isEmpty()) return false

        // Strip scheme and trailing slash for comparison
        val url = rawUrl.trim()
            .removePrefix("https://")
            .removePrefix("http://")
            .trimEnd('/')
            .lowercase()

        val nowMs = System.currentTimeMillis()

        for (pattern in blockedUrls) {
            val p = pattern.trim().lowercase().trimEnd('/')
            if (p.isBlank()) continue

            val matches = if (p.contains('/')) {
                val u = if (p.startsWith("www.")) url else url.removePrefix("www.")
                u == p || u.startsWith("$p/") || u.startsWith("$p?")
            } else {
                val host = url.substringBefore('/').substringBefore('?').substringBefore('#').substringBefore(':')
                val domain = p.removePrefix("www.")
                host == domain || host.endsWith(".$domain")
            }

            if (matches) {
                // Check if this pattern is currently temporarily unblocked
                val tempUntilMs = prefs.getLong("temp_unblock_until_url_$pattern", 0L)
                if (tempUntilMs > nowMs) {
                    Log.d("ContentShield", "URL temp-unblocked: $url matches $p, skipping block until $tempUntilMs")
                    continue
                }
                Log.d("ContentShield", "URL BLOCKED: $url matched pattern: $p")
                return true
            }
        }
        return false
    }

    // Checks all URL patterns that have a temporary unblock timer. If any have expired,
    // clears the pref so blocking resumes. Event-driven — no timers or alarms needed.
    private fun checkAndReApplyExpiredTempUrlUnblocks(prefs: android.content.SharedPreferences) {
        val blockedUrls = prefs.getStringSet("blocked_urls", emptySet()) ?: emptySet()
        if (blockedUrls.isEmpty()) return
        val nowMs = System.currentTimeMillis()
        val edit = prefs.edit()
        var changed = false
        for (url in blockedUrls) {
            val tempUntilMs = prefs.getLong("temp_unblock_until_url_$url", 0L)
            if (tempUntilMs > 0L && nowMs >= tempUntilMs) {
                edit.remove("temp_unblock_until_url_$url")
                changed = true
                Log.d("ContentShield", "URL temp unblock expired, re-blocking: $url")
            }
        }
        if (changed) edit.apply()
    }

    // Checks all packages that have a temporary unblock timer. If any have expired,
    // re-suspends them and clears the pref. Runs on every accessibility event — no
    // timers or alarms, purely event-driven.
    private fun checkAndReApplyExpiredTempUnblocks(prefs: android.content.SharedPreferences) {
        if (!::dpm.isInitialized || !dpm.isDeviceOwnerApp(packageName)) return
        val adminComponent = ComponentName(this, MyDeviceAdminReceiver::class.java)
        val blockedSet = prefs.getStringSet("blocked_packages", emptySet()) ?: emptySet()
        val nowMs = System.currentTimeMillis()
        val edit = prefs.edit()
        var changed = false
        for (pkg in blockedSet) {
            val tempUntilMs = prefs.getLong("temp_unblock_until_$pkg", 0L)
            if (tempUntilMs > 0L && nowMs >= tempUntilMs) {
                // Timer has expired — re-suspend the package
                try { dpm.setPackagesSuspended(adminComponent, arrayOf(pkg), true) } catch (_: Exception) {}
                edit.remove("temp_unblock_until_$pkg")
                changed = true
                Log.d("ContentShield", "Temp unblock expired, re-blocked: $pkg")
            }
        }
        if (changed) edit.apply()
    }

    private var foregroundPkg: String? = null
    private var pkgBeforeForeground: String? = null

    private var lastInviteDeclineMs = 0L

    // Remembers which app was in front before the current one.
    private fun trackForeground(pkg: String) {
        val keyboard = android.provider.Settings.Secure.getString(
            contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD
        )?.substringBefore('/')
        if (pkg == "com.android.systemui" || pkg == keyboard || pkg == foregroundPkg) return
        pkgBeforeForeground = foregroundPkg
        foregroundPkg = pkg
    }

    // Taps "No Thanks" once Discord's invite screen has actually loaded.
    private fun declineDiscordInvite() {
        if (!dpm.getUserRestrictions(adminComponent)
                .getBoolean(android.os.UserManager.DISALLOW_CONFIG_PRIVATE_DNS, false)) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastInviteDeclineMs < 1500) return // the screen is still closing

        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != "com.discord") return
        // Require both buttons so an unrelated "No Thanks" prompt is left alone
        if (root.findAccessibilityNodeInfosByText("Accept Invite").isEmpty()) return
        val decline = root.findAccessibilityNodeInfosByText("No Thanks").firstOrNull() ?: return

        var node: android.view.accessibility.AccessibilityNodeInfo? = decline
        while (node != null && !node.isClickable) node = node.parent
        val clicked = node?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true
        if (!clicked) performGlobalAction(GLOBAL_ACTION_BACK)
        lastInviteDeclineMs = now

        // If a browser sent the user here, leave Discord as well
        val previous = pkgBeforeForeground
        if (previous != null && (previous in browserUrlBarIds || isBrowserPackage(previous))) {
            android.os.Handler(mainLooper).postDelayed({ performGlobalAction(GLOBAL_ACTION_HOME) }, 500)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event?.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return

        val pkg = event.packageName?.toString() ?: return

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) trackForeground(pkg)
        if (pkg == "com.discord") declineDiscordInvite()

        // Check and re-apply any expired temporary unblocks on every event (event-driven,
        // no timers). This is the mechanism that auto-re-blocks after temp duration expires.
        val prefs = getSharedPreferences("ContentShieldPrefs", Context.MODE_PRIVATE)
        checkAndReApplyExpiredTempUnblocks(prefs)
        checkAndReApplyExpiredTempUrlUnblocks(prefs)

        // --- Settings tamper-protection (existing logic, unchanged) ---
        if (pkg in settingsPackages) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                val className = event.className?.toString() ?: ""
                val isSubSettingsScreen = className.endsWith("SubSettings")

                Log.d("ContentShield", "Window changed. pkg=$pkg className=$className")

                if (isSubSettingsScreen) {
                    val isUninstallBlocked = prefs.getBoolean("is_uninstall_blocked_enabled", false)

                    if (isUninstallBlocked) {
                        val rootNode = rootInActiveWindow
                        if (rootNode != null) {
                            val label = getServiceDisplayLabel()
                            val labelNodes = rootNode.findAccessibilityNodeInfosByText(label)
                            val hasLabel = labelNodes.isNotEmpty()
                            val hasSwitch = screenContainsSwitch(rootNode)

                            var isResetScreen = false
                            val resetNodesToRecycle = mutableListOf<android.view.accessibility.AccessibilityNodeInfo>()
                            for (anchor in resetScreenAnchors) {
                                val found = rootNode.findAccessibilityNodeInfosByText(anchor)
                                if (found.isNotEmpty()) {
                                    isResetScreen = true
                                    resetNodesToRecycle.addAll(found)
                                }
                            }

                            Log.d("ContentShield", "hasLabel=$hasLabel hasSwitch=$hasSwitch isResetScreen=$isResetScreen")

                            if (hasLabel || isResetScreen) {
                                Log.d("ContentShield", "MATCHED -> kicking home")
                                performGlobalAction(GLOBAL_ACTION_HOME)
                            }

                            labelNodes.forEach { it.recycle() }
                            resetNodesToRecycle.forEach { it.recycle() }
                            rootNode.recycle()
                        }
                    }
                }
            }
            return
        }

        // --- URL blocking (new) ---
        // Fires on both WINDOW_STATE_CHANGED (new tab/navigation) and
        // WINDOW_CONTENT_CHANGED (address bar typed/updated). Both are event-driven.
        if (pkg in browserUrlBarIds || isBrowserPackage(pkg)) {
            val blockedUrls = prefs.getStringSet("blocked_urls", emptySet()) ?: emptySet()

            if (blockedUrls.isNotEmpty()) {
                val rootNode = rootInActiveWindow
                if (rootNode != null) {
                    val url = extractBrowserUrl(pkg, rootNode)
                    rootNode.recycle()

                    if (url != null && isUrlBlocked(url, blockedUrls, prefs)) {
                        performGlobalAction(GLOBAL_ACTION_BACK)
                    }
                }
            }
            // Don't return here — fall through so app-blocking logic can also run if
            // somehow a browser package is in the blocked_packages list.
        }

        // --- Existing app blocking logic (unchanged) ---
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if (pkg == lastHandledPackage) return
        lastHandledPackage = pkg
        if (pkg == packageName) return

        val blockedSet = prefs.getStringSet("blocked_packages", emptySet()) ?: emptySet()
        if (pkg !in blockedSet) return

        // Don't kick home if this package is currently temporarily unblocked
        val tempUntilMs = prefs.getLong("temp_unblock_until_$pkg", 0L)
        if (tempUntilMs > System.currentTimeMillis()) return

        if (!::dpm.isInitialized || !dpm.isDeviceOwnerApp(packageName)) return

        performGlobalAction(GLOBAL_ACTION_HOME)

        try {
            dpm.setPackagesSuspended(adminComponent, arrayOf(pkg), true)
        } catch (_: Exception) {}
    }

    // Rough heuristic for detecting unknown browsers not in the map.
    // Checks common browser-related strings in the package name.
    private fun isBrowserPackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return lower.contains("browser") || lower.contains("chrome") ||
                lower.contains("firefox") || lower.contains("opera") ||
                lower.contains("safari") || lower.contains("navigator")
    }

    override fun onInterrupt() {}
}
