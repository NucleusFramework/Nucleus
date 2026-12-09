package androidx.compose.foundation.gestures;

/**
 * Compile-time stand-in for the class the Nucleus Gradle plugin generates into
 * Compose's {@code foundation-desktop} jar ({@code AwtToolkitFreeTransform}).
 * This source set is a {@code compileOnly} dependency of {@code main} and is
 * never packaged: at run time the class comes from the patched jar, or is
 * absent, which {@code TaoWheelEventCarrier} answers by falling back to an AWT
 * {@code MouseWheelEvent} (and the AWT toolkit it starts).
 */
public final class NucleusWheelEvent {
    /** {@code MouseWheelEvent.getScrollAmount()}: lines per notch. */
    public final int scrollAmount;

    /** {@code MouseWheelEvent.getScrollType() == WHEEL_BLOCK_SCROLL}. */
    public final boolean scrollByPage;

    /** Foundation's {@code isPreciseWheelRotation}: a fractional (high-resolution) wheel delta. */
    public final boolean preciseWheelRotation;

    /**
     * @param scrollAmount lines per notch
     * @param scrollByPage whether a notch scrolls a page
     * @param preciseWheelRotation whether the delta is high resolution
     */
    public NucleusWheelEvent(int scrollAmount, boolean scrollByPage, boolean preciseWheelRotation) {
        throw new UnsupportedOperationException("stub");
    }
}
