package dev.ujhhgtg.wekit.activity

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import dev.ujhhgtg.wekit.activity.settings.SettingsActivity

/**
 * Entry point for the app drawer icon and for the LSPosed manager's "open settings" action.
 *
 * The module is never the interesting part of its own process: everything it does happens inside
 * WeChat. This screen therefore only forwards to [SettingsActivity] and leaves nothing behind, so
 * the module keeps a normal-looking entry without an extra shell of its own.
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(Intent(this, SettingsActivity::class.java))
        finish()
    }
}
