// Modified for EddyDesk by Edeys, 2026. See NOTICE for upstream credits.
package ai.muse.gadgeteverywhere

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.io.File

/** Restart the service at boot and after an app update, and restore Eddy's OLED face after reboot. */
class BootReceiver : BroadcastReceiver() {
    companion object {
        fun shouldStart(action: String?, paired: Boolean): Boolean =
            paired && (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED)

        internal fun handle(context: Context, action: String?, paired: Boolean) {
            if (!shouldStart(action, paired)) return
            WakeWord.deviceRestarted()
            GadgetService.start(context)
            // After a full device reboot, automatically bring Eddy's horizontal OLED face up
            // when overlay permission is granted so the desk robot recovers hands-free.
            if (action == Intent.ACTION_BOOT_COMPLETED && Settings.canDrawOverlays(context)) {
                val app = context.applicationContext
                Handler(Looper.getMainLooper()).postDelayed({
                    try {
                        app.startActivity(
                            Intent(app, RobotFaceActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                        )
                    } catch (_: Exception) {
                    }
                }, 4000L)
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        handle(context, intent.action, File(context.filesDir, "musegadget/pairing.json").exists())
    }
}
