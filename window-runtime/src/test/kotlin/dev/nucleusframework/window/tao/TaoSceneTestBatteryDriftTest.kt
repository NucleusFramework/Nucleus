package dev.nucleusframework.window.tao

import dev.nucleusframework.window.TitleBarHitTestTest
import dev.nucleusframework.window.tao.a11y.TaoA11yProjectionTest
import dev.nucleusframework.window.tao.deco.FullscreenOverlayVisibilityTest
import dev.nucleusframework.window.tao.dnd.TaoDropTransferableTest
import dev.nucleusframework.window.tao.dnd.TaoHeadlessDndTest
import dev.nucleusframework.window.tao.dnd.TaoOutboundFilesTest
import dev.nucleusframework.window.tao.dnd.TaoSyntheticDndTest
import dev.nucleusframework.window.tao.dnd.TaoTransferableAccessGuardTest
import dev.nucleusframework.window.tao.event.LinuxWheelDeltaTest
import dev.nucleusframework.window.tao.event.MacOsWheelDeltaTest
import dev.nucleusframework.window.tao.event.TaoCursorMappingTest
import dev.nucleusframework.window.tao.event.TaoDirectManipulationGestureTest
import dev.nucleusframework.window.tao.event.TaoKeyMappingTest
import dev.nucleusframework.window.tao.event.TaoKeyRepeatTest
import dev.nucleusframework.window.tao.event.TaoKeyboardModifiersDecodeTest
import dev.nucleusframework.window.tao.event.TaoSyntheticKeyTest
import dev.nucleusframework.window.tao.event.TaoSyntheticMouseWheelEventTest
import dev.nucleusframework.window.tao.event.TaoTouchEventTimeTest
import dev.nucleusframework.window.tao.event.TaoTrackpadScaleSessionTest
import dev.nucleusframework.window.tao.event.TaoWheelPinchZoomTest
import dev.nucleusframework.window.tao.event.Win32WheelDeltaTest
import dev.nucleusframework.window.tao.popup.StandaloneFramePumpTest
import dev.nucleusframework.window.tao.popup.StandalonePopupRenderReentryTest
import dev.nucleusframework.window.tao.scene.GpuResourceCacheTest
import dev.nucleusframework.window.tao.scene.LcdTextCaptureTest
import dev.nucleusframework.window.tao.scene.LcdTextTest
import dev.nucleusframework.window.tao.scene.PartialRedrawTest
import dev.nucleusframework.window.tao.scene.TaoImeSurroundingTextTest
import dev.nucleusframework.window.tao.scene.TaoOnScreenKeyboardTest
import dev.nucleusframework.window.tao.scene.TaoOutOfFrameExecutorTest
import dev.nucleusframework.window.tao.scene.TaoSceneAnimationTest
import dev.nucleusframework.window.tao.scene.TaoSceneContentSwapTest
import dev.nucleusframework.window.tao.scene.TaoSceneExceptionHandlerTest
import dev.nucleusframework.window.tao.scene.TaoSceneExceptionRouterTest
import dev.nucleusframework.window.tao.scene.TaoSceneImeTest
import dev.nucleusframework.window.tao.scene.TaoSceneKeyboardTest
import dev.nucleusframework.window.tao.scene.TaoSceneOuterLocalsBridgeTest
import dev.nucleusframework.window.tao.scene.TaoScenePointerSlopTest
import dev.nucleusframework.window.tao.scene.TaoScenePointerTest
import dev.nucleusframework.window.tao.scene.TaoScenePopupDisposedInLayoutTest
import dev.nucleusframework.window.tao.scene.TaoScenePopupTest
import dev.nucleusframework.window.tao.scene.TaoSceneRectManagerRaceTest
import dev.nucleusframework.window.tao.scene.TaoSceneRenderTest
import dev.nucleusframework.window.tao.scene.TaoSceneScrollTest
import dev.nucleusframework.window.tao.scene.TaoSceneSemanticsTest
import dev.nucleusframework.window.tao.scene.TaoSceneTrackpadPanTest
import dev.nucleusframework.window.tao.scene.TaoSceneTrackpadScaleTest
import dev.nucleusframework.window.tao.scene.TaoSceneWindowsTouchpadTest
import dev.nucleusframework.window.tao.scene.TaoTouchContactsTest
import dev.nucleusframework.window.tao.scene.TaoTrackpadPanRouterTest
import dev.nucleusframework.window.tao.workspace.DragControllerTest
import dev.nucleusframework.window.tao.workspace.HostGeometryTest
import dev.nucleusframework.window.tao.workspace.RelocatingSaveableStateRegistryTest
import dev.nucleusframework.window.tao.workspace.TransferDragTest
import dev.nucleusframework.window.tao.workspace.WindowGroupTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * Guards [TaoSceneTestBattery] against silent drift: the battery is a
 * hand-written, reflection-free registry (a GraalVM native-image
 * requirement), so a new `@Test` added to a stage-0/1 suite would silently
 * never run inside the native image unless it is also registered there.
 *
 * Two invariants:
 *  1. every `@Test` method (not `@Ignore`d) of every battery class has a
 *     matching battery case named `"<SimpleClassName>: <method name>"` — and
 *     nothing more;
 *  2. every test class in this module is either part of the battery or
 *     explicitly listed as JVM-only below (with the reason it can't run in
 *     the native image).
 */
