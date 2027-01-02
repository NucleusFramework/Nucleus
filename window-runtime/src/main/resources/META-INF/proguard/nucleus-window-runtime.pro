# Keep the MainDispatcherFactory implementation — ServiceLoader discovers it
# reflectively from META-INF/services and Compose Desktop's ProGuard pass
# would otherwise strip it as unreferenced, dropping `Dispatchers.Main` back
# to kotlinx-coroutines-swing and breaking AndroidX Lifecycle / Navigation
# under the Tao backend.
-keep class dev.nucleusframework.window.tao.dispatch.TaoMainDispatcherFactory {
    <init>(...);
    public *;
}
-keepnames class dev.nucleusframework.window.tao.dispatch.TaoMainCoroutineDispatcher
-keepnames class dev.nucleusframework.window.tao.dispatch.ImmediateTaoMainDispatcher

# kotlinx-coroutines' MainDispatcherLoader resolves the factory via the
# service file — keep it from being renamed or removed.
-keep class kotlinx.coroutines.internal.MainDispatcherFactory

# TaoCursorMappingKt.toTaoCursorIconCode unwraps Compose's AwtCursor via
# getMethod("getCursor"); without this rule ProGuard shrinks getCursor() away
# and every PointerIcon(java.awt.Cursor) falls back to the default arrow.
-keepclassmembers class androidx.compose.ui.input.pointer.AwtCursor {
    public java.awt.Cursor getCursor();
}

# Compose Hot Reload interop (TaoHotReloadBridgeImpl) is compileOnly and loaded with
# Class.forName only under the hot-reload agent, which brings these classes itself.
# An application that does not ship them has no hot reload to bridge to.
-dontwarn org.jetbrains.compose.reload.**
-dontwarn org.jetbrains.compose.devtools.api.**

# Partial redraw: NucleusLayerDamage and NucleusGraphicsLayerHooks are generated into
# Compose's jars by the Nucleus Gradle plugin only when partialRedraw is enabled.
# Without them the runtime catches the LinkageError and repaints whole frames.
-dontwarn androidx.compose.ui.node.NucleusLayerDamage
-dontwarn androidx.compose.ui.graphics.layer.NucleusGraphicsLayerHooks

# Native code calls back into listener interfaces nested in the bridges and into their
# implementations by method name (onPointerEvent, onDragData, pump, onQueryEndSession...),
# and builds MetalFrame by its constructor. They are no Bridge objects and ProGuard sees
# no caller, so the window package is kept whole.
-keep class dev.nucleusframework.window.** { *; }
