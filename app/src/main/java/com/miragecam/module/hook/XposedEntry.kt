package com.miragecam.module.hook

import android.os.Build
import com.miragecam.module.shared.DeviceProfile
import com.miragecam.module.shared.VCamPrefsContract
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.callbacks.XC_LoadPackage

class XposedEntry : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val pkg = lpparam.packageName ?: return
        if (pkg == VCamPrefsContract.MODULE_PACKAGE ||
            pkg == "android" ||
            pkg == "com.android.systemui" ||
            pkg.startsWith("com.android.providers.")
        ) {
            return
        }

        val profile = DeviceProfile.current
        VCamLog.i(
            "Loaded MirageCam in $pkg (proc=${lpparam.processName}, API=${Build.VERSION.SDK_INT}, profile=${profile.summaryLabel})"
        )
        ImageReaderTracker.install()
        SurfaceOriginTracker.install()
        Camera2Hook.install(lpparam.classLoader)
        Camera1Hook.install()
        AudioRecordHook.install()
    }
}
