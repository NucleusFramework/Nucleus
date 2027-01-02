# show-window-contents-while-dragging.ps1 — Turns on "Show window contents while dragging".
#
# Hosted runners are Windows Server images with the setting off: a dragged window only moves when
# the button is released, its outline follows the pointer meanwhile. Desktops have it on, and the
# headful cases that drag a window through the OS modal loop (#484) measure that live movement.

$ErrorActionPreference = 'Stop'

Add-Type -Namespace Nucleus -Name User32 -MemberDefinition @'
[DllImport("user32.dll", SetLastError = true)]
public static extern bool SystemParametersInfo(uint action, uint param, ref int value, uint flags);
[DllImport("user32.dll", SetLastError = true)]
public static extern bool SystemParametersInfo(uint action, uint param, System.IntPtr value, uint flags);
'@

$SPI_SETDRAGFULLWINDOWS = 0x25
$SPI_GETDRAGFULLWINDOWS = 0x26
$SPIF_UPDATEINIFILE_SENDCHANGE = 3

[void][Nucleus.User32]::SystemParametersInfo($SPI_SETDRAGFULLWINDOWS, 1, [System.IntPtr]::Zero, $SPIF_UPDATEINIFILE_SENDCHANGE)

$enabled = 0
[void][Nucleus.User32]::SystemParametersInfo($SPI_GETDRAGFULLWINDOWS, 0, [ref]$enabled, 0)
if ($enabled -ne 1) { throw 'Could not turn on "Show window contents while dragging"' }
Write-Host 'Window contents are shown while dragging'
