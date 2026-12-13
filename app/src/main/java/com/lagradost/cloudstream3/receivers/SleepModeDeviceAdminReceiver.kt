package com.lagradost.cloudstream3.receivers

import android.app.admin.DeviceAdminReceiver
import android.content.ComponentName
import android.content.Context

/**
 * Standard Android DeviceAdminReceiver requesting ONLY `force-lock` so Sleep Mode can
 * lock the screen immediately when the 1-hour inactivity + 60-second warning expires.
 */
class SleepModeDeviceAdminReceiver : DeviceAdminReceiver() {
    companion object {
        fun componentName(context: Context): ComponentName =
            ComponentName(context.applicationContext, SleepModeDeviceAdminReceiver::class.java)
    }
}
