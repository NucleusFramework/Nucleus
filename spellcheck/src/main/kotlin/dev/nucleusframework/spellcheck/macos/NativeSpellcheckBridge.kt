package dev.nucleusframework.spellcheck.macos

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
    external fun nativeCreateDocument(): Long

    @JvmStatic
    @NativeImageAccess(jni = true)
    external fun nativeDestroyDocument(tag: Long)

    @JvmStatic
    @NativeImageAccess(jni = true)
    external fun nativeSpell(
        tag: Long,
        language: String,
        word: String,
    ): Boolean

    @JvmStatic
    @NativeImageAccess(jni = true)
    external fun nativeSuggest(
        tag: Long,
        language: String,
        word: String,
    ): Array<String>
}
