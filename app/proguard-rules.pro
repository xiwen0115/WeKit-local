# R8's optimizer merges a class that references a compileOnly type (either io.github.libxposed.api
# or a WeChat host class from libs/common/stubs) into whatever other class it likes, and the merged
# class then fails ART verification inside the module's own process, where those types do not
# exist:
#   VerifyError: ... Unresolved Reference: com.tencent.mm.pluginsdk.ui.chat.ChattingUILayout
# Keeping every WeKit class as its own class blocks exactly that; renaming is still allowed.
-keep,allowobfuscation class dev.ujhhgtg.wekit.** { *; }


# Loader classes must stay separate.
#
# io.github.libxposed.api is compileOnly (LSPosed rejects an APK that bundles it), so R8 has no
# definition for those types and happily merges an entry class into unrelated UI classes. The
# merged class then fails verification in the module's own process - where the api classes really
# do not exist - and the settings screen dies with VerifyError on the first view attach.
-keep class dev.ujhhgtg.wekit.loader.** { *; }

# Keep anything that talks to the loader contract directly, wherever it lives.
-keep class * implements dev.ujhhgtg.wekit.loader.abc.IHookBridge { *; }
-keep class * implements dev.ujhhgtg.wekit.loader.abc.ILoaderService { *; }

# Same reason: these only exist inside an injected process.
-dontwarn io.github.libxposed.**

# KotlinPoet is a code-generation dependency; keeping every WeKit class stops R8 from dropping
# it, and its references to the compiler's javax.lang.model package are compile-time only.
-dontwarn javax.lang.model.**
