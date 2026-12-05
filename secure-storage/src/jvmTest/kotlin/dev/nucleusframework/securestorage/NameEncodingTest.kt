package dev.nucleusframework.securestorage

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Two distinct names must address two distinct secrets. Names with an unpaired surrogate have no
 * UTF-8 form: encoding replaces the surrogate (U+FFFD on Kotlin's side, `?` on Java's), so
 * `"a\uD800"` and `"a\uDFFF"` would land on the same file, item or credential (the torture
 * suite's Flatpak store read one through the other). They are refused before any store is reached.
 */
class NameEncodingTest {
    @Test
    fun loneSurrogateNamesAreRefused() =
        runBlocking {
            for (name in listOf("a\uD800", "a\uDFFF", "\uDBFF", "\uDC00x", "x\uD800\uD800")) {
                assertFailsWith<IllegalArgumentException> { SecretStore("svc").set(name, byteArrayOf(1)) }
                assertFailsWith<IllegalArgumentException> { SecretStore(name) }
                assertFailsWith<IllegalArgumentException> { SafeStorage("svc", keyName = name) }
            }
        }

    @Test
    fun pairedSurrogatesAreValid() {
        assertFalse("🔑👩‍👩‍👧‍👦".hasUnpairedSurrogate())
        assertFalse("plain".hasUnpairedSurrogate())
        assertTrue("a\uD83D".hasUnpairedSurrogate())
        assertTrue("\uDD11a".hasUnpairedSurrogate())
    }
}
