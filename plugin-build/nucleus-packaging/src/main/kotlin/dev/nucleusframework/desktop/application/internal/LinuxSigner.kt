/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.NucleusLogger
import dev.nucleusframework.packaging.ProcessExecutor
import dev.nucleusframework.desktop.application.dsl.DebSignMethod
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.EnumSet

/**
 * Signs Linux `.deb` / `.rpm` / `.AppImage` packages with a GPG key inside a throwaway `GNUPGHOME`
 * so the user's keyring is never touched, and exports the public key next to the signed artifacts.
 */
public class LinuxSigner(
    private val exec: ProcessExecutor,
    private val logger: NucleusLogger,
) {
    /**
     * Signs every package in [packages] and writes a `<package>.pub.asc` public key file next to
     * each one. Missing optional tools (`gpg`, `dpkg-sig`, `debsigs`, `rpmsign`) are warned and
     * skipped rather than failing the build.
     */
    public fun sign(
        packages: List<File>,
        keyId: String,
        keyFile: File?,
        passphrase: String?,
        debMethod: DebSignMethod,
        requireDetachedSignature: Boolean = false,
    ) {
        if (packages.isEmpty()) return

        val gpg =
            findExecutableInPath("gpg")
                ?: run {
                    logger.warn("Linux signing skipped: 'gpg' not found in PATH")
                    return
                }

        withKeyring(gpg, keyFile, passphrase) { home, passphraseFile ->
            for (pkg in packages) {
                val wroteDetached =
                    when (pkg.extension.lowercase()) {
                        "rpm" -> {
                            signRpm(gpg, home, keyId, passphraseFile, pkg)
                            false
                        }
                        "deb" -> signDeb(gpg, home, keyId, passphraseFile, debMethod, pkg)
                        else -> {
                            detachSign(gpg, home, keyId, passphraseFile, pkg)
                            true
                        }
                    }
                if (requireDetachedSignature && !wroteDetached) {
                    detachSign(gpg, home, keyId, passphraseFile, pkg)
                }
                exportPublicKeyInternal(gpg, home, keyId, File(pkg.parentFile, "${pkg.name}.pub.asc"))
            }
        }
    }

    /**
     * Exports just the public key for [keyId] to [destination], without touching any package.
     */
    public fun exportPublicKey(
        keyId: String,
        keyFile: File?,
        passphrase: String?,
        destination: File,
    ) {
        val gpg =
            findExecutableInPath("gpg")
                ?: run {
                    logger.warn("Public key export skipped: 'gpg' not found in PATH")
                    return
                }
        withKeyring(gpg, keyFile, passphrase) { home, _ ->
            exportPublicKeyInternal(gpg, home, keyId, destination)
        }
    }

    private fun withKeyring(
        gpg: File,
        keyFile: File?,
        passphrase: String?,
        block: (home: File, passphraseFile: File?) -> Unit,
    ) {
        val home = Files.createTempDirectory("nucleus-gpg").toFile()
        restrictDirToOwner(home)
        File(home, "gpg-agent.conf").writeText("allow-loopback-pinentry\n")
        val passphraseFile = passphrase?.let { writeOwnerPassphraseFile(home, it) }
        try {
            if (keyFile != null) {
                logger.info("Importing signing key from ${keyFile.absolutePath}")
                runChecked(gpg, gpgBaseArgs(home, passphraseFile) + listOf("--import", keyFile.absolutePath))
            }
            block(home, passphraseFile)
        } finally {
            killGpgAgent(home)
            home.deleteRecursively()
        }
    }

    private fun detachSign(
        gpg: File,
        home: File,
        keyId: String,
        passphraseFile: File?,
        pkg: File,
    ) {
        val sig = File(pkg.parentFile, "${pkg.name}.asc")
        logger.lifecycle("Writing detached signature ${sig.name}")
        runChecked(
            gpg,
            gpgBaseArgs(home, passphraseFile) +
                listOf("-u", keyId, "--detach-sign", "--armor", "-o", sig.absolutePath, pkg.absolutePath),
        )
    }

    private fun signRpm(
        gpg: File,
        home: File,
        keyId: String,
        passphraseFile: File?,
        pkg: File,
    ) {
        val rpm =
            findExecutableInPath("rpmsign") ?: findExecutableInPath("rpm")
                ?: run {
                    logger.warn("RPM signing skipped for ${pkg.name}: neither 'rpmsign' nor 'rpm' found in PATH")
                    return
                }

        if (passphraseFile != null) {
            val dummy = File(home, "prime.txt").apply { writeText("prime") }
            runChecked(
                gpg,
                gpgBaseArgs(home, passphraseFile) +
                    listOf(
                        "-u",
                        keyId,
                        "--detach-sign",
                        "-o",
                        File(home, "prime.sig").absolutePath,
                        dummy.absolutePath,
                    ),
            )
        }

        logger.lifecycle("Signing RPM ${pkg.name}")
        runChecked(
            rpm,
            listOf(
                "--define",
                "_gpg_name $keyId",
                "--define",
                "_gpg_path ${home.absolutePath}",
                "--addsign",
                pkg.absolutePath,
            ),
        )
    }

    private fun signDeb(
        gpg: File,
        home: File,
        keyId: String,
        passphraseFile: File?,
        debMethod: DebSignMethod,
        pkg: File,
    ): Boolean {
        val gpgOpts =
            buildString {
                append("--homedir ${home.absolutePath} --batch --yes --no-tty")
                if (passphraseFile != null) {
                    append(" --pinentry-mode loopback --passphrase-file ${passphraseFile.absolutePath}")
                }
            }

        when (debMethod) {
            DebSignMethod.Detached -> {
                detachSign(gpg, home, keyId, passphraseFile, pkg)
                return true
            }
            DebSignMethod.DpkgSig -> {
                val dpkgSig =
                    findExecutableInPath("dpkg-sig")
                        ?: run {
                            logger.warn("DEB signing skipped for ${pkg.name}: 'dpkg-sig' not found in PATH")
                            return false
                        }
                logger.lifecycle("Signing DEB ${pkg.name} (dpkg-sig)")
                runChecked(dpkgSig, listOf("-g", gpgOpts, "--sign", "builder", "-k", keyId, pkg.absolutePath))
            }
            DebSignMethod.Debsig -> {
                val debsigs =
                    findExecutableInPath("debsigs")
                        ?: run {
                            logger.warn("DEB signing skipped for ${pkg.name}: 'debsigs' not found in PATH")
                            return false
                        }
                logger.lifecycle("Signing DEB ${pkg.name} (debsigs/_gpgorigin)")
                runChecked(
                    debsigs,
                    listOf("--sign=origin", "--default-key=$keyId", "--gpgopts", gpgOpts, pkg.absolutePath),
                )
            }
        }
        return false
    }

    private fun exportPublicKeyInternal(
        gpg: File,
        home: File,
        keyId: String,
        destination: File,
    ) {
        val result =
            runChecked(gpg, listOf("--homedir", home.absolutePath, "--batch", "--armor", "--export", keyId))
        destination.writeText(result.stdout)
        logger.info("Exported public key to ${destination.absolutePath}")
    }

    private fun killGpgAgent(home: File) {
        val gpgconf = findExecutableInPath("gpgconf") ?: return
        runCatching {
            exec.exec(
                listOf(gpgconf.absolutePath, "--homedir", home.absolutePath, "--kill", "gpg-agent"),
                null,
                emptyMap(),
            )
        }
    }

    private fun runChecked(
        tool: File,
        args: List<String>,
    ) = exec.exec(listOf(tool.absolutePath) + args, null, emptyMap()).also { result ->
        if (!result.succeeded) {
            error(
                "External tool execution failed:\n" +
                    "* Command: ${(listOf(tool.absolutePath) + args).joinToString(" ")}\n" +
                    "* Exit code: ${result.exitCode}\n" +
                    "* Output: ${result.output}",
            )
        }
    }
}

private fun gpgBaseArgs(
    home: File,
    passphraseFile: File?,
): List<String> =
    buildList {
        add("--homedir")
        add(home.absolutePath)
        add("--batch")
        add("--yes")
        add("--no-tty")
        if (passphraseFile != null) {
            add("--pinentry-mode")
            add("loopback")
            add("--passphrase-file")
            add(passphraseFile.absolutePath)
        }
    }

private fun writeOwnerPassphraseFile(
    home: File,
    passphrase: String,
): File {
    val file = File(home, "passphrase")
    file.writeText(passphrase)
    restrictDirToOwner(file)
    return file
}

private fun restrictDirToOwner(file: File) {
    runCatching {
        Files.setPosixFilePermissions(
            file.toPath(),
            EnumSet.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
            ),
        )
    }
}

private fun findExecutableInPath(executableName: String): File? {
    val pathEnv = System.getenv("PATH") ?: return null
    return pathEnv.split(":").firstNotNullOfOrNull { dir ->
        File(dir, executableName).takeIf { it.exists() && it.canExecute() }
    }
}
