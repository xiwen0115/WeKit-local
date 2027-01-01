package dev.ujhhgtg.wekit.loader.entry.standalone

import android.content.Context
import dev.ujhhgtg.wekit.loader.abc.IClassLoaderHelper
import dev.ujhhgtg.wekit.loader.abc.ILoaderService
import dev.ujhhgtg.wekit.utils.WeLogger

/**
 * Placeholder loader service for the module's own process.
 *
 * Everything WeKit actually does happens inside WeChat, so this process never has a real loader.
 * The settings UI still reads `StartupInfo.loaderService` (loader name, entry point, module path),
 * which used to be `lateinit` and blew up the moment the launcher icon was tapped. This reports
 * the app itself as the module source and nothing else.
 */
class StandaloneLoaderService(context: Context) : ILoaderService {

    private val modulePath = context.applicationInfo.sourceDir

    override val loaderName = "Standalone"
    override val entryPointName = "app"
    override val loaderVersionName = ""
    override val loaderVersionCode = 0
    override val mainModulePath: String = modulePath
    override var classLoaderHelper: IClassLoaderHelper? = null

    override fun log(msg: String) = WeLogger.i("StandaloneLoader", msg)

    override fun log(tr: Throwable) = WeLogger.w("StandaloneLoader", "loader logged a throwable", tr)

    override fun queryExtension(key: String, vararg args: Any?): Any? = null
}
