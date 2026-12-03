package dev.nucleusframework.desktop.application.dsl

/**
 * GraalVM release channel used when the toolchain is auto-downloaded.
 *
 * Both lines exist for either [GraalvmDistribution]:
 * - **Innovation** releases (e.g. `25i6`) — newest compiler and runtime features,
 *   short support window. Oracle GraalVM ships them via `gds.oracle.com`, Community
 *   Edition under the `graal-*` tags of `graalvm/graalvm-ce-builds`.
 * - **LTS** releases (e.g. `25`) — long-term support line updated with quarterly
 *   CPUs. Oracle GraalVM ships them via `download.oracle.com`, Community Edition
 *   under the `jdk-*` tags of `graalvm/graalvm-ce-builds`.
 */
public enum class GraalvmChannel(
    /** Default GraalVM version identifier for this channel when no explicit version is configured. */
    public val defaultVersion: String,
) {
    /** Latest innovation release. This is the default channel. */
    INNOVATION("25i6"),

    /** Latest long-term-support release. */
    LTS("25"),
}
