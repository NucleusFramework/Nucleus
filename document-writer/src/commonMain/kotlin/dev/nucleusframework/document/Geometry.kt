@file:Suppress("MagicNumber") // Thirds of a Bézier curve, page sizes

package dev.nucleusframework.document

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/** Readers keep coordinates as floats: past this they stop being exact to the hundredth of a point. */
private const val MAX_COORDINATE = 1e6f

internal fun coordinate(
    value: Float,
    name: String,
): Float {
    require(value.isFinite() && abs(value) <= MAX_COORDINATE) { "$name must be a finite number of points, was $value" }
    return value
}

internal fun positive(
    value: Float,
    name: String,
): Float {
    require(value.isFinite() && value > 0f && value <= MAX_COORDINATE) { "$name must be positive, was $value" }
    return value
}

internal fun fraction(
    value: Float,
    name: String,
): Float {
    require(value in 0f..1f) { "$name must be between 0 and 1, was $value" }
    return value
}

/** A page's size in points (1/72 inch). */
public class PageSize(
    public val width: Float,
    public val height: Float,
) {
    init {
        require(width in MIN_SIDE..MAX_SIDE && height in MIN_SIDE..MAX_SIDE) {
            "A page side must be between $MIN_SIDE and $MAX_SIDE points, was $width × $height"
        }
    }

    /** This size, turned a quarter. */
    public fun landscape(): PageSize = PageSize(maxOf(width, height), minOf(width, height))

    override fun equals(other: Any?): Boolean = other is PageSize && other.width == width && other.height == height

    override fun hashCode(): Int = width.hashCode() * HASH + height.hashCode()

    override fun toString(): String = "PageSize($width × $height pt)"

    /** The usual sizes. */
    @Suppress("MagicNumber")
    public companion object {
        // The limits of the format (ISO 32000-1, annex C)
        private const val MIN_SIDE = 3f
        private const val MAX_SIDE = 14_400f
        private const val HASH = 31

        /** ISO A3. */
        public val A3: PageSize = millimeters(297f, 420f)

        /** ISO A4. */
        public val A4: PageSize = millimeters(210f, 297f)

        /** ISO A5. */
        public val A5: PageSize = millimeters(148f, 210f)

        /** US Letter. */
        public val Letter: PageSize = PageSize(612f, 792f)

        /** US Legal. */
        public val Legal: PageSize = PageSize(612f, 1008f)

        /** A size given in millimeters. */
        public fun millimeters(
            width: Float,
            height: Float,
        ): PageSize = PageSize(width * 72f / 25.4f, height * 72f / 25.4f)
    }
}

/** A rectangle in points; the origin is the page's bottom left corner, y goes up. */
public class PageRectangle(
    public val left: Float,
    public val bottom: Float,
    public val right: Float,
    public val top: Float,
) {
    init {
        coordinate(left, "left")
        coordinate(bottom, "bottom")
        coordinate(right, "right")
        coordinate(top, "top")
        require(left <= right && bottom <= top) { "The rectangle is upside down: $left, $bottom, $right, $top" }
    }

    /** `right - left`. */
    public val width: Float get() = right - left

    /** `top - bottom`. */
    public val height: Float get() = top - bottom

    override fun equals(other: Any?): Boolean =
        other is PageRectangle &&
            other.left == left &&
            other.bottom == bottom &&
            other.right == right &&
            other.top == top

    override fun hashCode(): Int = listOf(left, bottom, right, top).hashCode()

    override fun toString(): String = "PageRectangle($left, $bottom, $right, $top)"
}

