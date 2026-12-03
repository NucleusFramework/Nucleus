/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.internal.CoreRuntimeImage
import dev.nucleusframework.desktop.application.internal.asCoreExec
import dev.nucleusframework.desktop.application.internal.asNucleusLogger
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.internal.utils.notNullProperty
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * Copies the JLink runtime image and imports CA certificates into its `cacerts` keystore.
 *
 * This task produces a patched copy of the runtime image in [destinationDir], so the original
 * [runtimeImageDir] (output of `createRuntimeImage`) is never modified in-place. The copy is
 * used as the runtime by `createDistributable` and `createSandboxedDistributable`.
 *
 * Import is idempotent: if an alias already exists in `cacerts` the entry is silently skipped.
 */
@DisableCachingByDefault(because = "Copying the JVM runtime image is not worth caching")
abstract class AbstractPatchCaCertificatesTask : AbstractNucleusTask() {
    /** Source JLink runtime image directory (output of `createRuntimeImage`). */
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val runtimeImageDir: DirectoryProperty

    /** CA certificate files (PEM or DER format) to import into `cacerts`. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val certificates: ConfigurableFileCollection

    /** Destination directory for the patched runtime image copy. */
    @get:OutputDirectory
    abstract val destinationDir: DirectoryProperty

    /** JDK home used to locate the `keytool` binary. Defaults to the current JVM. */
    @get:Internal
    val javaHome: Property<String> =
        objects.notNullProperty<String>().apply {
            set(providers.systemProperty("java.home"))
        }

    /** Copies the runtime image into [destinationDir] and imports every certificate into its `cacerts`. */
    @TaskAction
    fun execute() {
        CoreRuntimeImage.patchCaCertificates(
            sourceRuntimeDir = runtimeImageDir.get().asFile,
            destRuntimeDir = destinationDir.get().asFile,
            certificates = certificates.files.toList(),
            javaHome = File(javaHome.get()),
            exec = execOperations.asCoreExec(),
            logger = logger.asNucleusLogger(),
        )
    }
}
