/*
 * Copyright 2020-2021 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.dsl.MacOSNotarizationSettings
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.CoreNotarization
import dev.nucleusframework.desktop.application.internal.NOTARIZATION_REQUEST_INFO_FILE_NAME
import dev.nucleusframework.desktop.application.internal.NotarizationAuth
import dev.nucleusframework.desktop.application.internal.NotarizationRequestInfo
import dev.nucleusframework.desktop.application.internal.asCoreExec
import dev.nucleusframework.desktop.application.internal.asPackagingServices
import dev.nucleusframework.desktop.application.internal.files.checkExistingFile
import dev.nucleusframework.desktop.application.internal.files.findOutputFileOrDir
import dev.nucleusframework.desktop.application.internal.validation.validate
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.internal.utils.ioFile
import dev.nucleusframework.packaging.DistributionsConfig
import dev.nucleusframework.packaging.ExperimentalNucleusPackagingApi
import dev.nucleusframework.packaging.MacOSConfig
import dev.nucleusframework.packaging.MacOSNotarizationConfig
import dev.nucleusframework.packaging.NotarizeRequest
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.PackagingConfig
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import javax.inject.Inject

/**
 * Notarizes the [targetFormat] package found in [inputDir] with `xcrun notarytool submit --wait`, staples the
 * ticket (except on ZIP update artifacts) and refreshes the package's size and SHA-512 in the update manifests
 * next to it. On failure the Apple notarization log is fetched and included in the error.
 */
@DisableCachingByDefault(because = "Depends on external Apple notarization service")
abstract class AbstractNotarizationTask
    @Inject
    constructor(
        @get:Input
        val targetFormat: TargetFormat,
    ) : AbstractNucleusTask() {
        @get:Nested
        @get:Optional
        internal var nonValidatedNotarizationSettings: MacOSNotarizationSettings? = null

        @get:InputDirectory
        @get:PathSensitive(PathSensitivity.RELATIVE)
        val inputDir: DirectoryProperty = objects.directoryProperty()

        init {
            check(targetFormat != TargetFormat.RawAppImage) { "${TargetFormat.RawAppImage} cannot be notarized!" }
            // Same gate as the package task this one follows: off macOS that task never creates inputDir, and
            // with credentials set the onlyIf would pass and Gradle would fail validating the missing directory.
            enabled = targetFormat.isCompatibleWithCurrentOS
        }

        /** Submits, staples and updates the update metadata of the package. */
        @OptIn(ExperimentalNucleusPackagingApi::class)
        @TaskAction
        fun run() {
            val notarization = nonValidatedNotarizationSettings.validate()
            val packageFile = findOutputFileOrDir(inputDir.ioFile, targetFormat).checkExistingFile()
            val notarizationConfig =
                when (val auth = notarization.auth) {
                    is NotarizationAuth.KeychainProfile ->
                        MacOSNotarizationConfig(
                            keychainProfile = auth.profileName,
                            keychainPath = auth.keychainPath,
                        )
                    is NotarizationAuth.ApiKey ->
                        MacOSNotarizationConfig(
                            apiKeyFile = auth.keyPath,
                            apiKeyId = auth.keyId,
                            apiIssuer = auth.issuerId,
                        )
                    is NotarizationAuth.AppleId ->
                        MacOSNotarizationConfig(
                            appleID = auth.appleID,
                            password = auth.password,
                            teamID = auth.teamID,
                        )
                }
            val config =
                PackagingConfig(
                    nativeDistributions =
                        DistributionsConfig(
                            macOS = MacOSConfig(notarization = notarizationConfig),
                        ),
                )
            val result =
                NucleusPackaging.notarize(
                    config = config,
                    request = NotarizeRequest(packageFile = packageFile),
                    services = logger.asPackagingServices(runExternalTool.asCoreExec()),
                )
            result.submissionId?.let { id ->
                val info = NotarizationRequestInfo(uuid = id)
                val propsFile = temporaryDir.resolve(NOTARIZATION_REQUEST_INFO_FILE_NAME)
                info.saveTo(propsFile)
                logger.info("Saved notarization request info to ${propsFile.absolutePath}")
            }
        }
    }

internal fun notarizationFailureMessage(
    packageFileName: String,
    submissionId: String?,
    exitCode: Int,
    appleLog: String?,
): String = CoreNotarization.failureMessage(packageFileName, submissionId, exitCode, appleLog)
