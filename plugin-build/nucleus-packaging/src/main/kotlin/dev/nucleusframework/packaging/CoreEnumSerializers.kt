@file:Suppress("TooManyFunctions")

package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.dsl.AotCacheCompatibility
import dev.nucleusframework.desktop.application.dsl.CompressionLevel
import dev.nucleusframework.desktop.application.dsl.DebSignMethod
import dev.nucleusframework.desktop.application.dsl.DmgContentType
import dev.nucleusframework.desktop.application.dsl.DmgFormat
import dev.nucleusframework.desktop.application.dsl.ExactReachabilityMetadata
import dev.nucleusframework.desktop.application.dsl.FlathubArch
import dev.nucleusframework.desktop.application.dsl.GarbageCollector
import dev.nucleusframework.desktop.application.dsl.GraalvmChannel
import dev.nucleusframework.desktop.application.dsl.GraalvmDistribution
import dev.nucleusframework.desktop.application.dsl.MacOSDocumentRole
import dev.nucleusframework.desktop.application.dsl.MacOSHandlerRank
import dev.nucleusframework.desktop.application.dsl.NativeImageGarbageCollector
import dev.nucleusframework.desktop.application.dsl.NativeImageMarch
import dev.nucleusframework.desktop.application.dsl.NativeImageOptimization
import dev.nucleusframework.desktop.application.dsl.PolkitAuthorization
import dev.nucleusframework.desktop.application.dsl.PublishMode
import dev.nucleusframework.desktop.application.dsl.ReleaseChannel
import dev.nucleusframework.desktop.application.dsl.ReleaseType
import dev.nucleusframework.desktop.application.dsl.SigningAlgorithm
import dev.nucleusframework.desktop.application.dsl.SnapCompression
import dev.nucleusframework.desktop.application.dsl.SnapConfinement
import dev.nucleusframework.desktop.application.dsl.SnapGrade
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.descriptors.buildSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * Compile-time `kotlinx-serialization-core` serializers mapping DSL enums to wire tokens (for
 * TOML/YAML/JSON decoding and JSON Schema Draft 2020-12 enum generation) without depending on
 * `kotlinx-serialization-json` or relying on reflection in GraalVM `native-image`.
 */
@OptIn(ExperimentalSerializationApi::class, InternalSerializationApi::class)
internal open class MappingEnumSerializer<T : Enum<T>>(
    serialName: String,
    private val entries: List<Pair<T, String>>,
    private val aliases: Map<String, T> = emptyMap(),
) : KSerializer<T> {
    private val byEnum: Map<T, String> = entries.toMap()

    override val descriptor: SerialDescriptor =
        buildSerialDescriptor(serialName, SerialKind.ENUM) {
            for ((_, wire) in entries) {
                element(wire, buildSerialDescriptor("$serialName.$wire", StructureKind.OBJECT))
            }
        }

    override fun serialize(
        encoder: Encoder,
        value: T,
    ) {
        val wire = byEnum[value] ?: error("Unsupported enum value: $value")
        encoder.encodeString(wire)
    }

    override fun deserialize(decoder: Decoder): T = resolveToken(decoder.decodeString())

    private fun resolveToken(token: String): T =
        entries.firstOrNull { it.second == token }?.first
            ?: aliases[token]
            ?: entries.firstOrNull { it.second.equals(token, ignoreCase = true) }?.first
            ?: throw SerializationException("Invalid value '$token' for ${descriptor.serialName}")
}

internal object TargetFormatSerializer :
    MappingEnumSerializer<TargetFormat>(
        "dev.nucleusframework.desktop.application.dsl.TargetFormat",
        TargetFormat.entries.map { it to it.id },
    )

internal object GarbageCollectorSerializer :
    MappingEnumSerializer<GarbageCollector>(
        "dev.nucleusframework.desktop.application.dsl.GarbageCollector",
        listOf(
            GarbageCollector.SERIAL to "serial",
            GarbageCollector.PARALLEL to "parallel",
            GarbageCollector.G1 to "g1",
            GarbageCollector.Z to "z",
            GarbageCollector.SHENANDOAH to "shenandoah",
            GarbageCollector.EPSILON to "epsilon",
        ),
    )

internal object CompressionLevelSerializer :
    MappingEnumSerializer<CompressionLevel>(
        "dev.nucleusframework.desktop.application.dsl.CompressionLevel",
        listOf(
            CompressionLevel.Store to "store",
            CompressionLevel.Normal to "normal",
            CompressionLevel.Maximum to "maximum",
            CompressionLevel.Ultra to "ultra",
        ),
    )

internal object ReleaseChannelSerializer :
    MappingEnumSerializer<ReleaseChannel>(
        "dev.nucleusframework.desktop.application.dsl.ReleaseChannel",
        ReleaseChannel.entries.map { it to it.id },
    )

internal object ReleaseTypeSerializer :
    MappingEnumSerializer<ReleaseType>(
        "dev.nucleusframework.desktop.application.dsl.ReleaseType",
        ReleaseType.entries.map { it to it.id },
    )

internal object PublishModeSerializer :
    MappingEnumSerializer<PublishMode>(
        "dev.nucleusframework.desktop.application.dsl.PublishMode",
        PublishMode.entries.map { it to it.id },
    )

internal object SigningAlgorithmSerializer :
    MappingEnumSerializer<SigningAlgorithm>(
        "dev.nucleusframework.desktop.application.dsl.SigningAlgorithm",
        SigningAlgorithm.entries.map { it to it.id },
    )

