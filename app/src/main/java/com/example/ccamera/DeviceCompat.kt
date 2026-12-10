package com.example.ccamera

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Range

enum class OemFamily {
    SAMSUNG,
    XIAOMI,
    BBK_COLOROS,
    VIVO,
    HUAWEI_HONOR,
    GOOGLE_PIXEL,
    GENERIC
}

object DeviceCompat {

    fun oemFamily(): OemFamily {
        val m = (Build.MANUFACTURER ?: "").lowercase()
        val b = (Build.BRAND ?: "").lowercase()
        return when {
            m.contains("samsung") || b.contains("samsung") -> OemFamily.SAMSUNG
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") || m.contains("blackshark") ||
                b.contains("xiaomi") || b.contains("redmi") || b.contains("poco") || b.contains("blackshark") -> OemFamily.XIAOMI
            m.contains("oppo") || m.contains("oneplus") || m.contains("realme") ||
                b.contains("oppo") || b.contains("oneplus") || b.contains("realme") -> OemFamily.BBK_COLOROS
            m.contains("vivo") || m.contains("iqoo") || b.contains("vivo") || b.contains("iqoo") -> OemFamily.VIVO
            m.contains("huawei") || m.contains("honor") || b.contains("huawei") || b.contains("honor") -> OemFamily.HUAWEI_HONOR
            m.contains("google") || b.contains("google") -> OemFamily.GOOGLE_PIXEL
            else -> OemFamily.GENERIC
        }
    }

    fun isSamsung(): Boolean = oemFamily() == OemFamily.SAMSUNG
    fun isXiaomi(): Boolean = oemFamily() == OemFamily.XIAOMI

    fun hasAggressiveBatteryKiller(): Boolean = when (oemFamily()) {
        OemFamily.XIAOMI, OemFamily.BBK_COLOROS, OemFamily.VIVO, OemFamily.HUAWEI_HONOR -> true
        else -> false
    }

    fun oemLabel(): String = when (oemFamily()) {
        OemFamily.SAMSUNG -> "Samsung"
        OemFamily.XIAOMI -> "Xiaomi / HyperOS"
        OemFamily.BBK_COLOROS -> "OPPO / OnePlus / realme"
        OemFamily.VIVO -> "vivo / iQOO"
        OemFamily.HUAWEI_HONOR -> "Huawei / Honor"
        OemFamily.GOOGLE_PIXEL -> "Google Pixel"
        OemFamily.GENERIC -> Build.MANUFACTURER?.takeIf { it.isNotBlank() } ?: "Android"
    }

    fun findPrimaryCameraId(manager: CameraManager, facing: Int): String? {
        val preferredId = if (facing == CameraCharacteristics.LENS_FACING_BACK) "0" else "1"
        val ids = try {
            manager.cameraIdList
        } catch (_: Exception) {
            return null
        }
        var firstMatch: String? = null
        for (id in ids) {
            val ch = try {
                manager.getCameraCharacteristics(id)
            } catch (_: Exception) {
                continue
            }
            if (ch.get(CameraCharacteristics.LENS_FACING) == facing) {
                if (id == preferredId) return id
                if (firstMatch == null) firstMatch = id
            }
        }
        return firstMatch
    }

    fun getLogicalZoomRange(manager: CameraManager?, cameraId: String?): Range<Float>? {
        if (manager == null || cameraId.isNullOrBlank() || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return null
        }
        return try {
            manager.getCameraCharacteristics(cameraId).get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        } catch (_: Exception) {
            null
        }
    }

    fun findHardwareEncoders(mimeType: String): List<String> {
        val hw = mutableListOf<String>()
        val sw = mutableListOf<String>()
        try {
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            for (info in infos) {
                if (!info.isEncoder) continue
                val supportsMime = info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }
                if (!supportsMime) continue
                val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isHardwareAccelerated
                } else {
                    val lower = info.name.lowercase()
                    !lower.startsWith("omx.google.") && !lower.startsWith("c2.android.") && !lower.contains(".sw.")
                }
                if (isHw) hw.add(info.name) else sw.add(info.name)
            }
        } catch (_: Exception) {}
        return hw + sw
    }

    fun isEncoderSizeSupported(
        codecName: String,
        mimeType: String,
        width: Int,
        height: Int,
        fps: Int
    ): Boolean {
        return try {
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            val info = infos.firstOrNull { it.name == codecName && it.isEncoder } ?: return true
            val caps = info.getCapabilitiesForType(mimeType) ?: return true
            val vCaps = caps.videoCapabilities ?: return true
            if (fps > 0 && vCaps.areSizeAndRateSupported(width, height, fps.toDouble())) {
                true
            } else {
                vCaps.isSizeSupported(width, height)
            }
        } catch (_: Exception) {
            true
        }
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isIgnoringBatteryOptimizations(context.packageName) ?: true
        } catch (_: Exception) {
            true
        }
    }

    fun openOemBackgroundSettings(context: Context): Boolean {
        val oemIntents = when (oemFamily()) {
            OemFamily.XIAOMI -> listOf(
                Intent().setComponent(
                    ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
                ),
                Intent().setComponent(
                    ComponentName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity")
                ).putExtra("package_name", context.packageName)
                    .putExtra("package_label", context.applicationInfo.loadLabel(context.packageManager)),
                Intent().setComponent(
                    ComponentName("com.miui.securitycenter", "com.miui.powercenter.PowerSettings")
                )
            )
            OemFamily.BBK_COLOROS -> listOf(
                Intent().setComponent(
                    ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")
                ),
                Intent().setComponent(
                    ComponentName("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerConsumptionActivity")
                ),
                Intent().setComponent(
                    ComponentName("com.coloros.oppoguardelf", "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity")
                )
            )
            OemFamily.VIVO -> listOf(
                Intent().setComponent(
                    ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManagerActivity")
                ),
                Intent().setComponent(
                    ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")
                )
            )
            OemFamily.HUAWEI_HONOR -> listOf(
                Intent().setComponent(
                    ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")
                ),
                Intent().setComponent(
                    ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity")
                )
            )
            else -> emptyList()
        }

        for (intent in oemIntents) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return true
            } catch (_: Exception) {}
        }

        if (!isIgnoringBatteryOptimizations(context)) {
            try {
                val batteryIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(batteryIntent)
                return true
            } catch (_: Exception) {}
        }

        return try {
            val detailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(detailsIntent)
            true
        } catch (_: Exception) {
            false
        }
    }
}