/** The transformation `x' = a·x + c·y + e`, `y' = b·x + d·y + f`. */
public class PageMatrix(
    public val a: Float,
    public val b: Float,
    public val c: Float,
    public val d: Float,
    public val e: Float,
    public val f: Float,
) {
    init {
        for (v in listOf(a, b, c, d, e, f)) coordinate(v, "A matrix value")
    }

    /** Applies this transformation, then [next]. */
    public fun then(next: PageMatrix): PageMatrix =
        PageMatrix(
            a * next.a + b * next.c,
            a * next.b + b * next.d,
            c * next.a + d * next.c,
            c * next.b + d * next.d,
            e * next.a + f * next.c + next.e,
            e * next.b + f * next.d + next.f,
        )

    internal val isInvertible: Boolean get() = abs(a.toDouble() * d - b.toDouble() * c) > MIN_DETERMINANT

    internal fun mapX(
        x: Float,
        y: Float,
    ): Float = a * x + c * y + e

    internal fun mapY(
        x: Float,
        y: Float,
    ): Float = b * x + d * y + f

    /** The smallest upright rectangle around the image of [r]. */
    internal fun bounds(r: PageRectangle): PageRectangle {
        val xs = listOf(mapX(r.left, r.bottom), mapX(r.right, r.bottom), mapX(r.left, r.top), mapX(r.right, r.top))
        val ys = listOf(mapY(r.left, r.bottom), mapY(r.right, r.bottom), mapY(r.left, r.top), mapY(r.right, r.top))
        return PageRectangle(xs.min(), ys.min(), xs.max(), ys.max())
    }

    /** The smallest upright rectangle around what this transformation sends to [r], as far as coordinates go. */
    internal fun inverseBounds(r: PageRectangle): PageRectangle {
        val determinant = a.toDouble() * d - b.toDouble() * c
        if (abs(determinant) <=
            MIN_DETERMINANT
        ) {
            return PageRectangle(-MAX_COORDINATE, -MAX_COORDINATE, MAX_COORDINATE, MAX_COORDINATE)
        }
        val xs = ArrayList<Float>()
        val ys = ArrayList<Float>()
        for (x in listOf(r.left, r.right)) {
            for (y in listOf(r.bottom, r.top)) {
                val dx = x.toDouble() - e
                val dy = y.toDouble() - f
                xs += ((d * dx - c * dy) / determinant).toFloat().coerceIn(-MAX_COORDINATE, MAX_COORDINATE)
                ys += ((a * dy - b * dx) / determinant).toFloat().coerceIn(-MAX_COORDINATE, MAX_COORDINATE)
            }
        }
        return PageRectangle(xs.min(), ys.min(), xs.max(), ys.max())
    }

    /** The usual transformations. */
    public companion object {
        private const val MIN_DETERMINANT = 1e-9
        private const val DEGREES = kotlin.math.PI / 180

        /** Leaves everything in place. */
        public val Identity: PageMatrix = PageMatrix(1f, 0f, 0f, 1f, 0f, 0f)

        /** Moves by ([x], [y]). */
        public fun translate(
            x: Float,
            y: Float,
        ): PageMatrix = PageMatrix(1f, 0f, 0f, 1f, x, y)

        /** Scales around the origin. */
        public fun scale(
            x: Float,
            y: Float = x,
        ): PageMatrix = PageMatrix(x, 0f, 0f, y, 0f, 0f)

        /** Turns counterclockwise around ([x], [y]). */
        public fun rotate(
            degrees: Float,
            x: Float = 0f,
            y: Float = 0f,
        ): PageMatrix {
            coordinate(degrees, "degrees")
            val cosine = cos(degrees * DEGREES).toFloat()
            val sine = sin(degrees * DEGREES).toFloat()
            return translate(-x, -y).then(PageMatrix(cosine, sine, -sine, cosine, 0f, 0f)).then(translate(x, y))
        }

        /** Slants to the right by [degrees], as an oblique face does. */
        public fun skew(degrees: Float): PageMatrix {
            require(degrees > -MAX_SKEW && degrees < MAX_SKEW) { "degrees must be under $MAX_SKEW, was $degrees" }
            return PageMatrix(1f, 0f, tan(degrees * DEGREES).toFloat(), 1f, 0f, 0f)
        }

        private const val MAX_SKEW = 89f
    }
}

