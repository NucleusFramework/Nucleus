package dev.nucleusframework.desktop.application.dsl

/**
 * Strategy used to sign a `.deb` package.
 *
 * - [Detached] (default): writes a detached `<pkg>.deb.asc` signature next to the package.
 * - [DpkgSig]: embeds an `_gpgorigin` member via `dpkg-sig`.
 * - [Debsig]: embeds an `_gpgorigin` member via `debsigs`.
 */
public enum class DebSignMethod {
    /** Writes a detached `<pkg>.deb.asc` GPG signature next to the package. */
    Detached,

    /** Embeds an `_gpgorigin` signature using `dpkg-sig`. */
    DpkgSig,

    /** Embeds an `_gpgorigin` signature using `debsigs`. */
    Debsig,
}