class TaoSceneTestBatteryDriftTest {
    private val batteryClasses: List<Class<*>> =
        listOf(
            TaoGraphicsDeviceLossTest::class.java,
            GraphicsRecoveryTest::class.java,
            LinuxGraphicsRecoveryTest::class.java,
            TaoKeyMappingTest::class.java,
            NativePopupLayersTest::class.java,
            dev.nucleusframework.window.tao.popup.MacPopupPictureCullTest::class.java,
            TaoKeyboardModifiersDecodeTest::class.java,
            TaoKeyRepeatTest::class.java,
            TaoSyntheticKeyTest::class.java,
            TaoSyntheticMouseWheelEventTest::class.java,
            TaoTouchEventTimeTest::class.java,
            TaoTouchContactsTest::class.java,
            FullscreenOverlayVisibilityTest::class.java,
            Win32WheelDeltaTest::class.java,
            LinuxWheelDeltaTest::class.java,
            MacOsWheelDeltaTest::class.java,
            StandaloneFramePumpTest::class.java,
            StandalonePopupRenderReentryTest::class.java,
            TaoWheelPinchZoomTest::class.java,
            TaoWindowScrollTest::class.java,
            TaoWindowResizableTest::class.java,
            WindowWrapContentTest::class.java,
            TaoSceneRenderTest::class.java,
            TaoSceneKeyboardTest::class.java,
            TaoOnScreenKeyboardTest::class.java,
            TaoImeSurroundingTextTest::class.java,
            TaoSceneImeTest::class.java,
            TaoScenePointerTest::class.java,
            TaoScenePointerSlopTest::class.java,
            TaoSceneScrollTest::class.java,
            TaoSceneTrackpadPanTest::class.java,
            TaoTrackpadPanRouterTest::class.java,
            TaoSceneTrackpadScaleTest::class.java,
            TaoTrackpadScaleSessionTest::class.java,
            TaoDirectManipulationGestureTest::class.java,
            TaoSceneWindowsTouchpadTest::class.java,
            TaoScenePopupTest::class.java,
            TaoScenePopupDisposedInLayoutTest::class.java,
            TaoSceneOuterLocalsBridgeTest::class.java,
            TaoOutOfFrameExecutorTest::class.java,
            TaoSceneAnimationTest::class.java,
            TaoSceneContentSwapTest::class.java,
            TaoSceneExceptionHandlerTest::class.java,
            TaoSceneExceptionRouterTest::class.java,
            TaoSceneSemanticsTest::class.java,
            TaoA11yProjectionTest::class.java,
            TitleBarHitTestTest::class.java,
            LcdTextTest::class.java,
            WindowPositionerTest::class.java,
            OuterPositionTest::class.java,
            SatelliteWorkspaceTest::class.java,
            SatelliteDockedGeometryTest::class.java,
            DockLandingRectTest::class.java,
            DockZoneHintSidesTest::class.java,
            DockDropSlotsTest::class.java,
            SatelliteDockRankTest::class.java,
            SatelliteDockSidesTest::class.java,
            WorkspaceDragKindTest::class.java,
            SatelliteExtentRangeTest::class.java,
            SatelliteFixedPanelTest::class.java,
            DockTargetFromDraggedRectTest::class.java,
            RelocatingSaveableStateRegistryTest::class.java,
            WindowGroupTest::class.java,
            HostGeometryTest::class.java,
            DragControllerTest::class.java,
            TransferDragTest::class.java,
            TabWorkspaceTest::class.java,
            TabHoverPreviewTest::class.java,
            ApplicationScopeVectorPainterTest::class.java,
            PartialRedrawTest::class.java,
        )

