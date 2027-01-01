package dev.ujhhgtg.wekit.preferences

import android.content.Context
import android.content.SharedPreferences
import com.tencent.mmkv.MMKV
import dev.ujhhgtg.wekit.utils.fs.asPath
import dev.ujhhgtg.wekit.utils.fs.createDirsSafe
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty
import kotlin.io.path.div
import kotlin.io.path.exists

@Suppress("unused")
abstract class WePrefs protected constructor() : SharedPreferences, SharedPreferences.Editor {

    fun getBoolOrFalse(key: String): Boolean {
        return getBoolean(key, false)
    }

    fun getString(key: String): String? {
        return getString(key, null)
    }

    fun getStringOrDef(key: String, def: String): String {
        return getString(key, def)!!
    }

    @JvmName("getStringOrDefNullable")
    fun getStringOrDef(key: String, def: String?): String? {
        return getString(key, def)
    }

    fun getStringSetOrDef(key: String, def: Set<String>): Set<String> {
        return getStringSet(key, def)!!
    }

    abstract fun getObject(key: String): Any?

    abstract fun getBytes(key: String, defValue: ByteArray?): ByteArray?

    abstract fun getBytesOrDefault(key: String, defValue: ByteArray): ByteArray

    abstract fun putBytes(key: String, value: ByteArray)

    abstract fun save()

    abstract fun putObject(key: String, obj: Any): WePrefs

    fun containsKey(k: String): Boolean {
        return contains(k)
    }

    override fun edit(): SharedPreferences.Editor {
        return this
    }

    abstract val isReadOnly: Boolean

    abstract val isPersistent: Boolean

