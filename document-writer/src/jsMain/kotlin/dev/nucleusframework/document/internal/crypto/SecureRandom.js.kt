package dev.nucleusframework.document.internal.crypto

private external val crypto: Crypto

private external interface Crypto {
    fun getRandomValues(array: ByteArray): ByteArray
}

// A ByteArray is an Int8Array here
internal actual fun secureRandomBytes(size: Int): ByteArray = ByteArray(size).also { crypto.getRandomValues(it) }
