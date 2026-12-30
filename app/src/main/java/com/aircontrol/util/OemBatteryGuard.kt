package com.aircontrol.util

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.annotation.StringRes
import com.aircontrol.R
import java.util.Locale

/**
 * Helper for keeping AirControl alive in the background across aggressive OEM ROMs
 * (Samsung One UI, Xiaomi HyperOS/MIUI, Vivo Funtouch/OriginOS, Oppo ColorOS, OnePlus OxygenOS).
 */
object OemBatteryGuard {

    enum class OemFamily {
        SAMSUNG,
        XIAOMI,
        VIVO,
        OPPO_REALME,
        ONEPLUS,
        GENERIC,
    }

    fun detectOem(manufacturer: String = Build.MANUFACTURER ?: ""): OemFamily {
        val m = manufacturer.lowercase(Locale.ROOT)
        return when {
            m.contains("samsung") -> OemFamily.SAMSUNG
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") -> OemFamily.XIAOMI
            m.contains("vivo") || m.contains("iqoo") -> OemFamily.VIVO
            m.contains("oppo") || m.contains("realme") -> OemFamily.OPPO_REALME
            m.contains("oneplus") -> OemFamily.ONEPLUS
            else -> OemFamily.GENERIC
        }
    }

    @StringRes
    fun guidanceBodyRes(family: OemFamily = detectOem()): Int = when (family) {
        OemFamily.SAMSUNG -> R.string.oem_battery_hint_samsung
        OemFamily.XIAOMI -> R.string.oem_battery_hint_xiaomi
        OemFamily.VIVO -> R.string.oem_battery_hint_vivo
        OemFamily.OPPO_REALME -> R.string.oem_battery_hint_oppo
        OemFamily.ONEPLUS -> R.string.oem_battery_hint_oneplus
        OemFamily.GENERIC -> R.string.oem_battery_hint_generic
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean = runCatching {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        pm.isIgnoringBatteryOptimizations(context.packageName)
    }.getOrDefault(false)

    /** Opens the best available battery/background whitelist screen safely. */
    fun openBatterySettings(context: Context): Boolean {
        val unrestricted = isIgnoringBatteryOptimizations(context)
        val candidates = buildList {
            if (unrestricted) {
                addAll(oemVendorIntents())
            } else {
                add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                addAll(oemVendorIntents())
            }
            add(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null),
                ),
            )
        }
        val pm = context.packageManager
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val resolvable = runCatching { intent.resolveActivity(pm) != null }.getOrDefault(false)
            if (resolvable) {
                val started = runCatching { context.startActivity(intent); true }.getOrDefault(false)
                if (started) return true
            }
        }
        return false
    }

    private fun oemVendorIntents(): List<Intent> = when (detectOem()) {
        OemFamily.SAMSUNG -> listOf(
            Intent().setComponent(
                ComponentName(
                    "com.samsung.android.lool",
                    "com.samsung.android.sm.battery.ui.BatteryActivity",
                ),
            ),
            Intent().setComponent(
                ComponentName(
                    "com.samsung.android.sm",
                    "com.samsung.android.sm.ui.battery.BatteryActivity",
                ),
            ),
        )
        OemFamily.XIAOMI -> listOf(
            Intent().setComponent(
                ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity",
                ),
            ),
            Intent("miui.intent.action.OP_AUTO_START").addCategory(Intent.CATEGORY_DEFAULT),
        )
        OemFamily.VIVO -> listOf(
            Intent().setComponent(
                ComponentName(
                    "com.vivo.permissionmanager",
                    "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
                ),
            ),
            Intent().setComponent(
                ComponentName(
                    "com.iqoo.secure",
                    "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
                ),
            ),
        )
        OemFamily.OPPO_REALME -> listOf(
            Intent().setComponent(
                ComponentName(
                    "com.coloros.safecenter",
                    "com.coloros.safecenter.permission.startup.StartupAppListActivity",
                ),
            ),
            Intent().setComponent(
                ComponentName(
                    "com.oplus.battery",
                    "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity",
                ),
            ),
        )
        OemFamily.ONEPLUS -> listOf(
            Intent().setComponent(
                ComponentName(
                    "com.oneplus.security",
                    "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity",
                ),
            ),
            Intent().setComponent(
                ComponentName(
                    "com.oplus.battery",
                    "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity",
                ),
            ),
        )
        OemFamily.GENERIC -> emptyList()
    }
}
