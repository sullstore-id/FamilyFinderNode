package com.jarvis.familynode

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        if (!FinderNodePrefs.isEnabled(context) || FinderNodePrefs.getPairCode(context).length < 4) {
            return
        }
        try {
            FinderNodeService.startService(context)
        } catch (e: Exception) {
            Log.w("FamilyBootReceiver", "Gagal auto-start setelah boot: ${e.message}")
        }
    }
}