    /** Classes that must stay out of the battery, with the reason. */
    private val jvmOnlyClasses: Map<Class<*>, String> =
        mapOf(
            GpuResourceCacheTest::class.java to "spawns fresh JVMs to isolate Skiko's cached system property",
            TaoMainDispatcherHandoffTest::class.java to "spawns real threads against the JVM dispatcher",
            TaoMainDispatcherReproTest::class.java to "spawns real threads against the JVM dispatcher",
            TaoMainDispatcherDelayQueueTest::class.java to "spawns real threads against the JVM dispatcher",
            TaoDecorationEventWireTest::class.java to "reads events.rs from the source tree",
            StandalonePanelNativeSmokeTest::class.java to "loads the Windows native popup chain",
            StandalonePanelLinuxNativeSmokeTest::class.java to "loads the Linux native popup chain",
            OutboundDragPumpNativeSmokeTest::class.java to "resolves the platform DnD JNI entry points",
            MacExternalTextureNativeSmokeTest::class.java to "drives a real Metal device + IOSurface import",
            LinuxExternalTextureNativeSmokeTest::class.java to "drives a real GBM/EGL device + DMA-BUF import",
            TaoRuntimeResizableSmokeTest::class.java to "opt-in headful smoke (NUCLEUS_TAO_SMOKE=1)",
            TaoMetalMissingPoolE2ETest::class.java to
                "opt-in headful e2e (NUCLEUS_TAO_SMOKE=1); spawns a child JVM",
            TaoPressAndHoldE2ETest::class.java to
                "opt-in headful e2e (NUCLEUS_TAO_SMOKE=1); spawns a child JVM",
            TaoSyntheticDndTest::class.java to "pins an AWT DropTarget; the no-AWT image never initialises AWT",
            TaoHeadlessDndTest::class.java to "spawns JVMs with a headless AWT and without java.desktop",
            TaoOutboundFilesTest::class.java to "launcher contract also exercised by the limited-module JVM probe",
            TaoSceneRectManagerRaceTest::class.java to
                "races the real AWT EDT against wall-clock frames; the no-AWT image never initialises AWT",
            TaoTransferableAccessGuardTest::class.java to "Compose interop ABI guard, not a scene behaviour",
            TaoDropTransferableTest::class.java to "pure payload-to-DataFlavor mapping, not a scene behaviour",
            TaoReachabilityMetadataDriftTest::class.java to
                "reads the source tree's metadata file and resolves its classes reflectively",
            TaoScrollWireDriftTest::class.java to
                "reads popup_panel.m / events.rs from the repo; wire guard, not a scene behaviour",
            TaoArchitectureComponentsWiringTest::class.java to
                "reads the three scene hosts from the repo; wire guard, not a scene behaviour",
            TaoMouseButtonWireDriftTest::class.java to
                "reads events.rs from the repo; wire guard, not a scene behaviour",
            TaoPointerKindWireDriftTest::class.java to
                "reads events.rs from the repo; wire guard, not a scene behaviour",
            TaoDirectManipulationWireDriftTest::class.java to
                "reads direct_manipulation.rs / events.rs / the GraalVM metadata from the repo; wire guard",
            dev.nucleusframework.window.tao.scene.TaoKeepScreenOnTest::class.java to
                "acquires real EnergyManager awake handles against the host OS",
            TaoSceneTestBatteryDriftTest::class.java to "meta-test for the battery itself",
            dev.nucleusframework.window.tao.scene.TaoArchitectureComponentsTest::class.java to
                "owner plumbing guard; viewModel { } comes from test-only lifecycle-viewmodel-compose",
            dev.nucleusframework.window.tao.workspace.RelocatedViewModelStoreTest::class.java to
                "viewModel { } comes from test-only lifecycle-viewmodel-compose",
            EventLoopHangDetectorTest::class.java to
                "pure-function hang state machine (#643); no ComposeScene",
            TaoEventLoopWatchdogMonkeyTest::class.java to
                "threads a real watchdog against a fake probe (#643); no ComposeScene",
            TaoEventLoopWatchdogExpectedStallTest::class.java to
                "times a real watchdog against a fake probe (#643); no ComposeScene",
            TaoEventLoopWatchdogSmokeTest::class.java to
                "opt-in headful e2e (NUCLEUS_TAO_SMOKE=1); freezes the real event loop",
            TaoMainThreadBindingSmokeTest::class.java to
                "opt-in headful e2e (NUCLEUS_TAO_SMOKE=1); runs the real event loop (#829)",
            TaoAwtFirstLaunchE2ETest::class.java to
                "opt-in headful e2e (NUCLEUS_TAO_SMOKE=1); spawns a child JVM that starts AWT first (#1085)",
            TaoHandleGetterDeadlockE2ETest::class.java to
                "opt-in headful e2e (NUCLEUS_TAO_SMOKE=1); polls window getters off the main thread in a child JVM",
            dev.nucleusframework.window.tao.scene.WaylandBufferScaleTest::class.java to
                "pure-function buffer alignment; already covered via TaoScenePopupTest in the battery",
            XdgPortalParentTest::class.java to
                "pure-Kotlin portal parent / xdg_foreign handle formatting, no scene",
            TaoWaylandAppIdTest::class.java to
                "pure-function Wayland app_id selection; no ComposeScene",
            TaoX11WmClassTest::class.java to
                "pure-function X11 WM_CLASS selection; no ComposeScene",
            dev.nucleusframework.window.tao.clipboard.TaoWindowsClipboardFormatsTest::class.java to
                "pure Win32 clipboard codecs (CF_HTML, UTF-16, DIB); no ComposeScene",
            dev.nucleusframework.window.tao.clipboard.TaoMacOsClipboardFormatsTest::class.java to
                "pure NSPasteboard payload mapping; no ComposeScene",
            dev.nucleusframework.window.tao.clipboard.TaoLinuxClipboardFormatsTest::class.java to
                "pure GTK selection codecs (text/html, URI lists); no ComposeScene",
            dev.nucleusframework.window.ChromeLogicTest::class.java to
                "unit tests for chrome helpers; no ComposeScene",
            NucleusWindowV2BridgeTest::class.java to
                "pure state mapping + geometry provider evaluation, no ComposeScene",
            TaoMonitorsTest::class.java to
                "parses the native monitor wire format; no ComposeScene",
            dev.nucleusframework.window.tao.popup.PopupScreenClampTest::class.java to
                "pure-function popup screen clamp geometry (#569); no ComposeScene",
            dev.nucleusframework.window.tao.popup.PopupDrawInflateTest::class.java to
                "pure-function popup draw margin geometry (#569); no ComposeScene",
            dev.nucleusframework.window.tao.popup.PopupScrimRegistryTest::class.java to
                "scrim bookkeeping + raster blend on a CPU bitmap (#569); no ComposeScene",
            LcdTextCaptureTest::class.java to
                "writes an AWT comparison PNG; diagnostic, not a scene behaviour",
            TaoApplicationExitTest::class.java to
                "pure finishTaoApplication / exitProcessOnExit mapping (#667); no ComposeScene",
            TaoSessionEndMonkeyTest::class.java to
                "seeded model of the Windows session-end state machine (#751); no ComposeScene",
            TaoCursorMappingTest::class.java to
                "exercises java.awt.Cursor reflection and classpath ProGuard rules (#1020); no ComposeScene",
            TaoDragCursorTest::class.java to
                "pure cursor state machine; no ComposeScene",
        )

