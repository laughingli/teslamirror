package com.teslacast.app.util

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import com.teslacast.app.model.CastConfig

object CastPrefs {
    private const val PREFS_NAME = "teslacast_state"
    private const val KEY_CAST_ACTIVE = "cast_active"
    private const val KEY_USE_VPN = "use_vpn"
    private const val KEY_CONFIG_JSON = "cast_config_json"
    private const val KEY_DIM_FOLLOW_SYSTEM = "dim_follow_system"
    private const val KEY_DIM_TIMEOUT_MS = "dim_timeout_ms"

    const val DIM_TIMEOUT_DEFAULT_MS = 10_000L
    const val DIM_TIMEOUT_MIN_MS = 1_000L
    const val DIM_TIMEOUT_MAX_MS = 1_800_000L

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun setCastActive(ctx: Context, active: Boolean, useVpn: Boolean, config: CastConfig?) {
        val p = prefs(ctx).edit()
        p.putBoolean(KEY_CAST_ACTIVE, active)
        p.putBoolean(KEY_USE_VPN, useVpn)
        if (config != null) {
            p.putString(KEY_CONFIG_JSON, Gson().toJson(config))
        }
        p.apply()
    }

    fun isCastActive(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_CAST_ACTIVE, false)

    fun getUseVpn(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_USE_VPN, true)

    fun getConfig(ctx: Context): CastConfig {
        val json = prefs(ctx).getString(KEY_CONFIG_JSON, null)
        if (json != null) {
            try {
                val cfg = Gson().fromJson(json, CastConfig::class.java)
                if (cfg != null) return cfg
            } catch (_: JsonSyntaxException) {}
        }
        return CastConfig()
    }

    fun clearCastActive(ctx: Context) {
        prefs(ctx).edit().remove(KEY_CAST_ACTIVE).apply()
    }

    fun isDimFollowSystem(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_DIM_FOLLOW_SYSTEM, false)

    fun setDimFollowSystem(ctx: Context, followSystem: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_DIM_FOLLOW_SYSTEM, followSystem).apply()
    }

    fun getDimTimeoutMs(ctx: Context): Long =
        prefs(ctx).getLong(KEY_DIM_TIMEOUT_MS, DIM_TIMEOUT_DEFAULT_MS)
            .coerceIn(DIM_TIMEOUT_MIN_MS, DIM_TIMEOUT_MAX_MS)

    fun setDimTimeoutMs(ctx: Context, timeoutMs: Long) {
        prefs(ctx).edit()
            .putLong(KEY_DIM_TIMEOUT_MS, timeoutMs.coerceIn(DIM_TIMEOUT_MIN_MS, DIM_TIMEOUT_MAX_MS))
            .apply()
    }
}
