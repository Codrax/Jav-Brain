package jav.brain.android

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build

object Permissions {
    const val REQUEST_CODE = 79

    /** Notifications and LAN access (the proxy) are asked once; the service starts either way. */
    fun startService(activity: Activity) {
        val want = buildList {
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            if (Build.VERSION.SDK_INT >= 37) add("android.permission.ACCESS_LOCAL_NETWORK")
        }.filter { activity.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (want.isNotEmpty()) activity.requestPermissions(want.toTypedArray(), REQUEST_CODE)
        BrainService.start(activity)
    }
}
