package dev.droidkit.pocketharness.ghost

import dev.droidkit.pocketharness.core.CapturedDisplayFrame
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GhostDisplayManagerTest {
    private class FakeVirtualDisplayHandle(
        override val displayId: Int
    ) : VirtualDisplayHandle {
        var released: Boolean = false
        var attachedSurface: Any? = null
        var capturedFrame: CapturedDisplayFrame? = null

        override fun captureFrame(): CapturedDisplayFrame? = capturedFrame

        override fun attachPreviewSurface(surface: Any?) {
            attachedSurface = surface
        }

        override fun release() {
            released = true
        }
    }

    private class FakeVirtualDisplayFactory : VirtualDisplayFactory {
        data class Request(
            val name: String,
            val width: Int,
            val height: Int,
            val dpi: Int,
            val frameCallback: GhostDisplayFrameCallback
        )

        val requests = mutableListOf<Request>()
        val handles = mutableListOf<FakeVirtualDisplayHandle>()
        var nextDisplayId = 41
        var failure: Exception? = null

        override fun createVirtualDisplay(
            name: String,
            width: Int,
            height: Int,
            dpi: Int,
            frameCallback: GhostDisplayFrameCallback
        ): VirtualDisplayHandle {
            requests += Request(name, width, height, dpi, frameCallback)
            failure?.let { throw it }
            val handle = FakeVirtualDisplayHandle(nextDisplayId++)
            handles += handle
            return handle
        }

        fun emitFrame(requestIndex: Int, bytes: ByteArray, capturedAtMs: Long = System.currentTimeMillis()) {
            val request = requests[requestIndex]
            val handle = handles[requestIndex]
            request.frameCallback.onFrame(handle.displayId, bytes, capturedAtMs)
        }
    }

    private fun createManager(
        factory: FakeVirtualDisplayFactory,
        sdkInt: Int,
        frameStore: GhostDisplayFrameStore = GhostDisplayFrameStore()
    ): Pair<GhostDisplayManager, GhostDisplayFrameStore> {
        val manager = GhostDisplayManager(
            virtualDisplayFactory = factory,
            frameStore = frameStore,
            sdkIntProvider = { sdkInt }
        )
        return manager to frameStore
    }

    @Test
    fun `api 34 creates distinct virtual displays for concurrent sessions`() {
        val factory = FakeVirtualDisplayFactory()
        val (manager, _) = createManager(factory, sdkInt = 34)

        val first = manager.createDisplayForSession("session-one")
        val second = manager.createDisplayForSession("session-two")

        assertTrue(first.displayId > 0)
        assertTrue(second.displayId > 0)
        assertNotEquals(first.displayId, second.displayId)
        assertTrue(first.isVirtual)
        assertTrue(second.isVirtual)
        assertFalse(first.isFallbackMainDisplay)
        assertFalse(second.isFallbackMainDisplay)
        assertEquals(2, factory.requests.size)
        assertEquals(
            listOf(first.displayId, second.displayId),
            manager.displays.value.map { it.displayId }
        )
    }

    @Test
    fun `createDisplayForSession is idempotent for the same session`() {
        val factory = FakeVirtualDisplayFactory()
        val (manager, _) = createManager(factory, sdkInt = 34)

        val first = manager.createDisplayForSession("same-session")
        val second = manager.createDisplayForSession("same-session")

        assertSame(first, second)
        assertEquals(1, factory.requests.size)
        assertEquals(1, manager.displays.value.size)
    }

    @Test
    fun `api 30 through 33 fall back to main display without creating a virtual display`() {
        for (sdkInt in 30..33) {
            val factory = FakeVirtualDisplayFactory()
            val (manager, _) = createManager(factory, sdkInt = sdkInt)

            val info = manager.createDisplayForSession("legacy-session-$sdkInt")

            assertFalse(manager.isGhostModeSupported())
            assertEquals(0, info.displayId)
            assertFalse(info.isVirtual)
            assertTrue(info.isFallbackMainDisplay)
            assertTrue(factory.requests.isEmpty())
            assertEquals(info, manager.getDisplayForSession("legacy-session-$sdkInt"))
            assertEquals(info, manager.getDisplay(0))
        }
    }

    @Test
    fun `security exception on Android 14 fails allocation instead of falling back to main display`() {
        val factory = FakeVirtualDisplayFactory().apply {
            failure = SecurityException("virtual display permission denied")
        }
        val (manager, _) = createManager(factory, sdkInt = 34)

        val thrown = assertThrows(SecurityException::class.java) {
            manager.createDisplayForSession("denied-session")
        }

        assertEquals("virtual display permission denied", thrown.message)
        assertEquals(1, factory.requests.size)
        assertNull(manager.getDisplayForSession("denied-session"))
        assertTrue(manager.displays.value.isEmpty())
    }

    @Test
    fun `interactive display flags match the API 35 shell-validated bit set`() {
        assertEquals(0x16549, GhostDisplayFlags.TRUSTED_INTERACTIVE)
        assertEquals(0x2149, GhostDisplayFlags.PUBLIC_UNTRUSTED_INTERACTIVE)
    }

    @Test
    fun `custom display name is passed through to factory and info`() {
        val factory = FakeVirtualDisplayFactory()
        val (manager, _) = createManager(factory, sdkInt = 35)

        val info = manager.createDisplayForSession("named-session", name = "DroidKit Eval ghost01")

        assertEquals("DroidKit Eval ghost01", info.name)
        assertEquals("DroidKit Eval ghost01", factory.requests.single().name)
    }

    @Test
    fun `destroyDisplay releases resources clears frame and updates displays flow`() {
        val factory = FakeVirtualDisplayFactory()
        val (manager, _) = createManager(factory, sdkInt = 34)
        val first = manager.createDisplayForSession("session-one")
        val second = manager.createDisplayForSession("session-two")
        val frame = byteArrayOf(1, 2, 3)
        factory.emitFrame(requestIndex = 0, bytes = frame)

        manager.destroyDisplay(first.displayId)

        assertTrue(factory.handles[0].released)
        assertFalse(factory.handles[1].released)
        assertNull(manager.getDisplay(first.displayId))
        assertNull(manager.captureFrame(first.displayId))
        assertEquals(listOf(second.displayId), manager.displays.value.map { it.displayId })
    }

    @Test
    fun `destroyDisplayForSession releases only that session display`() {
        val factory = FakeVirtualDisplayFactory()
        val (manager, _) = createManager(factory, sdkInt = 34)
        val first = manager.createDisplayForSession("session-one")
        val second = manager.createDisplayForSession("session-two")

        manager.destroyDisplayForSession("session-one")

        assertTrue(factory.handles[0].released)
        assertFalse(factory.handles[1].released)
        assertNull(manager.getDisplayForSession("session-one"))
        assertEquals(second, manager.getDisplayForSession("session-two"))
        assertEquals(listOf(second.displayId), manager.displays.value.map { it.displayId })
    }

    @Test
    fun `destroyDisplay zero removes fallback session registration`() {
        val factory = FakeVirtualDisplayFactory()
        val (manager, _) = createManager(factory, sdkInt = 30)
        manager.createDisplayForSession("fallback-session")

        manager.destroyDisplay(0)

        assertNull(manager.getDisplayForSession("fallback-session"))
        assertTrue(manager.displays.value.isEmpty())
    }

    @Test
    fun `captureFrame returns latest frame and updateActivePackage updates state flow`() {
        val factory = FakeVirtualDisplayFactory()
        val (manager, frameStore) = createManager(factory, sdkInt = 34)
        val info = manager.createDisplayForSession("capture-session")
        val firstFrame = byteArrayOf(9, 8, 7)
        val secondFrame = byteArrayOf(6, 5, 4)
        factory.emitFrame(requestIndex = 0, bytes = firstFrame)
        factory.emitFrame(requestIndex = 0, bytes = secondFrame)

        assertArrayEquals(secondFrame, manager.captureFrame(info.displayId)?.pngBytes)
        assertEquals(2L, frameStore.metadata(info.displayId)?.frameCount)

        manager.updateActivePackage(info.displayId, "dev.example.agent")

        assertEquals("dev.example.agent", manager.getDisplay(info.displayId)?.activePackage)
        assertEquals("dev.example.agent", manager.displays.value.single().activePackage)
    }

    @Test
    fun `stored callback frame keeps its original capture timestamp`() {
        val factory = FakeVirtualDisplayFactory()
        val (manager, frameStore) = createManager(factory, sdkInt = 34)
        val info = manager.createDisplayForSession("timestamp-session")

        factory.emitFrame(requestIndex = 0, bytes = byteArrayOf(1, 2, 3), capturedAtMs = 1_234L)

        assertEquals(1_234L, manager.captureFrame(info.displayId)?.capturedAtMs)
        assertEquals(1_234L, frameStore.metadata(info.displayId)?.timestampMs)
    }

    @Test
    fun `direct cached frame is stored without being restamped`() {
        val factory = FakeVirtualDisplayFactory()
        val (manager, frameStore) = createManager(factory, sdkInt = 34)
        val info = manager.createDisplayForSession("direct-timestamp-session")
        val cachedFrame = CapturedDisplayFrame(byteArrayOf(4, 5, 6), capturedAtMs = 2_345L)
        factory.handles.single().capturedFrame = cachedFrame

        assertEquals(cachedFrame, manager.captureFrame(info.displayId))
        assertEquals(cachedFrame, manager.captureFrame(info.displayId))
        assertEquals(2_345L, frameStore.metadata(info.displayId)?.timestampMs)
    }

    @Test
    fun `attachPreviewSurface delegates surface swaps to virtual display handle`() {
        val factory = FakeVirtualDisplayFactory()
        val (manager, _) = createManager(factory, sdkInt = 34)
        val info = manager.createDisplayForSession("preview-session")
        val previewSurface = Any()

        manager.attachPreviewSurface(info.displayId, previewSurface)
        assertSame(previewSurface, factory.handles[0].attachedSurface)

        manager.attachPreviewSurface(info.displayId, null)
        assertNull(factory.handles[0].attachedSurface)
    }
}
