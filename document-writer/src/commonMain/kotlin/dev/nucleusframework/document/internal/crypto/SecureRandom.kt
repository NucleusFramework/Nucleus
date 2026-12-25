package dev.nucleusframework.document.internal.crypto

/** [size] bytes no one can guess, from the system's generator. */
internal expect fun secureRandomBytes(size: Int): ByteArray
