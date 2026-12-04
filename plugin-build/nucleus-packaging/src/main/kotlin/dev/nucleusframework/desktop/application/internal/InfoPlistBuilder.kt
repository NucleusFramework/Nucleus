/*
 * Copyright 2020-2021 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.internal.InfoPlistBuilder.InfoPlistValue.InfoPlistListValue
import dev.nucleusframework.desktop.application.internal.InfoPlistBuilder.InfoPlistValue.InfoPlistMapValue
import dev.nucleusframework.desktop.application.internal.InfoPlistBuilder.InfoPlistValue.InfoPlistStringValue
import dev.nucleusframework.packaging.FileAssociationConfig
import java.io.File
import kotlin.reflect.KProperty

private const val PLIST_INDENT = "  "

private fun indentForLevel(level: Int): String = PLIST_INDENT.repeat(level)

/** Minimal macOS `Info.plist` XML writer. */
internal class InfoPlistBuilder(
    private val extraPlistKeysRawXml: String? = null,
) {
    /** Typed value node inside a macOS `Info.plist` dictionary or array. */
    sealed class InfoPlistValue {
        /** Renders this node indented at [nestingLevel]. */
        abstract fun asPlistEntry(nestingLevel: Int): String

        /** `<array>` value node. */
        data class InfoPlistListValue(
            val elements: List<InfoPlistValue>,
        ) : InfoPlistValue() {
            override fun asPlistEntry(nestingLevel: Int): String =
                if (elements.isEmpty()) {
                    "${indentForLevel(nestingLevel)}<array/>"
                } else {
                    elements.joinToString(
                        separator = "\n",
                        prefix = "${indentForLevel(nestingLevel)}<array>\n",
                        postfix = "\n${indentForLevel(nestingLevel)}</array>",
                    ) {
                        it.asPlistEntry(nestingLevel + 1)
                    }
                }

            constructor(vararg elements: InfoPlistValue) : this(elements.asList())
        }

        /** `<dict>` value node. */
        data class InfoPlistMapValue(
            val elements: Map<InfoPlistKey, InfoPlistValue>,
        ) : InfoPlistValue() {
            override fun asPlistEntry(nestingLevel: Int): String =
                if (elements.isEmpty()) {
                    "${indentForLevel(nestingLevel)}<dict/>"
                } else {
                    elements.entries.joinToString(
                        separator = "\n",
                        prefix = "${indentForLevel(nestingLevel)}<dict>\n",
                        postfix = "\n${indentForLevel(nestingLevel)}</dict>",
                    ) { (key, value) ->
                        val indent = indentForLevel(nestingLevel + 1)
                        "$indent<key>${key.name}</key>\n${value.asPlistEntry(nestingLevel + 1)}"
                    }
                }

            constructor(vararg elements: Pair<InfoPlistKey, InfoPlistValue>) : this(elements.toMap())
        }

        /** `<string>` value node. */
        data class InfoPlistStringValue(
            val value: String,
        ) : InfoPlistValue() {
            override fun asPlistEntry(nestingLevel: Int): String =
                if (value.isEmpty()) {
                    "${indentForLevel(nestingLevel)}<string/>"
                } else {
                    "${indentForLevel(nestingLevel)}<string>$value</string>"
                }
        }

        /** `<true/>` / `<false/>` value node. */
        data class InfoPlistBooleanValue(
            val value: Boolean,
        ) : InfoPlistValue() {
            override fun asPlistEntry(nestingLevel: Int): String {
                val tag = if (value) "true" else "false"
                return "${indentForLevel(nestingLevel)}<$tag/>"
            }
        }
    }

    private val values = LinkedHashMap<InfoPlistKey, InfoPlistValue>()

    /** Returns the entry stored under [key], or `null` if absent. */
    operator fun get(key: InfoPlistKey): InfoPlistValue? = values[key]

    /** Sets [key] to a string entry, or removes it when [value] is `null`. */
    operator fun set(
        key: InfoPlistKey,
        value: String?,
    ): Unit = set(key, value?.let(::InfoPlistStringValue))

    /** Sets [key] to a list entry, or removes it when [value] is `null`. */
    operator fun set(
        key: InfoPlistKey,
        value: List<InfoPlistValue>?,
    ): Unit = set(key, value?.let(::InfoPlistListValue))

    /** Sets [key] to a dictionary entry, or removes it when [value] is `null`. */
    operator fun set(
        key: InfoPlistKey,
        value: Map<InfoPlistKey, InfoPlistValue>?,
    ): Unit = set(key, value?.let(::InfoPlistMapValue))

    /** Sets [key] to a boolean entry, or removes it when [value] is `null`. */
    operator fun set(
        key: InfoPlistKey,
        value: Boolean?,
    ): Unit = set(key, value?.let(InfoPlistValue::InfoPlistBooleanValue))

    /** Sets [key] to [value], or removes it when [value] is `null`. */
    operator fun set(
        key: InfoPlistKey,
        value: InfoPlistValue?,
    ) {
        if (value != null) {
            values[key] = value
        } else {
            values.remove(key)
        }
    }

    /** Writes the rendered `Info.plist` XML to [file]. */
    fun writeToFile(file: File) {
        file.writer().buffered().use { writer ->
            writer.run {
                appendLine("<?xml version=\"1.0\" ?>")
                appendLine(
                    "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" " +
                        "\"https://www.apple.com/DTDs/PropertyList-1.0.dtd\">",
                )
                appendLine("<plist version=\"1.0\">")
                appendLine("${indentForLevel(1)}<dict>")
                for ((k, v) in values) {
                    appendLine("${indentForLevel(2)}<key>${k.name}</key>")
                    appendLine(v.asPlistEntry(2))
                }
                extraPlistKeysRawXml?.let { appendLine(it) }
                appendLine("${indentForLevel(1)}</dict>")
                appendLine("</plist>")
            }
        }
    }
}

