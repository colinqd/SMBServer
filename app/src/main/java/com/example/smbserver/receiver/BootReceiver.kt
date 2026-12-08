package com.example.smbserver.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.smbserver.service.SmbForegroundService

class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BootReceiver"
        const val PREFS_NAME = "smb_server_prefs"
        const val KEY_AUTO_START = "auto_start"
        const val KEY_PORT = "port"
        const val KEY_SERVER_NAME = "server_name"
    }

    override fun onReceive(context: Context, intent: Intent) {
        Log.i(TAG, "Received broadcast: ${intent.action}")
        
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val autoStart = prefs.getBoolean(KEY_AUTO_START, false)
            
            if (autoStart) {
                val port = prefs.getInt(KEY_PORT, 4450)
                val serverName = prefs.getString(KEY_SERVER_NAME, "ANDROID-SMB") ?: "ANDROID-SMB"
                
                val serviceIntent = Intent(context, SmbForegroundService::class.java).apply {
                    action = SmbForegroundService.ACTION_START
                    putExtra(SmbForegroundService.EXTRA_PORT, port)
                    putExtra(SmbForegroundService.EXTRA_SERVER_NAME, serverName)
                }
                
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    context.startForegroundService(serviceIntent)
                } else {
                    context.startService(serviceIntent)
                }
                
                Log.i(TAG, "Auto-starting SMB server on boot")
            }
        }
    }
}
