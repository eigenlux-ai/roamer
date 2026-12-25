package com.eigenlux.roamer.core

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.telephony.CarrierConfigManager
import android.telephony.CarrierConfigManager.KEY_CARRIER_NAME_OVERRIDE_BOOL
import android.telephony.CarrierConfigManager.KEY_CARRIER_NAME_STRING
import rikka.shizuku.Shizuku

/** Extra context for failed and partially successful operations in the in-app log. */
object Diagnostics {

    /** On a name mismatch, distinguish the configured override from the name reported by the SIM. */
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    internal fun carrierNameConfig(ctx: Context, subId: Int): String? = runCatching {
        val manager = ctx.getSystemService(CarrierConfigManager::class.java)
        val config = if (Build.VERSION.SDK_INT >= 34) {
            manager.getConfigForSubId(subId, KEY_CARRIER_NAME_OVERRIDE_BOOL, KEY_CARRIER_NAME_STRING)
        } else {
            manager.getConfigForSubId(subId) ?: return null
        }
        // During a reload Android can return the default bundle for this subscription.
        if (!CarrierConfigManager.isConfigForIdentifiedCarrier(config) ||
            !config.containsKey(KEY_CARRIER_NAME_OVERRIDE_BOOL)
        ) return null
        val enabled = config.getBoolean(KEY_CARRIER_NAME_OVERRIDE_BOOL)
        val name = config.getString(KEY_CARRIER_NAME_STRING).orEmpty()
        "CarrierConfig override=$enabled name='$name'"
    }.getOrNull()

    /**
     * Describes the app version, Android release, device brand, Android user, and Shizuku identity.
     */
    fun environment(ctx: Context): String = format(
        version = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }
            .getOrNull().orEmpty(),
        release = Build.VERSION.RELEASE.orEmpty(),
        sdk = Build.VERSION.SDK_INT,
        brand = Build.MANUFACTURER.orEmpty(),
        userId = SystemServices.userId(),
        shizukuUid = runCatching { Shizuku.getUid() }.getOrNull(),
    )

    /**
     * Formats the environment line. A null [shizukuUid] means the Shizuku service is not running.
     */
    fun format(version: String, release: String, sdk: Int, brand: String, userId: Int, shizukuUid: Int?): String =
        listOf(
            "Roamer ${version.ifBlank { "?" }}",
            "Android ${release.ifBlank { "?" }} (API $sdk)",
            brand.ifBlank { "?" },
            "user $userId",
            shizukuUid?.let { "Shizuku uid $it" } ?: "Shizuku not running",
        ).joinToString(" · ")
}