/** Key name in a macOS `Info.plist`. */
internal data class InfoPlistKey(
    val name: String,
)

/** Standard `Info.plist` keys used when packaging macOS app bundles. */
internal object PlistKeys {
    private operator fun getValue(
        thisRef: PlistKeys,
        property: KProperty<*>,
    ): InfoPlistKey = InfoPlistKey(property.name)

    val LSMinimumSystemVersion: InfoPlistKey by this
    val CFBundleDevelopmentRegion: InfoPlistKey by this
    val CFBundleAllowMixedLocalizations: InfoPlistKey by this
    val CFBundleDocumentTypes: InfoPlistKey by this
    val CFBundleTypeRole: InfoPlistKey by this
    val CFBundleTypeExtensions: InfoPlistKey by this
    val CFBundleTypeIconFile: InfoPlistKey by this
    val CFBundleTypeMIMETypes: InfoPlistKey by this
    val CFBundleTypeName: InfoPlistKey by this
    val CFBundleTypeOSTypes: InfoPlistKey by this
    val LSHandlerRank: InfoPlistKey by this
    val CFBundleExecutable: InfoPlistKey by this
    val CFBundleIconFile: InfoPlistKey by this
    val CFBundleIconName: InfoPlistKey by this
    val CFBundleIdentifier: InfoPlistKey by this
    val CFBundleInfoDictionaryVersion: InfoPlistKey by this
    val CFBundleName: InfoPlistKey by this
    val CFBundleDisplayName: InfoPlistKey by this
    val CFBundlePackageType: InfoPlistKey by this
    val CFBundleShortVersionString: InfoPlistKey by this
    val CFBundleSignature: InfoPlistKey by this
    val LSApplicationCategoryType: InfoPlistKey by this
    val CFBundleVersion: InfoPlistKey by this
    val NSHumanReadableCopyright: InfoPlistKey by this
    val NSSupportsAutomaticGraphicsSwitching: InfoPlistKey by this
    val NSHighResolutionCapable: InfoPlistKey by this
    val ITSAppUsesNonExemptEncryption: InfoPlistKey by this
    val CFBundleURLTypes: InfoPlistKey by this
    val CFBundleURLName: InfoPlistKey by this
    val CFBundleURLSchemes: InfoPlistKey by this
}

/**
 * `CFBundleDocumentTypes` entries: one per (MIME type, description, role, rank) group of
 * [associations]. Every entry carries an `LSHandlerRank`, which App Store Connect requires (ITMS-90788).
 */
internal fun plistDocumentTypes(
    associations: Collection<FileAssociationConfig>,
    iconMapping: Map<String, File>,
    defaultIconFileName: String,
): List<InfoPlistMapValue> =
    associations
        .groupBy { listOf(it.mimeType, it.description, it.macOSRole, it.macOSRank) }
        .values
        .map { extensions ->
            val first = extensions.first()
            val iconPath =
                extensions
                    .firstNotNullOfOrNull { it.iconFile }
                    ?.let { iconMapping[it]?.name }
            InfoPlistMapValue(
                PlistKeys.CFBundleTypeRole to InfoPlistStringValue(first.macOSRole.id),
                PlistKeys.LSHandlerRank to InfoPlistStringValue(first.macOSRank.id),
                PlistKeys.CFBundleTypeExtensions to
                    InfoPlistListValue(extensions.map { InfoPlistStringValue(it.extension) }),
                PlistKeys.CFBundleTypeIconFile to
                    InfoPlistStringValue(iconPath ?: defaultIconFileName),
                PlistKeys.CFBundleTypeMIMETypes to InfoPlistStringValue(first.mimeType),
                PlistKeys.CFBundleTypeName to InfoPlistStringValue(first.description),
                PlistKeys.CFBundleTypeOSTypes to
                    InfoPlistListValue(InfoPlistStringValue("****")),
            )
        }
