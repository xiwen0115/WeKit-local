package dev.ujhhgtg.wekit.utils.fs

import android.os.Environment
import dev.ujhhgtg.wekit.BuildConfig
import dev.ujhhgtg.wekit.constants.PackageNames
import dev.ujhhgtg.wekit.utils.HostInfo
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.div

object KnownPaths {

    /**
     * Directory name used by earlier builds. Every location below is adopted from it once, so an
     * upgrade keeps its settings, caches and logs instead of starting from scratch.
     */
    private const val LEGACY_TAG = "WeKit"

    val internalStorage: Path by lazy {
        Environment.getExternalStorageDirectory().asPath
    }

    private val hostPackage: String by lazy {
        runCatching { HostInfo.packageName }.getOrDefault(PackageNames.WECHAT)
    }

    val moduleData by lazy {
        moduleRoot().adoptLegacy(hostExternalData(LEGACY_TAG)).createDirsSafe()
    }

    val codeCacheDir: Path by lazy {
        HostInfo.application.codeCacheDir.asPath
    }

    val moduleCache by lazy {
        (hostExternalData("cache") / BuildConfig.TAG).adoptLegacy(hostExternalData("cache", LEGACY_TAG))
            .createDirsSafe()
    }

    val moduleAssets by lazy {
        (moduleData / "assets").createDirsSafe()
    }

    val userAssets by lazy {
        (moduleAssets / "user").createDirsSafe()
    }

    val downloads by lazy {
        (Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).toPath() / BuildConfig.TAG)
            .adoptLegacy(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).toPath() / LEGACY_TAG)
            .createDirsSafe()
    }

    private fun moduleRoot(): Path = hostExternalData(BuildConfig.TAG)

    private fun hostExternalData(vararg segments: String): Path {
        var path = internalStorage / "Android" / "data" / hostPackage
        segments.forEach { path = path / it }
        return path
    }

    /** Renames a previous-version directory in place; best effort, never fatal. */
    private fun Path.adoptLegacy(legacy: Path): Path {
        if (!exists() && legacy.exists()) {
            runCatching { legacy.toFile().renameTo(toFile()) }
        }
        return this
    }
}
