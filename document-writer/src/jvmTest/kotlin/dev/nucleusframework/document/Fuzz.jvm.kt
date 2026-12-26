package dev.nucleusframework.document

internal actual fun fuzzSetting(name: String): String? = System.getProperty("nucleus.document.$name")