    companion object {
        const val PREFS_NAME = "wx_cache_pref"

        /** Previous preference file name, migrated on first startup after the rename. */
        const val LEGACY_PREFS_NAME = "wekit_prefs"

        val default by lazy { MmkvPrefsImpl(PREFS_NAME) }

        /**
         * Brings MMKV up in the module's own process, where the framework never runs the
         * injected startup path that normally initializes it. The settings UI opened from
         * the launcher or from the LSPosed manager would otherwise fail with
         * "You should Call MMKV.initialize() first".
         *
         * Uses the same directory as the injected path and performs the same legacy file
         * migration, so values written before the preference file rename survive.
         */
        fun initStandaloneProcess(context: Context) {
            val mmkvDir = (context.filesDir.absolutePath.asPath / "mmkv")
            if (!mmkvDir.exists()) mmkvDir.createDirsSafe()
            migrateLegacyFiles(mmkvDir)
            MMKV.initialize(context, mmkvDir.toString())
        }

        /** Carries settings over from the previous preference file name, once. */
        fun migrateLegacyFiles(mmkvDir: java.nio.file.Path) {
            val legacy = (mmkvDir / LEGACY_PREFS_NAME).toFile()
            val current = (mmkvDir / PREFS_NAME).toFile()
            if (current.exists() || !legacy.exists()) return
            runCatching {
                legacy.copyTo(current, overwrite = false)
                val legacyCrc = (mmkvDir / "$LEGACY_PREFS_NAME.crc").toFile()
                if (legacyCrc.exists()) {
                    legacyCrc.copyTo((mmkvDir / "$PREFS_NAME.crc").toFile(), overwrite = false)
                }
            }
        }

        fun getBoolOrFalse(key: String): Boolean {
            return default.getBoolOrFalse(key)
        }

        fun getBoolOrDef(key: String, def: Boolean): Boolean {
            return default.getBoolean(key, def)
        }

        fun getString(key: String): String? {
            return default.getString(key)
        }

        fun getStringOrDef(key: String, def: String): String {
            return default.getStringOrDef(key, def)
        }

        @JvmName("getStringOrDefNullable")
        fun getStringOrDef(key: String, def: String?): String? {
            return default.getStringOrDef(key, def)
        }

        fun getStringSetOrDef(key: String, def: Set<String>): Set<String> {
            return default.getStringSetOrDef(key, def)
        }

        fun getStringSet(key: String): Set<String>? {
            return default.getStringSet(key, null)
        }

        fun getLongOrDef(key: String, def: Long): Long {
            return default.getLong(key, def)
        }

        fun getIntOrDef(key: String, def: Int): Int {
            return default.getInt(key, def)
        }

        fun getFloatOrDef(key: String, def: Float): Float {
            return default.getFloat(key, def)
        }

        fun putString(key: String, value: String) {
            default.putString(key, value)
        }

        fun putInt(key: String, value: Int) {
            default.putInt(key, value)
        }

        fun putBool(key: String, value: Boolean) = default.putBoolean(key, value)

        fun putLong(key: String, value: Long) = default.putLong(key, value)

        fun putFloat(key: String, value: Float) = default.putFloat(key, value)

        fun putStringSet(key: String, value: Set<String>) {
            default.putStringSet(key, value)
        }

        fun containsKey(key: String) = default.containsKey(key)

        fun remove(key: String) = default.remove(key)

        // -- Delegate properties --

        fun prefOption(key: String, default: String): ReadWriteProperty<Any?, String> =
            object : ReadWriteProperty<Any?, String> {
                override fun getValue(thisRef: Any?, property: KProperty<*>): String =
                    getStringOrDef(key, default)

                override fun setValue(thisRef: Any?, property: KProperty<*>, value: String) {
                    putString(key, value)
                }
            }

        fun prefOption(key: String, default: Int): ReadWriteProperty<Any?, Int> =
            object : ReadWriteProperty<Any?, Int> {
                override fun getValue(thisRef: Any?, property: KProperty<*>): Int =
                    getIntOrDef(key, default)

                override fun setValue(thisRef: Any?, property: KProperty<*>, value: Int) {
                    putInt(key, value)
                }
            }

        fun prefOption(key: String, defValue: Boolean): ReadWriteProperty<Any?, Boolean> =
            object : ReadWriteProperty<Any?, Boolean> {
                override fun getValue(thisRef: Any?, property: KProperty<*>): Boolean =
                    default.getBoolean(key, defValue)

                override fun setValue(thisRef: Any?, property: KProperty<*>, value: Boolean) {
                    putBool(key, value)
                }
            }

        fun prefOption(key: String, default: Long): ReadWriteProperty<Any?, Long> =
            object : ReadWriteProperty<Any?, Long> {
                override fun getValue(thisRef: Any?, property: KProperty<*>): Long =
                    getLongOrDef(key, default)

                override fun setValue(thisRef: Any?, property: KProperty<*>, value: Long) {
                    putLong(key, value)
                }
            }

        fun prefOption(key: String, default: Float): ReadWriteProperty<Any?, Float> =
            object : ReadWriteProperty<Any?, Float> {
                override fun getValue(thisRef: Any?, property: KProperty<*>): Float =
                    getFloatOrDef(key, default)

                override fun setValue(thisRef: Any?, property: KProperty<*>, value: Float) {
                    putFloat(key, value)
                }
            }

        fun prefOption(key: String, default: Set<String>): ReadWriteProperty<Any?, Set<String>> =
            object : ReadWriteProperty<Any?, Set<String>> {
                override fun getValue(thisRef: Any?, property: KProperty<*>): Set<String> =
                    getStringSetOrDef(key, default)

                override fun setValue(
                    thisRef: Any?,
                    property: KProperty<*>,
                    value: Set<String>
                ) {
                    putStringSet(key, value)
                }
            }

        fun prefOption(key: String, defValue: ByteArray): ReadWriteProperty<Any?, ByteArray> =
            object : ReadWriteProperty<Any?, ByteArray> {
                override fun getValue(thisRef: Any?, property: KProperty<*>): ByteArray =
                    default.getBytesOrDefault(key, defValue)

                override fun setValue(
                    thisRef: Any?,
                    property: KProperty<*>,
                    value: ByteArray
                ) {
                    default.putBytes(key, value)
                }
            }

        @JvmName("prefOptionNullable")
        fun prefOption(key: String, defValue: String?): ReadWriteProperty<Any?, String?> =
            object : ReadWriteProperty<Any?, String?> {
                override fun getValue(thisRef: Any?, property: KProperty<*>): String? =
                    getStringOrDef(key, defValue)

                override fun setValue(
                    thisRef: Any?,
                    property: KProperty<*>,
                    value: String?
                ) {
                    default.putString(key, value)
                }
            }

        @JvmName("prefOptionNullableBytes")
        fun prefOption(key: String, defValue: ByteArray?): ReadWriteProperty<Any?, ByteArray?> =
            object : ReadWriteProperty<Any?, ByteArray?> {
                override fun getValue(thisRef: Any?, property: KProperty<*>): ByteArray? =
                    default.getBytes(key, defValue)

                override fun setValue(
                    thisRef: Any?,
                    property: KProperty<*>,
                    value: ByteArray?
                ) {
                    if (value != null) default.putBytes(key, value) else remove(key)
                }
            }

        inline fun <reified T : Any> prefOption(
            key: String,
            defValue: T
        ): ReadWriteProperty<Any?, T> =
            object : ReadWriteProperty<Any?, T> {
                override fun getValue(thisRef: Any?, property: KProperty<*>): T {
                    @Suppress("UNCHECKED_CAST")
                    return default.getObject(key) as? T ?: defValue
                }

                override fun setValue(
                    thisRef: Any?,
                    property: KProperty<*>,
                    value: T
                ) {
                    default.putObject(key, value)
                }
            }
    }
}