internal object DmgFormatSerializer :
    MappingEnumSerializer<DmgFormat>(
        "dev.nucleusframework.desktop.application.dsl.DmgFormat",
        DmgFormat.entries.map { it to it.id },
    )

internal object DmgContentTypeSerializer :
    MappingEnumSerializer<DmgContentType>(
        "dev.nucleusframework.desktop.application.dsl.DmgContentType",
        DmgContentType.entries.map { it to it.id },
    )

internal object SnapConfinementSerializer :
    MappingEnumSerializer<SnapConfinement>(
        "dev.nucleusframework.desktop.application.dsl.SnapConfinement",
        SnapConfinement.entries.map { it to it.id },
    )

internal object SnapGradeSerializer :
    MappingEnumSerializer<SnapGrade>(
        "dev.nucleusframework.desktop.application.dsl.SnapGrade",
        SnapGrade.entries.map { it to it.id },
    )

internal object SnapCompressionSerializer :
    MappingEnumSerializer<SnapCompression>(
        "dev.nucleusframework.desktop.application.dsl.SnapCompression",
        SnapCompression.entries.map { it to it.id },
    )

internal object FlathubArchSerializer :
    MappingEnumSerializer<FlathubArch>(
        "dev.nucleusframework.desktop.application.dsl.FlathubArch",
        FlathubArch.entries.map { it to it.flatpakArch },
    )

internal object PolkitAuthorizationSerializer :
    MappingEnumSerializer<PolkitAuthorization>(
        "dev.nucleusframework.desktop.application.dsl.PolkitAuthorization",
        PolkitAuthorization.entries.map { it to it.value },
    )

internal object AotCacheCompatibilitySerializer :
    MappingEnumSerializer<AotCacheCompatibility>(
        "dev.nucleusframework.desktop.application.dsl.AotCacheCompatibility",
        listOf(
            AotCacheCompatibility.COMPATIBILITY to "portable",
            AotCacheCompatibility.NATIVE to "native",
        ),
        aliases = mapOf("compatibility" to AotCacheCompatibility.COMPATIBILITY),
    )

internal object GraalvmDistributionSerializer :
    MappingEnumSerializer<GraalvmDistribution>(
        "dev.nucleusframework.desktop.application.dsl.GraalvmDistribution",
        listOf(
            GraalvmDistribution.COMMUNITY to "community",
            GraalvmDistribution.ORACLE to "oracle",
        ),
    )

internal object GraalvmChannelSerializer :
    MappingEnumSerializer<GraalvmChannel>(
        "dev.nucleusframework.desktop.application.dsl.GraalvmChannel",
        listOf(
            GraalvmChannel.INNOVATION to "innovation",
            GraalvmChannel.LTS to "lts",
        ),
    )

internal object NativeImageMarchSerializer :
    MappingEnumSerializer<NativeImageMarch>(
        "dev.nucleusframework.desktop.application.dsl.NativeImageMarch",
        NativeImageMarch.entries.map { it to it.flag },
    )

internal object NativeImageOptimizationSerializer :
    MappingEnumSerializer<NativeImageOptimization>(
        "dev.nucleusframework.desktop.application.dsl.NativeImageOptimization",
        listOf(
            NativeImageOptimization.QUICK_BUILD to "quick",
            NativeImageOptimization.NONE to "0",
            NativeImageOptimization.LEVEL_1 to "1",
            NativeImageOptimization.LEVEL_2 to "2",
            NativeImageOptimization.LEVEL_3 to "3",
            NativeImageOptimization.SIZE to "size",
        ),
    )

internal object NativeImageGarbageCollectorSerializer :
    MappingEnumSerializer<NativeImageGarbageCollector>(
        "dev.nucleusframework.desktop.application.dsl.NativeImageGarbageCollector",
        listOf(
            NativeImageGarbageCollector.SERIAL to "serial",
            NativeImageGarbageCollector.G1 to "g1",
            NativeImageGarbageCollector.EPSILON to "epsilon",
        ),
    )

internal object ExactReachabilityKindSerializer :
    MappingEnumSerializer<ExactReachabilityMetadata.Kind>(
        "dev.nucleusframework.desktop.application.dsl.ExactReachabilityMetadata.Kind",
        listOf(
            ExactReachabilityMetadata.Kind.OFF to "off",
            ExactReachabilityMetadata.Kind.APP_PACKAGES to "appPackages",
            ExactReachabilityMetadata.Kind.PACKAGES to "packages",
        ),
    )

internal object MacOSDocumentRoleSerializer :
    MappingEnumSerializer<MacOSDocumentRole>(
        "dev.nucleusframework.desktop.application.dsl.MacOSDocumentRole",
        MacOSDocumentRole.entries.map { it to it.id },
    )

internal object MacOSHandlerRankSerializer :
    MappingEnumSerializer<MacOSHandlerRank>(
        "dev.nucleusframework.desktop.application.dsl.MacOSHandlerRank",
        MacOSHandlerRank.entries.map { it to it.id },
    )

internal object DebSignMethodSerializer :
    MappingEnumSerializer<DebSignMethod>(
        "dev.nucleusframework.desktop.application.dsl.DebSignMethod",
        listOf(
            DebSignMethod.Detached to "detached",
            DebSignMethod.DpkgSig to "dpkg-sig",
            DebSignMethod.Debsig to "debsigs",
        ),
    )
