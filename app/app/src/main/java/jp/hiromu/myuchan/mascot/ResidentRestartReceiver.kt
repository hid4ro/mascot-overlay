package jp.hiromu.myuchan.mascot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class ResidentRestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_BOOT_COMPLETED ->
                MascotService.restoreResident(context)
        }
    }
}
