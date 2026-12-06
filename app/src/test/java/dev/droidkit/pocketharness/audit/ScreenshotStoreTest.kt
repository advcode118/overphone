package dev.droidkit.pocketharness.audit

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScreenshotStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun saveScreenshotStoresBytesUnderSanitizedSessionDirectory() {
        val rootDir = temporaryFolder.newFolder("root")
        val store = ScreenshotStore(rootDir)
        val bytes = byteArrayOf(1, 2, 3, 4)

        val path = store.saveScreenshot("session/one", "before screen", bytes)
        val outputFile = File(path)

        assertTrue(outputFile.isFile)
        assertEquals("session_one", outputFile.parentFile?.name)
        assertEquals(ScreenshotStore.SCREENSHOTS_DIR_NAME, outputFile.parentFile?.parentFile?.name)
        assertTrue(outputFile.name.endsWith("_before_screen.png"))
        assertArrayEquals(bytes, store.loadScreenshotBytes(path))
    }

    @Test
    fun saveScreenshotPreventsPathTraversalInSessionAndLabel() {
        val rootDir = temporaryFolder.newFolder("root")
        val store = ScreenshotStore(rootDir)

        val path = store.saveScreenshot("../../outside", "../escape", byteArrayOf(9))
        val outputFile = File(path).canonicalFile

        assertTrue(outputFile.toPath().startsWith(rootDir.canonicalFile.toPath()))
        assertTrue(outputFile.parentFile?.name.orEmpty().none { it == '.' || it == '/' || it == '\\' })
        assertTrue(outputFile.nameWithoutExtension.none { it == '.' || it == '/' || it == '\\' })
    }

    @Test
    fun loadScreenshotBytesRejectsPathsOutsideRoot() {
        val rootDir = temporaryFolder.newFolder("root")
        val outsideFile = temporaryFolder.newFile("outside.png")
        outsideFile.writeBytes(byteArrayOf(7, 7, 7))
        val store = ScreenshotStore(rootDir)

        assertNull(store.loadScreenshotBytes(outsideFile.absolutePath))
        assertNull(store.loadScreenshotBytes("../outside.png"))
    }

    @Test
    fun loadScreenshotBytesAcceptsRelativePathsInsideRoot() {
        val rootDir = temporaryFolder.newFolder("root")
        val store = ScreenshotStore(rootDir)
        val bytes = byteArrayOf(5, 6, 7)
        val absolutePath = store.saveScreenshot("session", "after", bytes)
        val relativePath = rootDir.canonicalFile.toPath()
            .relativize(File(absolutePath).canonicalFile.toPath())
            .toString()

        assertArrayEquals(bytes, store.loadScreenshotBytes(relativePath))
    }

    @Test
    fun loadScreenshotBytesRejectsDirectoriesAndMissingFiles() {
        val rootDir = temporaryFolder.newFolder("root")
        val store = ScreenshotStore(rootDir)

        assertNull(store.loadScreenshotBytes(rootDir.absolutePath))
        assertNull(store.loadScreenshotBytes(File(rootDir, "missing.png").absolutePath))
    }
}
