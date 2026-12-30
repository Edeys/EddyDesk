package ai.muse.gadgeteverywhere

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.chaquo.python.Python
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Watches Android notifications on Pixel 4 without root:
 * 1) Exposes active notifications to Eddy via `phone.notifications`.
 * 2) Watches official `com.facebook.aura` (Muse from Meta) notifications to surface
 *    exact permission / approval prompts directly on Eddy's Golden-Shield OLED screen,
 *    and supports zero-switch 1-tap approval when inline notification actions exist.
 */
class RobotNotificationListener : NotificationListenerService() {

    data class MuseAlert(
        val key: String,
        val title: String,
        val text: String,
        val postedAt: Long,
        val contentIntent: PendingIntent?,
        val approveIntent: PendingIntent,
        val denyIntent: PendingIntent,
    )

    companion object {
        private const val TAG = "RobotNotif"

        @Volatile
        var instance: RobotNotificationListener? = null
            private set

        @Volatile
        var latestMuseAlert: MuseAlert? = null
            private set

        const val APPROVAL_TTL_MS = 120_000L

        val VIP_APPS: Map<String, String> = linkedMapOf(
            "com.zing.zalo" to "Zalo",
            "com.facebook.orca" to "Messenger",
            "com.facebook.mlite" to "Messenger",
            "com.facebook.pages.app" to "Business Suite",
            "com.facebook.katana" to "Facebook",
            "com.google.android.apps.messaging" to "SMS",
            "com.whatsapp" to "WhatsApp",
        )

        private val VIP_NOISE_RE = Regex(
            "(chat heads|bong bóng chat|đang kiểm tra tin nhắn|checking for new messages|đang đồng bộ|sao lưu|mã xác thực|mã đăng nhập|verification code|\\botp\\b|khuyến mãi|quảng cáo|voucher|ưu đãi|đang hoạt động|đang gửi|cuộc gọi đang diễn ra)",
            RegexOption.IGNORE_CASE,
        )

        private val vipExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "muse-vip-watcher").apply { isDaemon = true }
        }
        private val recentVipHashes = ConcurrentHashMap<String, Long>()
        @Volatile private var lastVipDispatchMs = 0L
        @Volatile var vipTriagedCount = 0; private set
        @Volatile var vipAlertedCount = 0; private set
        private const val VIP_DEDUPE_MS = 90_000L
        private const val VIP_COOLDOWN_MS = 20_000L

        fun vipStatusJson(context: Context): JSONObject {
            val apps = JSONArray()
            VIP_APPS.forEach { (pkg, name) -> apps.put(JSONObject().put("package", pkg).put("name", name)) }
            return JSONObject()
                .put("enabled", RobotState.vipWatcherEnabled(context))
                .put("listener_connected", isConnected())
                .put("watched_apps", apps)
                .put("triaged_count", vipTriagedCount)
                .put("alerted_count", vipAlertedCount)
        }

        fun isConnected(): Boolean = instance != null

        private fun liveAlert(sbn: StatusBarNotification): MuseAlert? {
            if (sbn.packageName != RobotState.OFFICIAL_MUSE_PACKAGE) return null
            return parseActions(sbn.key, sbn.postTime, sbn.notification, sbn.packageName)
        }

        internal fun parseActions(key: String, postedAt: Long, n: Notification, owner: String): MuseAlert? {
            if (System.currentTimeMillis() - postedAt !in 0L until APPROVAL_TTL_MS ||
                n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
            val actions = n.actions ?: return null
            if (actions.size != 2) return null
            fun action(allow: Boolean) = actions.singleOrNull {
                DeskPolicy.isDecision(it.title?.toString().orEmpty(), allow)
            }?.actionIntent?.takeIf { it.creatorPackage == owner }
            val yes = action(true) ?: return null
            val no = action(false) ?: return null
            if (yes == no) return null
            val extras = n.extras ?: return null
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
            val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
            @Suppress("DEPRECATION")
            val msgBundles = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            val latestMsg = msgBundles?.lastOrNull()?.let { it as? android.os.Bundle }
                ?.getCharSequence("text")?.toString()?.trim().orEmpty()
            val body = latestMsg.ifBlank {
                bigText.ifBlank {
                    extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
                }
            }
            val combined = listOf(title, body).filter { it.isNotBlank() }.joinToString(" — ")
            if (body.isBlank() || DeskPolicy.noDecisionNeeded(combined)) return null
            return MuseAlert(key, title, body, postedAt,
                n.contentIntent?.takeIf { it.creatorPackage == owner }, yes, no)
        }

        private fun stillActive(alert: MuseAlert): Boolean = try {
            val current = instance?.getActiveNotifications(arrayOf(alert.key))?.singleOrNull()
            current != null && liveAlert(current) == alert && latestMuseAlert === alert
        } catch (_: Exception) {
            false
        }

        fun tryDirectAction(approve: Boolean, expected: RobotState.Approval): Boolean {
            val alert = expected.alert ?: return false
            if (expected !== RobotState.approval || expected.reviewOnly ||
                expected.expiresAt <= System.currentTimeMillis() || !stillActive(alert)) return false
            return try {
                (if (approve) alert.approveIntent else alert.denyIntent).send()
                if (latestMuseAlert === alert) latestMuseAlert = null
                true
            } catch (e: Exception) {
                Log.w(TAG, "Direct notification action failed: ${e.javaClass.simpleName}")
                false
            }
        }

        /** Opens the exact Muse approval card via notification contentIntent, falling back to launcher. */
        fun openMuseApprovalCard(context: Context): Boolean {
            val pi = RobotState.approval?.alert?.takeIf(::stillActive)?.contentIntent
            if (pi != null) {
                try {
                    pi.send()
                    Log.i(TAG, "Opened Muse approval card via notification contentIntent")
                    return true
                } catch (e: Exception) {
                    Log.w(TAG, "contentIntent failed, falling back to launch: ${e.javaClass.simpleName}")
                }
            }
            return RobotState.openOfficialMuse(context)
        }

        fun listNotifications(limit: Int = 20, packageFilter: String = ""): JSONObject {
            val svc = instance ?: error("Notification access is not enabled for EddyDesk")
            val filter = packageFilter.trim().lowercase(Locale.ROOT)
            val maxItems = limit.coerceIn(1, 50)
            val active = try {
                svc.activeNotifications ?: emptyArray()
            } catch (e: Exception) {
                error("Could not read notifications: ${e.javaClass.simpleName}")
            }
            val pm = svc.packageManager
            val items = JSONArray()
            val sorted = active.sortedByDescending { it.postTime }
            for (sbn in sorted) {
                if (items.length() >= maxItems) break
                val pkg = sbn.packageName ?: continue
                if (pkg == svc.packageName) continue
                if (filter.isNotEmpty() && !pkg.lowercase(Locale.ROOT).contains(filter)) continue
                val n = sbn.notification ?: continue
                if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) continue
                val extras = n.extras
                val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
                val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
                val body = bigText.ifBlank {
                    extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
                }
                val subText = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
                if (title.isEmpty() && body.isEmpty()) continue
                val appLabel = try {
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                } catch (_: Exception) {
                    pkg
                }
                val actionLabels = JSONArray()
                n.actions?.forEach { act ->
                    val lbl = act.title?.toString()?.trim().orEmpty()
                    if (lbl.isNotEmpty()) actionLabels.put(lbl)
                }
                items.put(
                    JSONObject()
                        .put("package", pkg)
                        .put("app", appLabel)
                        .put("title", title.take(160))
                        .put("text", body.take(400))
                        .apply { if (subText.isNotEmpty()) put("sub_text", subText.take(120)) }
                        .put("post_time_ms", sbn.postTime)
                        .put("ongoing", sbn.isOngoing)
                        .put("is_muse", pkg == RobotState.OFFICIAL_MUSE_PACKAGE)
                        .put("actions", actionLabels),
                )
            }
            return JSONObject()
                .put("connected", true)
                .put("count", items.length())
                .put("notifications", items)
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        Log.i(TAG, "RobotNotificationListener connected")
        // A restart must not revive an old approval, or give it a fresh timeout.
        try {
            activeNotifications?.filter { it.packageName == RobotState.OFFICIAL_MUSE_PACKAGE &&
                System.currentTimeMillis() - it.postTime in 0L until APPROVAL_TTL_MS }
                ?.sortedBy { it.postTime }?.forEach { inspectMuseNotification(it) }
        } catch (_: Exception) {
        }
    }

    override fun onListenerDisconnected() {
        if (instance === this) {
            instance = null
            latestMuseAlert?.let { withdraw(it.key) }
        }
        Log.i(TAG, "RobotNotificationListener disconnected")
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        if (pkg == RobotState.OFFICIAL_MUSE_PACKAGE) {
            inspectMuseNotification(sbn)
            return
        }
        val vipAppName = VIP_APPS[pkg]
        if (vipAppName != null) {
            inspectVipNotification(sbn, pkg, vipAppName)
        }
    }

    private fun inspectVipNotification(sbn: StatusBarNotification, pkg: String, appName: String) {
        val appCtx = applicationContext
        if (!RobotState.vipWatcherEnabled(appCtx)) return
        if (sbn.isOngoing) return
        val n = sbn.notification ?: return
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        val extras = n.extras ?: return

        val sender = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        @Suppress("DEPRECATION")
        val msgBundles = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        val latestMsg = msgBundles?.lastOrNull()?.let { it as? android.os.Bundle }
            ?.getCharSequence("text")?.toString()?.trim().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        val body = latestMsg.ifBlank {
            bigText.ifBlank {
                extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
            }
        }
        if (body.length < 3 || (sender.isEmpty() && body.length < 8)) return
        val combined = "$sender $body"
        if (VIP_NOISE_RE.containsMatchIn(combined)) return

        val now = SystemClock.elapsedRealtime()
        val keyHash = "$pkg|${sender.take(40)}|${body.take(120)}"
        val prevAt = recentVipHashes[keyHash]
        if (prevAt != null && now - prevAt < VIP_DEDUPE_MS) return
        recentVipHashes[keyHash] = now
        if (recentVipHashes.size > 120) {
            recentVipHashes.entries.removeIf { now - it.value > VIP_DEDUPE_MS * 2 }
        }

        // During Pomodoro Focus DND: defer politely onto the Work board without speaking aloud
        if (PomodoroTimer.isFocusDnd()) {
            val cleanSender = sender.ifBlank { appName }
            PomodoroTimer.recordDeferred("[$appName] $cleanSender: ${body.take(70)}")
            DeskBoardStore.upsertTask(
                context = appCtx,
                title = "💬 [$appName] $cleanSender: ${body.take(55)}".take(88),
                detail = body.take(360),
                status = "todo",
                source = "vip",
            )
            return
        }

        if (RobotState.isQuietHours() || CallSession.isLive() || RobotState.approvalPending) return
        val conn = DeviceBridge.current?.connection?.optString("state") ?: GadgetService.lastState
        if (conn != "connected") return
        if (now - lastVipDispatchMs < VIP_COOLDOWN_MS) return
        lastVipDispatchMs = now
        vipTriagedCount++

        val cleanSender = sender.ifBlank { appName }.take(80)
        val cleanBody = body.take(450)
        Log.i(TAG, "VIP message queued for triage")
        vipExecutor.execute {
            try {
                Startup.ensurePython(appCtx)
                val raw = Python.getInstance().getModule("androidtv.proactive")
                    .callAttr("handle_vip_notification", appName, cleanSender, cleanBody, pkg)
                    .toString()
                val res = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
                if (res.optBoolean("alerted", false)) {
                    vipAlertedCount++
                    val summary = res.optString("summary", cleanBody).trim().ifBlank { cleanBody }
                    DeskBoardStore.upsertTask(
                        context = appCtx,
                        title = "💬 [$appName] $cleanSender".take(88),
                        detail = summary.take(360),
                        status = "todo",
                        source = "vip",
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "VIP triage failed: ${e.javaClass.simpleName}")
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (sbn.packageName != RobotState.OFFICIAL_MUSE_PACKAGE) return
        withdraw(sbn.key)
    }

    private fun withdraw(key: String) {
        val current = latestMuseAlert ?: return
        if (current.key != key) return
        latestMuseAlert = null
        RobotState.notificationRemoved(current)
    }

    private fun inspectMuseNotification(sbn: StatusBarNotification) {
        val alert = liveAlert(sbn)
        if (alert == null) {
            // Muse can replace a pending notification in place with a result.
            withdraw(sbn.key)
            return
        }
        if (alert == latestMuseAlert) return
        latestMuseAlert = alert
        RobotState.onMuseNotificationApproval(applicationContext, alert)
    }
}
