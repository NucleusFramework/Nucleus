package dev.nucleusframework.tray.utils

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IconFileCacheTest {
    @Test
    fun `store recreates cache directory after external deletion`() {
        val firstPath = IconFileCache.store(byteArrayOf(1, 2, 3), "png")
        val cacheDir = File(firstPath).parentFile
        assertTrue(cacheDir.deleteRecursively(), "failed to delete cache directory $cacheDir")
        assertFalse(cacheDir.exists())

        val payload = byteArrayOf(4, 5, 6)
        val secondPath = IconFileCache.store(payload, "png")
        val secondFile = File(secondPath)
        assertTrue(secondFile.isFile, "expected icon file to be written at $secondPath")
        assertContentEquals(payload, secondFile.readBytes())
    }

    @Test
    fun `store rewrites previously cached bytes after external deletion`() {
        val payload = byteArrayOf(7, 8, 9)
        val firstPath = IconFileCache.store(payload, "png")
        val cacheDir = File(firstPath).parentFile
        assertTrue(cacheDir.deleteRecursively(), "failed to delete cache directory $cacheDir")

        val secondPath = IconFileCache.store(payload, "png")
        val secondFile = File(secondPath)
        assertTrue(secondFile.isFile, "expected cached icon file to be rewritten at $secondPath")
        assertContentEquals(payload, secondFile.readBytes())
    }
}
