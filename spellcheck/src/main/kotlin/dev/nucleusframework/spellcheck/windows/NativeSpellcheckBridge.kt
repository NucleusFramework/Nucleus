package dev.nucleusframework.spellcheck.windows

import dev.nucleusframework.core.runtime.NativeLibraryLoader
import dev.nucleusframework.graalvm.annotations.NativeImageAccess

private const val LIBRARY_NAME = "nucleus_spellcheck"

internal object NativeSpellcheckBridge {
    private val loaded = NativeLibraryLoader.load(LIBRARY_NAME, NativeSpellcheckBridge::class.java)

    val isLoaded: Boolean get() = loaded

    @JvmStatic
    @NativeImageAccess(jni = true)
    external fun nativeIsAvailable(): Boolean

    @JvmStatic
    @NativeImageAccess(jni = true)
    external fun nativeResolveLanguage(candidates: Array<String>): String?

    @JvmStatic
    @NativeImageAccess(jni = true)
    external fun nativeCreate(language: String): Long

    @JvmStatic
    @NativeImageAccess(jni = true)
    external fun nativeDestroy(handle: Long)

    @JvmStatic
    @NativeImageAccess(jni = true)
    external fun nativeSpell(
        handle: Long,
        word: String,
    ): Boolean

    @JvmStatic
    @NativeImageAccess(jni = true)
    external fun nativeSuggest(
        handle: Long,
        word: String,
    ): Array<String>
}
