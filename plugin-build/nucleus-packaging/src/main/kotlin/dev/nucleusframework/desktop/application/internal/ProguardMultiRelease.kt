package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.internal.files.mangledName
import dev.nucleusframework.desktop.application.internal.files.normalizedPath
import dev.nucleusframework.packaging.NucleusLogger
import java.io.File

/** ProGuard inputs once multi-release JARs are replaced by their view for the bundled JDK. */
internal class PreparedProguardInputs(
    val plan: ProguardJarPlan,
    /** Signed multi-release JARs, passed as `-libraryjars` to keep their signature. */
    val extraLibraryJars: List<File>,
    /** JARs whose embedded `META-INF/proguard/` rules are read. */
    val consumerRuleJars: List<File>,
    /** Effective input JAR to the original one, so coordinates still match exclusions. */
    val effectiveToOriginalJar: Map<File, File>,
) {
    /** `-libraryjars` lines for [extraLibraryJars], placed before the JDK's. */
    val extraLibraryJarsConfig: List<String>
        get() = extraLibraryJars.map { "-libraryjars '${it.normalizedPath()}'(!**.jar;!module-info.class)" }
}

/**
 * Replaces multi-release `-injars` with their flattened view for the bundled JDK (#1019): ProGuard
 * drops `META-INF/versions/` (Guardsquare/proguard#100), so the classes the runtime actually loads
 * would be shrunk away. A signed multi-release JAR is copied unchanged to its output and passed as
 * `-libraryjars` instead, to keep its signature.
 */
internal object ProguardMultiRelease {
    fun prepare(
        plan: ProguardJarPlan,
        mainJar: File,
        javaHome: File,
        workDir: File,
        logger: NucleusLogger,
    ): PreparedProguardInputs {
        val targetJavaVersion = targetJavaVersion(javaHome)
        val flattenedDir = workDir.resolve("mr-jars")
        val inputToOutputJars = LinkedHashMap<File, File>()
        val extraLibraryJars = mutableListOf<File>()
        val consumerRuleJars = mutableListOf<File>()
        val effectiveToOriginalJar = HashMap<File, File>()
        val mainCanonical = mainJar.canonicalFile

        for ((originalInput, outputJar) in plan.inputToOutputJars) {
            val result =
                MultiReleaseJarFlattener.prepareForProguard(
                    originalInput,
                    flattenedDir.resolve(originalInput.mangledName()),
                    targetJavaVersion,
                )
            val effective =
                when (result) {
                    MultiReleaseFlattenResult.NotApplicable -> {
                        inputToOutputJars[originalInput] = outputJar
                        originalInput
                    }

                    is MultiReleaseFlattenResult.Flattened -> {
                        logger.info("Flattened multi-release JAR '${originalInput.name}' for JDK $targetJavaVersion")
                        inputToOutputJars[result.output] = outputJar
                        result.output
                    }

                    is MultiReleaseFlattenResult.SignedMultiRelease -> {
                        check(originalInput.canonicalFile != mainCanonical) {
                            "Cannot flatten signed multi-release main JAR '${originalInput.name}' for ProGuard."
                        }
                        logger.warn(
                            "w: Signed multi-release JAR '${originalInput.name}' was copied unchanged and passed " +
                                "to ProGuard as -libraryjars to preserve its signature.",
                        )
                        originalInput.copyTo(outputJar, overwrite = true)
                        extraLibraryJars += result.libraryView
                        result.libraryView
                    }
                }
            consumerRuleJars += effective
            effectiveToOriginalJar[effective] = originalInput
        }
        return PreparedProguardInputs(
            plan = plan.copy(inputToOutputJars = inputToOutputJars),
            extraLibraryJars = extraLibraryJars,
            consumerRuleJars = consumerRuleJars,
            effectiveToOriginalJar = effectiveToOriginalJar,
        )
    }

    private fun targetJavaVersion(javaHome: File): Int {
        jdkFeatureVersion(javaHome)?.let { return it }
        if (javaHome.canonicalFile == File(System.getProperty("java.home")).canonicalFile) {
            return Runtime.version().feature()
        }
        error(
            "Cannot determine Java feature version for '$javaHome' (missing or unparsable 'release' file). " +
                "Point the application's javaHome at a JDK.",
        )
    }
}
