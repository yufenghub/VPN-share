package dev.shizzi

import android.app.Application
import android.os.Build
import org.lsposed.hiddenapibypass.HiddenApiBypass

class App : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this

        SessionLog.useAppStorage(filesDir)
        SessionLog.setEnabled(true)

        liftHiddenApiRestrictions()
        dev.shizzi.adb.AdbAccess.initialize()
    }

    private fun liftHiddenApiRestrictions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        HiddenApiBypass.addHiddenApiExemptions("Landroid/net/", "L")
    }

    companion object {
        lateinit var instance: App
            private set
    }
}
