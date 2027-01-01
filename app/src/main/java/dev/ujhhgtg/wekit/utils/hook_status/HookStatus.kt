package dev.ujhhgtg.wekit.utils.hook_status

import android.content.Context
import dev.ujhhgtg.wekit.constants.PackageNames
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import io.github.libxposed.service.XposedServiceHelper.OnServiceListener
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Activation status detection via the libxposed service.
 *
 * Only intended to be used in the module process. Modern frameworks (LSPosed etc.)
 * bind an [XposedService] to the module process, from which the activation state and
 * scope can be read. The legacy de.robv api is not consulted here.
 */
object HookStatus {

    val xposedService: MutableStateFlow<XposedService?> = MutableStateFlow(null)

    private var xposedServiceListenerRegistered = false
    private val xposedServiceListener = object : OnServiceListener {
        override fun onServiceBind(service: XposedService) {
            xposedService.value = service
        }

        override fun onServiceDied(service: XposedService) {
            xposedService.value = null
        }
    }

    fun init(context: Context) {
        if (context.packageName == PackageNames.MODULE && !xposedServiceListenerRegistered) {
            // io.github.libxposed.api is compileOnly by design (bundling it makes LSPosed
            // refuse to load the module), so ART can reject the service classes with a
            // VerifyError outside the injected process. The badge then stays unknown
            // instead of taking the settings UI down with it.
            val registered = runCatching {
                XposedServiceHelper.registerListener(xposedServiceListener)
            }.isSuccess
            xposedServiceListenerRegistered = registered
        }
    }
}
