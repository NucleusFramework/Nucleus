package dev.nucleusframework.desktop.application.internal

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.Manifest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class MultiReleaseJarFlattenerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `flattened jar matches JarFile versionedStream for every target from 8 up`() {
        val mrJar =
            writeJar(
                name = "multi-release.jar",
                multiRelease = true,
                extraMainAttributes = mapOf("Implementation-Title" to "demo-lib"),
                entries =
                    listOf(
                        "demo/Pointer.class" to "base-pointer".toByteArray(),
                        "demo/BaseOnly.class" to "base-only".toByteArray(),
                        "demo/data.txt" to "base-data".toByteArray(),
                        "META-INF/services/demo.Spi" to "demo.Impl\n".toByteArray(),
                        "META-INF/proguard/lib.pro" to "-keep class demo.Pointer\n".toByteArray(),
                        // JDK 9+ reads META-INF/versions/8, whereas JDK 8 reads base entries only.
                        "META-INF/versions/8/demo/Pointer.class" to "v8-pointer".toByteArray(),
                        "META-INF/versions/8/demo/Only8.class" to "v8-only".toByteArray(),
                        // Layer module-info.class and OSGI-INF/MANIFEST.MF must never be promoted to root.
                        "META-INF/versions/9/module-info.class" to "v9-module-info".toByteArray(),
                        "META-INF/versions/9/OSGI-INF/MANIFEST.MF" to "Bundle-Name: demo\n".toByteArray(),
                        "META-INF/versions/11/demo/Pointer.class" to "v11-pointer".toByteArray(),
                        "META-INF/versions/11/demo/Only11.class" to "v11-only".toByteArray(),
                        "META-INF/versions/11/demo/data.txt" to "v11-data".toByteArray(),
                        "META-INF/versions/25/demo/Pointer.class" to "v25-pointer".toByteArray(),
                        "META-INF/versions/25/demo/ffm/MemoryBackendUnsafe.class" to "v25-unsafe".toByteArray(),
                        "META-INF/versions/27/demo/FutureOnly.class" to "v27-future".toByteArray(),
                    ),
            )

        for (target in listOf(8, 9, 10, 11, 17, 21, 25, 26, 27)) {
            val flattened = tmp.root.resolve("flattened-$target.jar")
            MultiReleaseJarFlattener.flatten(mrJar, flattened, targetJavaVersion = target)

            val actualEntries = readJarEntries(flattened)
            val expectedEntries = expectedVersionedEntries(mrJar, target)

            assertFalse(
                "target $target must not contain META-INF/versions/",
                actualEntries.keys.any { it.startsWith("META-INF/versions/") },
            )
            assertFalse(
                "target $target must not promote layer module-info.class",
                actualEntries.containsKey("module-info.class"),
            )
            assertFalse(
                "target $target must not promote layer OSGI-INF/MANIFEST.MF",
                actualEntries.containsKey("OSGI-INF/MANIFEST.MF"),
            )
            assertEquals("entry keys mismatch for target $target", expectedEntries.keys, actualEntries.keys)
            for ((name, expectedBytes) in expectedEntries) {
                assertArrayEquals("entry $name content mismatch for target $target", expectedBytes, actualEntries[name])
            }

            JarFile(flattened).use { outJar ->
                val manifest = outJar.manifest
                assertNull(
                    "Multi-Release attribute must be removed for target $target",
                    manifest.mainAttributes.getValue(Attributes.Name.MULTI_RELEASE),
                )
                assertEquals("demo-lib", manifest.mainAttributes.getValue("Implementation-Title"))
            }
        }

        // Spot-check the versions/8 subtlety and layer-only classes explicitly.
        val target8 = readJarEntries(tmp.root.resolve("flattened-8.jar"))
        assertEquals("base-pointer", target8["demo/Pointer.class"]!!.decodeToString())
        assertFalse(target8.containsKey("demo/Only8.class"))

        val target9 = readJarEntries(tmp.root.resolve("flattened-9.jar"))
        assertEquals("v8-pointer", target9["demo/Pointer.class"]!!.decodeToString())
        assertEquals("v8-only", target9["demo/Only8.class"]!!.decodeToString())

        val target25 = readJarEntries(tmp.root.resolve("flattened-25.jar"))
        assertEquals("v25-pointer", target25["demo/Pointer.class"]!!.decodeToString())
        assertEquals("v11-only", target25["demo/Only11.class"]!!.decodeToString())
        assertEquals("v25-unsafe", target25["demo/ffm/MemoryBackendUnsafe.class"]!!.decodeToString())
        assertFalse(target25.containsKey("demo/FutureOnly.class"))
    }

    @Test
    fun `keeps root module-info without overwriting it with a layer module-info`() {
        val mrJar =
            writeJar(
                name = "with-root-module-info.jar",
                multiRelease = true,
                entries =
                    listOf(
                        "module-info.class" to "root-module-info".toByteArray(),
                        "demo/A.class" to "base-a".toByteArray(),
                        "META-INF/versions/11/module-info.class" to "v11-module-info".toByteArray(),
                        "META-INF/versions/11/demo/A.class" to "v11-a".toByteArray(),
                    ),
            )
        val flattened = tmp.root.resolve("with-root-module-info-flat.jar")
        MultiReleaseJarFlattener.flatten(mrJar, flattened, targetJavaVersion = 25)

        val entries = readJarEntries(flattened)
        assertEquals("root-module-info", entries["module-info.class"]!!.decodeToString())
        assertEquals("v11-a", entries["demo/A.class"]!!.decodeToString())
    }

    @Test
    fun `prepareForProguard skips non-MRJARs and MRJARs with no effective versioned entries`() {
        val plain =
            writeJar(
                name = "plain.jar",
                multiRelease = false,
                entries =
                    listOf(
                        "demo/Base.class" to "base".toByteArray(),
                        "META-INF/versions/11/demo/Ignored.class" to "ignored".toByteArray(),
                    ),
            )
        val moduleInfoAndOsgiOnly =
            writeJar(
                name = "module-info-and-osgi-only.jar",
                multiRelease = true,
                entries =
                    listOf(
                        "demo/Base.class" to "base".toByteArray(),
                        "META-INF/versions/9/module-info.class" to "mod".toByteArray(),
                        "META-INF/versions/9/OSGI-INF/MANIFEST.MF" to "Bundle-Name: demo\n".toByteArray(),
                    ),
            )
        val higherVersionOnly =
            writeJar(
                name = "future-only.jar",
                multiRelease = true,
                entries =
                    listOf(
                        "demo/Base.class" to "base".toByteArray(),
                        "META-INF/versions/27/demo/Future.class" to "v27".toByteArray(),
                    ),
            )

        assertEquals(
            MultiReleaseFlattenResult.NotApplicable,
            MultiReleaseJarFlattener.prepareForProguard(plain, tmp.root.resolve("out1.jar"), targetJavaVersion = 25),
        )
        assertEquals(
            MultiReleaseFlattenResult.NotApplicable,
            MultiReleaseJarFlattener.prepareForProguard(
                moduleInfoAndOsgiOnly,
                tmp.root.resolve("out2.jar"),
                targetJavaVersion = 25,
            ),
        )
        assertEquals(
            MultiReleaseFlattenResult.NotApplicable,
            MultiReleaseJarFlattener.prepareForProguard(
                higherVersionOnly,
                tmp.root.resolve("out3.jar"),
                targetJavaVersion = 25,
            ),
        )
        assertEquals(
            MultiReleaseFlattenResult.NotApplicable,
            MultiReleaseJarFlattener.prepareForProguard(
                higherVersionOnly,
                tmp.root.resolve("out4.jar"),
                targetJavaVersion = 8,
            ),
        )
        assertEquals(
            MultiReleaseFlattenResult.NotApplicable,
            MultiReleaseJarFlattener.prepareForProguard(
                tmp.root.resolve("missing.jar"),
                tmp.root.resolve("out5.jar"),
                targetJavaVersion = 25,
            ),
        )
    }

    @Test
    fun `prepareForProguard identifies signed MRJARs and strips signatures from their library view`() {
        val signedMrJar =
            writeJar(
                name = "signed-mr.jar",
                multiRelease = true,
                entries =
                    listOf(
                        "demo/Crypto.class" to "base-crypto".toByteArray(),
                        "META-INF/versions/15/demo/Crypto.class" to "v15-crypto".toByteArray(),
                        "META-INF/versions/15/demo/Ed25519.class" to "v15-ed25519".toByteArray(),
                        "META-INF/SIGNER.SF" to "Signature-Version: 1.0\n".toByteArray(),
                        "META-INF/SIGNER.RSA" to byteArrayOf(1, 2, 3),
                    ),
            )

        val out = tmp.root.resolve("signed-view.jar")
        val result = MultiReleaseJarFlattener.prepareForProguard(signedMrJar, out, targetJavaVersion = 25)
        assertTrue(result is MultiReleaseFlattenResult.SignedMultiRelease)
        assertEquals(out, (result as MultiReleaseFlattenResult.SignedMultiRelease).libraryView)

        val entries = readJarEntries(out)
        assertEquals("v15-crypto", entries["demo/Crypto.class"]!!.decodeToString())
        assertEquals("v15-ed25519", entries["demo/Ed25519.class"]!!.decodeToString())
        assertFalse(entries.containsKey("META-INF/SIGNER.SF"))
        assertFalse(entries.containsKey("META-INF/SIGNER.RSA"))
        assertFalse(entries.keys.any { it.startsWith("META-INF/versions/") })
    }

    @Test
    fun `flattening is reproducible across runs`() {
        val mrJar =
            writeJar(
                name = "repro.jar",
                multiRelease = true,
                entries =
                    listOf(
                        "demo/A.class" to "base-a".toByteArray(),
                        "META-INF/versions/17/demo/A.class" to "v17-a".toByteArray(),
                    ),
            )
        val first = tmp.root.resolve("repro-1.jar")
        val second = tmp.root.resolve("repro-2.jar")

        MultiReleaseJarFlattener.flatten(mrJar, first, targetJavaVersion = 25)
        MultiReleaseJarFlattener.flatten(mrJar, second, targetJavaVersion = 25)

        assertArrayEquals(first.readBytes(), second.readBytes())
    }

    @Test
    fun `jdkFeatureVersion parses modern, EA and legacy JAVA_VERSION release files`() {
        fun jdkDir(
            name: String,
            releaseContent: String?,
        ): File =
            tmp.newFolder(name).apply {
                if (releaseContent != null) {
                    resolve("release").writeText(releaseContent)
                }
            }

        assertEquals(25, jdkFeatureVersion(jdkDir("jdk25", "JAVA_VERSION=\"25.0.5.1\"\n")))
        assertEquals(21, jdkFeatureVersion(jdkDir("jdk21", "IMPLEMENTOR=\"Homebrew\"\nJAVA_VERSION=\"21.0.10\"\n")))
        assertEquals(17, jdkFeatureVersion(jdkDir("jdk17", "JAVA_VERSION=\"17\"\n")))
        assertEquals(25, jdkFeatureVersion(jdkDir("jdk25ea", "JAVA_VERSION=\"25-ea\"\n")))
        assertEquals(8, jdkFeatureVersion(jdkDir("jdk8", "JAVA_VERSION=\"1.8.0_402\"\n")))
        assertNull(jdkFeatureVersion(jdkDir("missing", null)))
        assertNull(jdkFeatureVersion(jdkDir("empty", "IMPLEMENTOR=\"Test\"\n")))
    }

    @Test
    fun `default ProGuard rules keep AwtCursor getCursor for Tao cursor mapping`() {
        val resource =
            requireNotNull(
                javaClass.classLoader.getResource("nucleus-default-compose-desktop-rules.pro"),
            ) { "nucleus-default-compose-desktop-rules.pro not found on test classpath" }
        val rules = resource.readText()
        assertTrue(
            "Default ProGuard rules must keep AwtCursor.getCursor()",
            rules.contains("-keepclassmembers class androidx.compose.ui.input.pointer.AwtCursor") &&
                rules.contains("public java.awt.Cursor getCursor();"),
        )
    }

    @Test
    fun `handles hostile MRJAR layouts, nested META-INF, stored entries, and malformed version dirs`() {
        val file = tmp.root.resolve("hostile.jar")
        val manifest =
            Manifest().apply {
                mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
                mainAttributes[Attributes.Name.MULTI_RELEASE] = "TRUE"
            }
        val fixedTime = 1_700_000_000_000L
        ZipOutputStream(file.outputStream()).use { out ->
            out.putNextEntry(ZipEntry(JarFile.MANIFEST_NAME).apply { time = fixedTime })
            manifest.write(out)
            out.closeEntry()

            // Overlapping explicit directory entries in base and versioned layer.
            for (dir in listOf("demo/", "META-INF/versions/", "META-INF/versions/11/", "META-INF/versions/11/demo/")) {
                out.putNextEntry(JarEntry(dir).apply { time = fixedTime })
                out.closeEntry()
            }

            // STORED (uncompressed) resource overridden by a versioned STORED resource.
            val baseStored = "base-stored-payload".toByteArray()
            val v11Stored = "v11-stored-payload".toByteArray()
            putStoredEntry(out, "demo/blob.bin", baseStored, fixedTime)
            putStoredEntry(out, "META-INF/versions/11/demo/blob.bin", v11Stored, fixedTime)

            // Base META-INF entries vs illegal nested META-INF under versions/9 (JEP 238 forbids versioning META-INF).
            putDeflatedEntry(out, "META-INF/services/demo.Spi", "demo.BaseImpl\n".toByteArray(), fixedTime)
            putDeflatedEntry(
                out,
                "META-INF/versions/9/META-INF/services/demo.Spi",
                "demo.EvilImpl\n".toByteArray(),
                fixedTime,
            )
            putDeflatedEntry(
                out,
                "META-INF/versions/9/META-INF/proguard/evil.pro",
                "-dontshrink\n".toByteArray(),
                fixedTime,
            )

            // Malformed version directory names alongside a legitimate versioned class.
            putDeflatedEntry(out, "META-INF/versions/abc/demo/Bad.class", "bad-abc".toByteArray(), fixedTime)
            putDeflatedEntry(out, "META-INF/versions/0/demo/Bad.class", "bad-zero".toByteArray(), fixedTime)
            putDeflatedEntry(out, "META-INF/versions/-5/demo/Bad.class", "bad-neg".toByteArray(), fixedTime)
            putDeflatedEntry(out, "META-INF/versions/11/demo/Good.class", "good-v11".toByteArray(), fixedTime)
            // A .RSA file nested in a subdirectory is NOT a JAR signature file.
            putDeflatedEntry(out, "META-INF/nested/not-a-signature.RSA", byteArrayOf(9, 8, 7), fixedTime)
        }

        val outFile = tmp.root.resolve("hostile-flat.jar")
        val result = MultiReleaseJarFlattener.prepareForProguard(file, outFile, targetJavaVersion = 25)
        assertTrue("Expected Flattened, got $result", result is MultiReleaseFlattenResult.Flattened)

        val entries = readJarEntries(outFile)
        assertEquals("v11-stored-payload", entries["demo/blob.bin"]!!.decodeToString())
        assertEquals("good-v11", entries["demo/Good.class"]!!.decodeToString())
        assertEquals("demo.BaseImpl\n", entries["META-INF/services/demo.Spi"]!!.decodeToString())
        assertFalse(entries.containsKey("META-INF/proguard/evil.pro"))
        assertFalse(entries.containsKey("demo/Bad.class"))
        assertFalse(entries.keys.any { it.startsWith("META-INF/versions/") })
        assertArrayEquals(byteArrayOf(9, 8, 7), entries["META-INF/nested/not-a-signature.RSA"])
    }

    @Test
    fun `signed MRJAR carrying only module-info and OSGI manifest stays NotApplicable`() {
        val bcpkixLike =
            writeJar(
                name = "bcpkix-like.jar",
                multiRelease = true,
                entries =
                    listOf(
                        "demo/Cert.class" to "base-cert".toByteArray(),
                        "META-INF/versions/9/module-info.class" to "mod".toByteArray(),
                        "META-INF/versions/9/OSGI-INF/MANIFEST.MF" to "Bundle-Name: bcpkix\n".toByteArray(),
                        "META-INF/BCRSA204.SF" to "Signature-Version: 1.0\n".toByteArray(),
                        "META-INF/BCRSA204.RSA" to byteArrayOf(1, 2, 3),
                    ),
            )
        val result =
            MultiReleaseJarFlattener.prepareForProguard(
                bcpkixLike,
                tmp.root.resolve("bcpkix-out.jar"),
                targetJavaVersion = 25,
            )
        assertEquals(MultiReleaseFlattenResult.NotApplicable, result)
    }

    @Test
    fun `Multi-Release false is never flattened and preserves layer-only SPI discovery after flattening`() {
        val mrFalse =
            writeJar(
                name = "mr-false.jar",
                multiRelease = false,
                extraMainAttributes = mapOf("Multi-Release" to "false"),
                entries =
                    listOf(
                        "demo/A.class" to "base-a".toByteArray(),
                        "META-INF/versions/11/demo/A.class" to "v11-a".toByteArray(),
                    ),
            )
        assertEquals(
            MultiReleaseFlattenResult.NotApplicable,
            MultiReleaseJarFlattener.prepareForProguard(
                mrFalse,
                tmp.root.resolve("mr-false-out.jar"),
                targetJavaVersion = 25,
            ),
        )

        val spiMrJar =
            writeJar(
                name = "layer-spi.jar",
                multiRelease = true,
                entries =
                    listOf(
                        "demo/Base.class" to "base".toByteArray(),
                        "META-INF/versions/21/demo/LayerSpi.class" to "spi-if".toByteArray(),
                        "META-INF/versions/21/demo/LayerSpiImpl.class" to "spi-impl".toByteArray(),
                        "META-INF/services/demo.LayerSpi" to "demo.LayerSpiImpl\n".toByteArray(),
                    ),
            )
        val flatSpi = tmp.root.resolve("layer-spi-flat.jar")
        val prep = MultiReleaseJarFlattener.prepareForProguard(spiMrJar, flatSpi, targetJavaVersion = 25)
        assertTrue(prep is MultiReleaseFlattenResult.Flattened)

        val rules =
            ConsumerProguardRules
                .extract(listOf(flatSpi), tmp.newFolder("spi-rules"))
                .files
                .single()
                .readText()
        assertTrue(
            "Layer-only SPI must be recognized as shipped class:\n$rules",
            rules.contains("-if class demo.LayerSpi"),
        )
        assertTrue("Layer-only provider must be kept:\n$rules", rules.contains("-keep class demo.LayerSpiImpl"))
    }

    private fun putStoredEntry(
        out: ZipOutputStream,
        name: String,
        bytes: ByteArray,
        time: Long,
    ) {
        val crc = java.util.zip.CRC32().apply { update(bytes) }.value
        val entry =
            ZipEntry(name).apply {
                this.time = time
                method = ZipEntry.STORED
                size = bytes.size.toLong()
                compressedSize = bytes.size.toLong()
                this.crc = crc
            }
        out.putNextEntry(entry)
        out.write(bytes)
        out.closeEntry()
    }

    private fun putDeflatedEntry(
        out: ZipOutputStream,
        name: String,
        bytes: ByteArray,
        time: Long,
    ) {
        out.putNextEntry(JarEntry(name).apply { this.time = time })
        out.write(bytes)
        out.closeEntry()
    }

    private fun expectedVersionedEntries(
        jarFile: File,
        targetJavaVersion: Int,
    ): Map<String, ByteArray> {
        val result = LinkedHashMap<String, ByteArray>()
        JarFile(jarFile, false, ZipFile.OPEN_READ, jarRuntimeVersion(targetJavaVersion)).use { jar ->
            jar
                .versionedStream()
                .iterator()
                .asSequence()
                .filterNot { it.isDirectory }
                .filterNot { it.name.startsWith("META-INF/versions/") }
                .filterNot { it.name.equals(JarFile.MANIFEST_NAME, ignoreCase = true) }
                .filterNot { it.name == "module-info.class" && it.realName != it.name }
                .filterNot { it.name == "OSGI-INF/MANIFEST.MF" && it.realName != it.name }
                .forEach { entry -> result[entry.name] = jar.getInputStream(entry).use { it.readBytes() } }
        }
        return result
    }

    private fun readJarEntries(jarFile: File): Map<String, ByteArray> {
        val result = LinkedHashMap<String, ByteArray>()
        ZipFile(jarFile).use { zip ->
            zip
                .entries()
                .asSequence()
                .filterNot { it.isDirectory || it.name.equals(JarFile.MANIFEST_NAME, ignoreCase = true) }
                .forEach { entry -> result[entry.name] = zip.getInputStream(entry).use { it.readBytes() } }
        }
        return result
    }

    private fun writeJar(
        name: String,
        multiRelease: Boolean,
        extraMainAttributes: Map<String, String> = emptyMap(),
        entries: List<Pair<String, ByteArray>>,
    ): File {
        val file = tmp.root.resolve(name)
        val manifest =
            Manifest().apply {
                mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
                if (multiRelease) {
                    mainAttributes[Attributes.Name.MULTI_RELEASE] = "true"
                }
                for ((k, v) in extraMainAttributes) {
                    mainAttributes[Attributes.Name(k)] = v
                }
            }
        val fixedTime = 1_700_000_000_000L
        ZipOutputStream(file.outputStream()).use { out ->
            val manifestEntry = ZipEntry(JarFile.MANIFEST_NAME).apply { time = fixedTime }
            out.putNextEntry(manifestEntry)
            manifest.write(out)
            out.closeEntry()
            for ((entryName, bytes) in entries) {
                val zipEntry = JarEntry(entryName).apply { time = fixedTime }
                out.putNextEntry(zipEntry)
                out.write(bytes)
                out.closeEntry()
            }
        }
        return file
    }
}
