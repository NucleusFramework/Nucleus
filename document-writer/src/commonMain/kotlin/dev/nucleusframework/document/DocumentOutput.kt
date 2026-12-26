package dev.nucleusframework.document

/**
 * Where a [DocumentWriter] sends the file, in order and as it is made. On the JVM,
 * `DocumentOutput(stream::write)` writes to an `OutputStream`. The array is reused: copy what outlives
 * the call. The writer neither flushes nor closes what is behind it.
 */
public fun interface DocumentOutput {
    /** Takes [length] bytes of [bytes] from [offset]. */
    public fun write(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    )
}
