package dev.nucleusframework.pdf

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv

@OptIn(ExperimentalForeignApi::class)
internal actual fun tortureSetting(name: String): String? =
    getenv("NUCLEUS_PDF_TORTURE_${name.uppercase()}")?.toKString()?.ifEmpty { null }