    // An @Ignore'd test is disabled everywhere, so it must not be in the battery either.
    private fun testMethodNames(cls: Class<*>): List<String> =
        cls.declaredMethods
            .filter { it.isAnnotationPresent(org.junit.Test::class.java) }
            .filterNot { it.isAnnotationPresent(org.junit.Ignore::class.java) }
            .map { it.name }

    @Test
    fun `battery registry matches the @Test methods of its classes exactly`() {
        val expected =
            batteryClasses
                .flatMap { cls -> testMethodNames(cls).map { "${cls.simpleName}: $it" } }
                .sorted()
        val actual = TaoSceneTestBattery.runAll().map { it.name }.sorted()

        val missing = expected - actual.toSet()
        val stale = actual - expected.toSet()
        if (missing.isNotEmpty() || stale.isNotEmpty()) {
            fail(
                buildString {
                    appendLine("TaoSceneTestBattery is out of sync with the @Test methods.")
                    if (missing.isNotEmpty()) {
                        appendLine("Missing from the battery (add a run(...) entry):")
                        missing.forEach { appendLine("  - $it") }
                    }
                    if (stale.isNotEmpty()) {
                        appendLine("Registered but not matching any @Test method (rename or remove):")
                        stale.forEach { appendLine("  - $it") }
                    }
                },
            )
        }
        assertEquals(expected.size, actual.size, "battery must not register duplicates")
    }

    @Test
    fun `every test class in the module is either in the battery or explicitly JVM-only`() {
        val classesRoot =
            File(
                TaoSceneTestBatteryDriftTest::class.java.protectionDomain.codeSource.location
                    .toURI(),
            )
        val discovered =
            classesRoot
                .walkTopDown()
                .filter { it.isFile && it.extension == "class" && !it.name.contains('$') }
                .map {
                    it
                        .relativeTo(classesRoot)
                        .path
                        .removeSuffix(".class")
                        .replace(File.separatorChar, '.')
                }.mapNotNull { runCatching { Class.forName(it, false, javaClass.classLoader) }.getOrNull() }
                .filter { cls -> cls.declaredMethods.any { it.isAnnotationPresent(org.junit.Test::class.java) } }
                .toSet()

        val known = batteryClasses.toSet() + jvmOnlyClasses.keys
        val unaccounted = discovered - known
        if (unaccounted.isNotEmpty()) {
            fail(
                buildString {
                    appendLine("New test classes found that are neither in TaoSceneTestBattery nor declared JVM-only:")
                    unaccounted.forEach { appendLine("  - ${it.name}") }
                    appendLine("Register them in the battery (native-image coverage)")
                    appendLine("or add them to jvmOnlyClasses with a reason.")
                },
            )
        }
    }
}
