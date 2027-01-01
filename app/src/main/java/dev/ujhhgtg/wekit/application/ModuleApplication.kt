package dev.ujhhgtg.wekit.application

import android.app.Application
import dev.ujhhgtg.wekit.i18n.WeKitLocaleController
import dev.ujhhgtg.wekit.loader.entry.standalone.StandaloneLoaderService
import dev.ujhhgtg.wekit.loader.startup.StartupInfo
import dev.ujhhgtg.wekit.preferences.WePrefs
import dev.ujhhgtg.wekit.utils.HostInfo

class ModuleApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        HostInfo.init(this)
        // This process is never injected into the host, so the startup path that normally
        // brings MMKV up does not run here; without it the settings UI dies immediately.
        WePrefs.initStandaloneProcess(this)
        // The settings home screen reads the loader details from StartupInfo, which an injected
        // process fills in during startup. This one is never injected, so without a placeholder
        // the launcher icon died on `lateinit property loaderService has not been initialized`.
        StartupInfo.modulePath = applicationInfo.sourceDir
        StartupInfo.loaderService = StandaloneLoaderService(this)
        WeKitLocaleController.initializeModuleProcess(this)
    }
}
