package com.jarvis.familynode

import android.content.Context
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

object FinderNodePrefs {
    const val UDP_PORT = 47831
    private const val PREFS = "finder_node_prefs"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_DEVICE_NAME = "device_name"
    private const val KEY_PAIR_CODE = "pair_code"
    private const val KEY_RELAY_URL = "relay_url"
    private const val KEY_RELAY_TOKEN = "relay_token"
    private const val KEY_ENABLED = "node_enabled"
    private const val KEY_USE_FLASH = "use_flash"

    fun normalizeId(raw: String): String {
        return raw.trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("""\s+"""), "_")
            .replace(Regex("""[^a-z0-9_]"""), "_")
            .replace(Regex("""_+"""), "_")
            .trim('_')
    }

    fun normalizeRelayUrl(raw: String): String = raw.trim().trimEnd('/')

    fun isValidRelayUrl(raw: String): Boolean {
        val clean = normalizeRelayUrl(raw)
        if (clean.isEmpty()) return false
        if (!clean.startsWith("https://", ignoreCase = true)) return false
        return try {
            val host = URL(clean).host
            !host.isNullOrBlank()
        } catch (_: Exception) {
            false
        }
    }

    fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            for (b in digest) {
                append(String.format(Locale.ROOT, "%02x", b))
            }
        }
    }

    fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8)
        )
    }

    fun makeChannelId(pairCode: String, deviceId: String): String {
        return sha256Hex("CHANNEL|${pairCode.trim()}|${normalizeId(deviceId)}").take(24)
    }

    fun makeToken(
        pairCode: String,
        action: String,
        targetId: String,
        nonce: String,
        timestampSec: Long
    ): String {
        return sha256Hex("${pairCode.trim()}|$action|$targetId|$nonce|$timestampSec")
    }

    fun getDeviceId(ctx: Context): String =
        normalizeId(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_DEVICE_ID, "hp_keluarga").orEmpty())

    fun getDeviceName(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_DEVICE_NAME, "HP Keluarga").orEmpty().trim()

    fun getPairCode(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PAIR_CODE, "").orEmpty().trim()

    fun getRelayUrl(ctx: Context): String =
        normalizeRelayUrl(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_RELAY_URL, "").orEmpty())

    fun getRelayToken(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_RELAY_TOKEN, "").orEmpty().trim()

    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun isUseFlashlight(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_USE_FLASH, true)

    fun saveConfig(
        ctx: Context,
        deviceId: String,
        deviceName: String,
        pairCode: String,
        useFlash: Boolean,
        enabled: Boolean,
        relayUrl: String = "",
        relayToken: String = ""
    ) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DEVICE_ID, normalizeId(deviceId))
            .putString(KEY_DEVICE_NAME, deviceName.trim())
            .putString(KEY_PAIR_CODE, pairCode.trim())
            .putString(KEY_RELAY_URL, normalizeRelayUrl(relayUrl))
            .putString(KEY_RELAY_TOKEN, relayToken.trim())
            .putBoolean(KEY_USE_FLASH, useFlash)
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }

    fun setEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }
}