/** A shape to fill, stroke or clip with, made by [PagePath] `{ moveTo(…); lineTo(…) }`. */
public class PagePath internal constructor(
    /** What it is made of: [MOVE] and the others, each with its coordinates in [coordinates]. */
    internal val verbs: ByteArray,
    internal val coordinates: FloatArray,
) {
    internal val isEmpty: Boolean get() = verbs.isEmpty()

    /** Draws a [PagePath]. Every segment needs a [moveTo] (or a whole shape) before it. */
    @Suppress("TooManyFunctions") // One per segment and shape.
    public class Builder internal constructor() {
        private var verbs = ByteArray(8)
        private var verbCount = 0
        private var coordinates = FloatArray(16)
        private var coordinateCount = 0
        private var x = 0f
        private var y = 0f
        private var started = false

        /** Starts a new outline at ([x], [y]). */
        public fun moveTo(
            x: Float,
            y: Float,
        ) {
            point(x, y)
            verb(MOVE)
            started = true
        }

        /** Goes straight to ([x], [y]). */
        public fun lineTo(
            x: Float,
            y: Float,
        ) {
            needStart()
            point(x, y)
            verb(LINE)
        }

        /** Goes to ([x], [y]) along a cubic Bézier curve. */
        public fun curveTo(
            control1X: Float,
            control1Y: Float,
            control2X: Float,
            control2Y: Float,
            x: Float,
            y: Float,
        ) {
            needStart()
            for (v in listOf(control1X, control1Y, control2X, control2Y, x, y)) coordinate(v, "A path coordinate")
            point(control1X, control1Y)
            point(control2X, control2Y)
            point(x, y)
            verb(CURVE)
        }

        /** Goes to ([x], [y]) along a quadratic Bézier curve. */
        public fun quadTo(
            controlX: Float,
            controlY: Float,
            x: Float,
            y: Float,
        ) {
            needStart()
            val fromX = this.x
            val fromY = this.y
            curveTo(
                fromX + (controlX - fromX) * 2 / 3,
                fromY + (controlY - fromY) * 2 / 3,
                x + (controlX - x) * 2 / 3,
                y + (controlY - y) * 2 / 3,
                x,
                y,
            )
        }

        /** Closes the outline; a new one needs [moveTo]. */
        public fun close() {
            needStart()
            verb(CLOSE)
            started = false
        }

        /** Adds a rectangle. */
        public fun rectangle(rectangle: PageRectangle) {
            point(rectangle.left, rectangle.bottom)
            add(rectangle.width)
            add(rectangle.height)
            verb(RECTANGLE)
            started = false
        }

        /** Adds a rectangle with round corners. */
        public fun roundRectangle(
            rectangle: PageRectangle,
            radius: Float,
        ) {
            require(radius >= 0f) { "radius must not be negative, was $radius" }
            val r = minOf(radius, rectangle.width / 2, rectangle.height / 2)
            if (r == 0f) return rectangle(rectangle)
            val k = r * (1 - ARC)
            with(rectangle) {
                moveTo(left + r, bottom)
                lineTo(right - r, bottom)
                curveTo(right - k, bottom, right, bottom + k, right, bottom + r)
                lineTo(right, top - r)
                curveTo(right, top - k, right - k, top, right - r, top)
                lineTo(left + r, top)
                curveTo(left + k, top, left, top - k, left, top - r)
                lineTo(left, bottom + r)
                curveTo(left, bottom + k, left + k, bottom, left + r, bottom)
            }
            close()
        }

        /** Adds the ellipse that fits in [rectangle]. */
        public fun ellipse(rectangle: PageRectangle) {
            val cx = (rectangle.left + rectangle.right) / 2
            val cy = (rectangle.bottom + rectangle.top) / 2
            val kx = rectangle.width / 2 * ARC
            val ky = rectangle.height / 2 * ARC
            with(rectangle) {
                moveTo(right, cy)
                curveTo(right, cy + ky, cx + kx, top, cx, top)
                curveTo(cx - kx, top, left, cy + ky, left, cy)
                curveTo(left, cy - ky, cx - kx, bottom, cx, bottom)
                curveTo(cx + kx, bottom, right, cy - ky, right, cy)
            }
            close()
        }

        private fun needStart() = check(started) { "A path segment needs moveTo first" }

        private fun point(
            x: Float,
            y: Float,
        ) {
            coordinate(x, "x")
            coordinate(y, "y")
            this.x = x
            this.y = y
            add(x)
            add(y)
        }

        private fun add(value: Float) {
            if (coordinateCount == coordinates.size) coordinates = coordinates.copyOf(coordinateCount * 2)
            coordinates[coordinateCount++] = value
        }

        private fun verb(verb: Byte) {
            if (verbCount == verbs.size) verbs = verbs.copyOf(verbCount * 2)
            verbs[verbCount++] = verb
        }

        internal fun build() = PagePath(verbs.copyOf(verbCount), coordinates.copyOf(coordinateCount))

        private companion object {
            /** How far a cubic's control points go to draw a quarter circle. */
            const val ARC = 0.5522848f
        }
    }

    /** Makes paths. */
    public companion object {
        internal const val MOVE: Byte = 0
        internal const val LINE: Byte = 1

        /** Two control points, then the end. */
        internal const val CURVE: Byte = 2
        internal const val CLOSE: Byte = 3

        /** Left, bottom, width and height. */
        internal const val RECTANGLE: Byte = 4

        /** The path [build] draws. */
        public operator fun invoke(build: Builder.() -> Unit): PagePath = Builder().apply(build).build()

        /** A straight line. */
        public fun line(
            fromX: Float,
            fromY: Float,
            toX: Float,
            toY: Float,
        ): PagePath =
            PagePath {
                moveTo(fromX, fromY)
                lineTo(toX, toY)
            }

        /** A rectangle. */
        public fun rectangle(rectangle: PageRectangle): PagePath = PagePath { rectangle(rectangle) }
    }
}
