package dev.nucleusframework.tray.internal

import dev.nucleusframework.tray.InternalNucleusTrayApi
import dev.nucleusframework.tray.internal.windows.WindowsNativeBridge
import dev.nucleusframework.tray.internal.windows.WindowsTrayManager
import dev.nucleusframework.tray.menu.TrayMenuBuilder
import dev.nucleusframework.tray.menu.internal.WindowsTrayMenuBuilderImpl

/** Windows tray icons by id. Every call is thread-safe and never waits on a tray thread except [dispose]. */
@InternalNucleusTrayApi
public object WindowsTrayInitializer {
    private val trayManagers = HashMap<String, WindowsTrayManager>()

    init {
        // A JVM that exits with icons still registered leaves "ghost" icons in the notification
        // area until the user hovers them: remove them on the way out.
        Runtime.getRuntime().addShutdownHook(
            Thread(
                { synchronized(this) { trayManagers.values.toList() }.forEach { it.stop() } },
                "NucleusTray-shutdown",
            ),
        )
    }

    /** Native notification-area region ("top-left" | "top-right" | …), or `null` if unavailable. */
    public fun notificationIconsRegion(): String? =
        runCatching {
            WindowsNativeBridge.nativeGetNotificationIconsRegion()
        }.getOrNull()

    /** Creates tray [id], or updates it when it exists. Returns at once: the change is applied by the tray's thread. */
    internal fun initialize(
        id: String,
        iconPath: String,
        tooltip: String,
        onLeftClick: (() -> Unit)? = null,
        menuContent: (TrayMenuBuilder.() -> Unit)? = null,
        onMenuOpened: (() -> Unit)? = null,
    ) {
        val manager = synchronized(this) { trayManagers.getOrPut(id) { WindowsTrayManager(id) } }
        val menuItems = WindowsTrayMenuBuilderImpl(manager).apply { menuContent?.invoke(this) }.build()
        manager.submit(WindowsTrayManager.State(iconPath, tooltip, onLeftClick, onMenuOpened, menuItems))
    }

    /** Same as [initialize]: creates or updates tray [id]. */
    internal fun update(
        id: String,
        iconPath: String,
        tooltip: String,
        onLeftClick: (() -> Unit)? = null,
        menuContent: (TrayMenuBuilder.() -> Unit)? = null,
        onMenuOpened: (() -> Unit)? = null,
    ): Unit = initialize(id, iconPath, tooltip, onLeftClick, menuContent, onMenuOpened)

    /** Removes tray [id] and waits for its thread to end. */
    internal fun dispose(id: String) {
        synchronized(this) { trayManagers.remove(id) }?.stop()
    }

    /** Forces a fresh capture of the icon position: Windows may reorganize icons after creation. */
    public fun refreshPosition(id: String) {
        synchronized(this) { trayManagers[id] }?.refreshPosition()
    }

    /** Latest Shell registration for [id]. The tray thread checks again asynchronously. */
    internal fun isAvailable(id: String): Boolean = synchronized(this) { trayManagers[id] }?.isAvailable() == true

    /** Hidden window and Shell icon id of tray [id], for diagnostics and tests. */
    internal fun nativeIdentity(id: String): Pair<Long, Int>? =
        synchronized(this) { trayManagers[id] }?.nativeIdentity()

    /** Hidden window and Shell icon id of every live tray, by id (diagnostics and tests). */
    internal fun nativeIdentities(): Map<String, Pair<Long, Int>> =
        synchronized(this) { trayManagers.toMap() }
            .mapNotNull { (id, m) ->
                m.nativeIdentity()?.let { id to it }
            }.toMap()

    /** Waits until tray [id] exists natively (or failed to); false on timeout. */
    internal fun awaitInitialized(
        id: String,
        timeoutMs: Long,
    ): Boolean = synchronized(this) { trayManagers[id] }?.awaitInitialized(timeoutMs) ?: false
}
