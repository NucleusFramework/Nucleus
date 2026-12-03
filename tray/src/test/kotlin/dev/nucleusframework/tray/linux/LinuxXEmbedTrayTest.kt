package dev.nucleusframework.tray.linux

import dev.nucleusframework.tray.internal.LinuxTrayInitializer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The XEmbed fallback (#988): with no StatusNotifierItem host on the session bus, the tray docks an
 * icon into the X11 system tray ("System Tray Protocol Specification", `_NET_SYSTEM_TRAY_S0`).
 *
 * Black-box against a private Xvfb ([PrivateXServer]) where [XEmbedTrayHost] plays the tray
 * (stalonetray, trayer, a legacy panel) and drives the pointer and keyboard through XTest; the
 * SNI side is the shared private bus and its [SniPanel]. Skips without `Xvfb` or `libXtst`.
 */
class LinuxXEmbedTrayTest : LinuxTrayTestBase() {
    private val pid = ProcessHandle.current().pid()
    private val red = 0xFFD32F2F.toInt()
    private val blue = 0xFF1565C0.toInt()

    private fun xembed(block: () -> Unit) =
        linuxOnly {
            if (!XEmbedTrayHost.isAvailable) return@linuxOnly
            block()
        }

    private fun withoutWatcher(block: () -> Unit) {
        panel.stopWatcher()
        try {
            block()
        } finally {
            panel.startWatcher()
        }
    }

    private fun <T> tray(
        argb: Boolean = false,
        block: (XEmbedTrayHost) -> T,
    ): T = XEmbedTrayHost(PrivateXServer.display, argbVisual = argb).use(block)

    /** Our icon window once [host] embedded it. */
    private fun docked(
        host: XEmbedTrayHost,
        timeoutMs: Long = 5_000,
    ): Long =
        awaitValue("our icon docked into the XEmbed tray", timeoutMs) {
            host.embedded.lastOrNull { host.pidOf(it) == pid }
        }

    private fun near(
        actual: Int?,
        argb: Int,
    ): Boolean {
        if (actual == null) return false
        return (0..2).all { shift ->
            abs(((actual shr (shift * 8)) and 0xFF) - ((argb shr (shift * 8)) and 0xFF)) <= 3
        }
    }

    private fun awaitColor(
        host: XEmbedTrayHost,
        window: Long,
        argb: Int,
    ) = awaitTrue("icon drawn in #%06x".format(argb and 0xFFFFFF)) {
        val box = host.boxOf(window) ?: return@awaitTrue false
        box.width == 24 && near(host.pixel(window, 12, 12), argb)
    }

    private fun menus(host: XEmbedTrayHost) = host.windowsNamed(MENU)

    @Test
    fun `without a StatusNotifierItem watcher the icon docks into the XEmbed tray`() =
        xembed {
            withoutWatcher {
                tray { host ->
                    init("xe-basic", iconPath = LinuxFixtures.png(red)) { Item("x") {} }
                    val icon = docked(host)
                    awaitColor(host, icon, red)
                }
            }
        }

    @Test
    fun `a watcher with no host registered is no host, and the icon leaves the tray once one registers`() =
        xembed {
            panel.setHostRegistered(false)
            try {
                tray { host ->
                    init("xe-hostless", iconPath = LinuxFixtures.png(red)) { Item("x") {} }
                    val icon = docked(host)
                    awaitColor(host, icon, red)
                    // The SNI item stays registered all along, so a host that comes finds it.
                    val service = panel.serviceOf("xe-hostless")
                    panel.setHostRegistered(true)
                    awaitTrue("icon gone from the XEmbed tray") { icon !in host.embedded }
                    assertEquals(service, panel.serviceOf("xe-hostless"))
                    // And back when the host quits.
                    panel.setHostRegistered(false)
                    val again = docked(host)
                    awaitColor(host, again, red)
                }
            } finally {
                panel.setHostRegistered(true)
            }
        }

    @Test
    fun `with a StatusNotifierItem host nothing docks`() =
        xembed {
            tray { host ->
                init("xe-sni", iconPath = LinuxFixtures.png(red)) { Item("x") {} }
                panel.serviceOf("xe-sni")
                Thread.sleep(1_500)
                assertTrue(host.docks.none { host.pidOf(it.window) == pid }, "docked although a host is there")
            }
        }

    @Test
    fun `the icon docks into a tray that starts later, and again after that tray restarts`() =
        xembed {
            withoutWatcher {
                init("xe-late", iconPath = LinuxFixtures.png(red)) { Item("x") {} }
                Thread.sleep(800)
                val first =
                    tray { host ->
                        docked(host).also { awaitColor(host, it, red) }
                    }
                tray { host ->
                    val second = docked(host)
                    assertTrue(second != first, "a new icon window after the tray restarted")
                    awaitColor(host, second, red)
                }
            }
        }

    @Test
    fun `icon updates, ARGB trays, and dispose undocks`() =
        xembed {
            withoutWatcher {
                tray(argb = true) { host ->
                    init("xe-update", iconPath = LinuxFixtures.png(red)) { Item("x") {} }
                    val icon = docked(host)
                    awaitColor(host, icon, red)
                    init("xe-update", iconPath = LinuxFixtures.png(blue)) { Item("x") {} }
                    awaitColor(host, icon, blue)
                    LinuxTrayInitializer.dispose("xe-update")
                    awaitTrue("icon gone") { icon !in host.embedded }
                }
            }
        }

    @Test
    fun `left click runs the primary action, right click opens the menu, Escape closes it`() =
        xembed {
            withoutWatcher {
                tray { host ->
                    val primary = AtomicInteger()
                    val opened = AtomicInteger()
                    val items = AtomicInteger()
                    init(
                        "xe-click",
                        onLeftClick = { primary.incrementAndGet() },
                        onMenuOpened = { opened.incrementAndGet() },
                    ) { Item("Item") { items.incrementAndGet() } }
                    val icon = docked(host)
                    host.clickWindow(icon, 1)
                    awaitTrue("primary action") { primary.get() == 1 }
                    assertTrue(menus(host).isEmpty(), "no menu on a primary click")

                    host.clickWindow(icon, 3)
                    awaitTrue("menu shown") { menus(host).size == 1 }
                    awaitTrue("onMenuOpened") { opened.get() == 1 }
                    host.key(XEmbedTrayHost.XK_ESCAPE)
                    awaitTrue("menu closed") { menus(host).isEmpty() }
                    Thread.sleep(200)
                    assertEquals(0, items.get())
                    assertEquals(1, primary.get())
                }
            }
        }

    @Test
    fun `the menu is driven by keyboard and pointer and only clickable items fire`() =
        xembed {
            withoutWatcher {
                tray { host ->
                    val clicks = ConcurrentLinkedQueue<String>()
                    init("xe-menu") {
                        Item("Disabled", isEnabled = false) { clicks += "Disabled" }
                        Item("First") { clicks += "First" }
                        Divider()
                        SubMenu("Sub") { Item("Inner") { clicks += "Inner" } }
                        SubMenu("Off", isEnabled = false) { Item("Hidden") { clicks += "Hidden" } }
                        CheckableItem("Check", false, { clicks += "Check" })
                    }
                    val icon = docked(host)

                    // No primary action: a left click opens the menu. The disabled entry is skipped.
                    host.clickWindow(icon, 1)
                    awaitTrue("menu shown") { menus(host).size == 1 }
                    host.key(XEmbedTrayHost.XK_DOWN)
                    host.key(XEmbedTrayHost.XK_RETURN)
                    awaitTrue("First clicked") { clicks.toList() == listOf("First") }
                    awaitTrue("menu closed after a click") { menus(host).isEmpty() }

                    // Down twice reaches the submenu (the divider is skipped), Right opens it.
                    host.clickWindow(icon, 1)
                    awaitTrue("menu shown") { menus(host).size == 1 }
                    repeat(2) { host.key(XEmbedTrayHost.XK_DOWN) }
                    host.key(XEmbedTrayHost.XK_RIGHT)
                    awaitTrue("submenu shown") { menus(host).size == 2 }
                    host.key(XEmbedTrayHost.XK_LEFT)
                    awaitTrue("submenu closed") { menus(host).size == 1 }
                    host.key(XEmbedTrayHost.XK_RIGHT)
                    awaitTrue("submenu shown again") { menus(host).size == 2 }
                    host.key(XEmbedTrayHost.XK_RETURN)
                    awaitTrue("Inner clicked") { clicks.toList() == listOf("First", "Inner") }
                    awaitTrue("whole menu closed") { menus(host).isEmpty() }

                    // Down skips the disabled submenu; Up wraps around to the last entry.
                    host.clickWindow(icon, 1)
                    awaitTrue("menu shown") { menus(host).size == 1 }
                    host.key(XEmbedTrayHost.XK_UP)
                    host.key(XEmbedTrayHost.XK_RETURN)
                    awaitTrue("Check clicked") { clicks.toList() == listOf("First", "Inner", "Check") }

                    // An outside click closes the menu and clicks nothing.
                    host.clickWindow(icon, 1)
                    awaitTrue("menu shown") { menus(host).size == 1 }
                    host.click(1_200, 700)
                    awaitTrue("menu closed by an outside click") { menus(host).isEmpty() }
                    Thread.sleep(200)
                    assertEquals(listOf("First", "Inner", "Check"), clicks.toList())
                }
            }
        }

    @Test
    fun `a pointer click on an item runs it`() =
        xembed {
            withoutWatcher {
                tray { host ->
                    val clicks = AtomicInteger()
                    init("xe-pointer") { Item("Only item") { clicks.incrementAndGet() } }
                    val icon = docked(host)
                    host.clickWindow(icon, 3)
                    val menu = awaitValue("menu shown") { menus(host).singleOrNull() }
                    host.move(menu.centerX, menu.y + menu.height / 2 - 1)
                    host.click(menu.centerX, menu.y + menu.height / 2)
                    awaitTrue("item clicked") { clicks.get() == 1 }
                    awaitTrue("menu closed") { menus(host).isEmpty() }
                }
            }
        }

    @Test
    fun `the tooltip shows on hover`() =
        xembed {
            withoutWatcher {
                tray { host ->
                    init("xe-tip", tooltip = "Hello tray") { Item("x") {} }
                    val icon = docked(host)
                    val box = awaitValue("icon box") { host.boxOf(icon) }
                    host.move(box.centerX, box.y + box.height / 2)
                    awaitTrue("tooltip shown") { host.windowsNamed(TOOLTIP).size == 1 }
                    host.move(1_000, 600)
                    awaitTrue("tooltip hidden") { host.windowsNamed(TOOLTIP).isEmpty() }
                }
            }
        }

    private companion object {
        const val MENU = "NucleusTrayMenu"
        const val TOOLTIP = "NucleusTrayTooltip"
    }
}
