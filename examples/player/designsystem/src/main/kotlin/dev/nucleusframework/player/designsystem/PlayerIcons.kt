package dev.nucleusframework.player.designsystem

import org.jetbrains.jewel.ui.icon.IconKey
import org.jetbrains.jewel.ui.icons.AllIconsKeys

/** A player icon. Wraps Jewel's key so features do not depend on Jewel. */
@JvmInline
value class PlayerIcon internal constructor(
    internal val key: IconKey,
)

/** IntelliJ's own icons, picked for a media player. */
object PlayerIcons {
    val Play = PlayerIcon(AllIconsKeys.Actions.Execute)
    val Pause = PlayerIcon(AllIconsKeys.Actions.Pause)
    val Stop = PlayerIcon(AllIconsKeys.Actions.Suspend)
    val Previous = PlayerIcon(AllIconsKeys.Actions.Play_first)
    val Next = PlayerIcon(AllIconsKeys.Actions.Play_last)
    val Back = PlayerIcon(AllIconsKeys.Actions.Play_back)
    val Forward = PlayerIcon(AllIconsKeys.Actions.Play_forward)
    val Repeat = PlayerIcon(AllIconsKeys.Actions.Refresh)
    val Shuffle = PlayerIcon(AllIconsKeys.Actions.ShowAsTree)
    val Volume = PlayerIcon(AllIconsKeys.Actions.PlaySound)
    val Fullscreen = PlayerIcon(AllIconsKeys.Actions.MoveToWindow)
    val Playlist = PlayerIcon(AllIconsKeys.Actions.ListFiles)
    val Open = PlayerIcon(AllIconsKeys.Actions.MenuOpen)
    val Add = PlayerIcon(AllIconsKeys.General.Add)
    val Remove = PlayerIcon(AllIconsKeys.General.Remove)
    val Clear = PlayerIcon(AllIconsKeys.General.Delete)
    val MoveUp = PlayerIcon(AllIconsKeys.Actions.MoveUp)
    val MoveDown = PlayerIcon(AllIconsKeys.Actions.MoveDown)
    val Info = PlayerIcon(AllIconsKeys.General.Information)
    val Settings = PlayerIcon(AllIconsKeys.General.Settings)
    val Error = PlayerIcon(AllIconsKeys.General.BalloonError)
}
