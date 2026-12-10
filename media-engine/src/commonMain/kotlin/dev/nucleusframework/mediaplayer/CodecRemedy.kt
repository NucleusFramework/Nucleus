package dev.nucleusframework.mediaplayer

/**
 * Something the user can install so the platform decodes [codec] ([VideoPlayerError.CodecError]):
 * a codec extension in the Microsoft Store on Windows.
 *
 * @param codec the codec it adds (`HEVC`, `AV1`, …).
 * @param name what to install, as its store names it ("HEVC Video Extensions").
 * @param isFree whether it costs nothing.
 * @param target where [open] goes: a `ms-windows-store://` page on Windows.
 */
public class CodecRemedy internal constructor(
    public val codec: String,
    public val name: String,
    public val isFree: Boolean,
    public val target: String,
    private val opener: suspend (String) -> Boolean,
) {
    /**
     * Sends the user to the fix (opens the store page, starts the installer); call it from the
     * app's own prompt. Returns whether it could be started. The media does not reopen by itself:
     * open it again once the user installed the codec.
     */
    public suspend fun open(): Boolean = opener(target)

    override fun toString(): String = "CodecRemedy($codec: $name, free=$isFree, $target)"

    override fun equals(other: Any?): Boolean =
        other is CodecRemedy && other.codec == codec && other.name == name && other.target == target

    override fun hashCode(): Int = (codec.hashCode() * 31 + name.hashCode()) * 31 + target.hashCode()
}
