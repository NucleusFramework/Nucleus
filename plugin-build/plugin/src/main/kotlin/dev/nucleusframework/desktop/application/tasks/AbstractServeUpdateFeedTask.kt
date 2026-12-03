package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.internal.UpdateFeedServer
import dev.nucleusframework.desktop.application.internal.asPackagingServices
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.internal.utils.notNullProperty
import dev.nucleusframework.internal.utils.nullableProperty
import dev.nucleusframework.packaging.ExperimentalNucleusPackagingApi
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.ServeUpdateFeedRequest
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Serves the packaged update of the current OS over loopback HTTP, as a release host would, so an
 * installed copy of the app can update to it with nothing published.
 */
@DisableCachingByDefault(because = "Runs a server, not a cacheable build step")
abstract class AbstractServeUpdateFeedTask : AbstractNucleusTask() {
    /** Output directories of the current OS's auto-updatable package tasks. */
    @get:Internal
    val perFormatOutputDirs: ConfigurableFileCollection = objects.fileCollection()

    @get:Input
    val port: Property<Int> = objects.notNullProperty<Int>().apply { set(DEFAULT_PORT) }

    @get:Input
    @get:Optional
    val throttleBytesPerSecond: Property<Long> = objects.nullableProperty()

    @get:Input
    @get:Optional
    val latencyMillis: Property<Long> = objects.nullableProperty()

    @get:Input
    @get:Optional
    val timeoutSeconds: Property<Long> = objects.nullableProperty()

    /** Serves the merged manifests and the artifacts on the loopback interface until cancelled or timed out. */
    @OptIn(ExperimentalNucleusPackagingApi::class)
    @TaskAction
    fun serve() {
        try {
            NucleusPackaging.serveUpdateFeed(
                request =
                    ServeUpdateFeedRequest(
                        inputDirs = perFormatOutputDirs.files.toList(),
                        port = port.get(),
                        throttleBytesPerSecond = throttleBytesPerSecond.orNull,
                        latencyMillis = latencyMillis.orNull,
                        timeoutSeconds = timeoutSeconds.orNull,
                        extraBannerLines = { url ->
                            listOf(
                                "  (an installed app must set UpdaterConfig.allowLaunchOverrides; " +
                                    "./gradlew run -Pnucleus.updater.feedUrl=$url always works)",
                            )
                        },
                    ),
                services = logger.asPackagingServices(),
            )
        } catch (e: IllegalStateException) {
            throw GradleException(e.message ?: "Failed to start update feed server", e)
        }
    }

    internal companion object {
        const val DEFAULT_PORT = UpdateFeedServer.DEFAULT_PORT

        fun parseRange(
            header: String,
            length: Long,
        ): Pair<Long, Long>? = UpdateFeedServer.parseRange(header, length)
    }
}
