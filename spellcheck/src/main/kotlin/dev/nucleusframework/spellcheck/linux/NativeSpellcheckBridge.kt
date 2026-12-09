package dev.nucleusframework.spellcheck.linux

import dev.nucleusframework.core.runtime.NativeLibraryLoader
import dev.nucleusframework.graalvm.annotations.NativeImageAccess

private const val LIBRARY_NAME = "nucleus_spellcheck"

internal object NativeSpellcheckBridge {
    private val loaded = NativeLibraryLoader.load(LIBRARY_NAME, NativeSpellcheckBridge::class.java)

    val isLoaded: Boolean get() = loaded

    @JvmStatic
    @NativeImageAccess(jni = true)
    external fun nativeIsHunspellPresent(): Boolean

    @JvmStatic
    @NativeImageAccess(jni = true)
    external fun nativeCreate(
        affPath: String,
        dicPath: String,
    ): Long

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

    @JvmStatic
    @NativeImageAccess(jni = true)
    external fun nativeAdd(
        handle: Long,
        word: String,
    ): Boolean
}
