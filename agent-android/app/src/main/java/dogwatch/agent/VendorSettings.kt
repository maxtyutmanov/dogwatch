package dogwatch.agent

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * Many phone makers add their own app killers on top of Android's battery rules. They can't be
 * detected, but we can open the right settings screen. Component names are the commonly known ones
 * and differ between OS versions, so each is tried in turn, falling back to the app's info page.
 */
object VendorSettings {
    data class Vendor(val name: String, val slug: String, val hint: String, val screens: List<ComponentName>)

    fun current(): Vendor? {
        val m = Build.MANUFACTURER.lowercase()
        fun c(pkg: String, cls: String) = ComponentName(pkg, cls)
        return when {
            m in setOf("xiaomi", "redmi", "poco") -> Vendor(
                "Xiaomi", "xiaomi",
                "Turn on Autostart for Dogwatch and Tailscale, and set Battery saver to \"No restrictions\" (App info → Battery saver).",
                listOf(c("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
            )
            m in setOf("huawei", "honor") -> Vendor(
                "Huawei", "huawei",
                "In App launch, set Dogwatch and Tailscale to \"Manage manually\" with all three switches on.",
                listOf(
                    c("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                    c("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
                ),
            )
            m in setOf("oppo", "realme") -> Vendor(
                "Oppo / Realme", "oppo",
                "Allow Auto launch for Dogwatch and Tailscale, and set Battery usage to \"Allow background activity\".",
                listOf(
                    c("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                    c("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
                ),
            )
            m in setOf("vivo", "iqoo") -> Vendor(
                "Vivo", "vivo",
                "Allow background start / autostart for Dogwatch and Tailscale, and high background power use.",
                listOf(
                    c("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
                    c("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
                ),
            )
            m == "oneplus" -> Vendor(
                "OnePlus", "oneplus",
                "Turn off Battery optimisation and allow Auto-launch for Dogwatch and Tailscale.",
                listOf(c("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity")),
            )
            m == "samsung" -> Vendor(
                "Samsung", "samsung",
                "Battery → Background usage limits: add Dogwatch and Tailscale to \"Never sleeping apps\".",
                emptyList(),
            )
            else -> null
        }
    }

    /** Opens the vendor's screen (or app info). Returns false if nothing could be opened. */
    fun open(context: Context, vendor: Vendor): Boolean {
        for (screen in vendor.screens) {
            try {
                context.startActivity(Intent().setComponent(screen).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return true
            } catch (_: Exception) {
            }
        }
        return try {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    fun guideUrl(vendor: Vendor) = "https://dontkillmyapp.com/${vendor.slug}"
}
