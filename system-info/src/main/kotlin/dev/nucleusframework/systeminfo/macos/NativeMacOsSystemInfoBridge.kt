package dev.nucleusframework.systeminfo.macos

import dev.nucleusframework.core.runtime.NativeLibraryLoader
import dev.nucleusframework.graalvm.annotations.NativeImageAccess
import dev.nucleusframework.systeminfo.connectivityInfoOf
import dev.nucleusframework.systeminfo.powerEventOf
import dev.nucleusframework.systeminfo.powerStateOf

private const val LIBRARY_NAME = "nucleus_system_info"

// Slots of nativeProcessByPid's arrays, mirrored in nucleus_system_info_process.c.
internal const val PROCESS_LONG_PARENT_PID = 0
internal const val PROCESS_LONG_MEMORY = 1
internal const val PROCESS_LONG_VIRTUAL_MEMORY = 2
internal const val PROCESS_LONG_START_TIME = 3
internal const val PROCESS_LONG_RUN_TIME = 4
internal const val PROCESS_LONG_COUNT = 5

internal const val PROCESS_FLOAT_CPU_USAGE = 0
internal const val PROCESS_FLOAT_COUNT = 1

internal const val PROCESS_STRING_NAME = 0
internal const val PROCESS_STRING_EXE = 1
internal const val PROCESS_STRING_STATUS = 2
internal const val PROCESS_STRING_CMD = 3
internal const val PROCESS_STRING_CWD = 4
internal const val PROCESS_STRING_ROOT = 5
internal const val PROCESS_STRING_COUNT = 6

@Suppress("TooManyFunctions")
internal object NativeMacOsSystemInfoBridge {
    private val loaded = NativeLibraryLoader.load(LIBRARY_NAME, NativeMacOsSystemInfoBridge::class.java)

    val isLoaded: Boolean get() = loaded

    // OS Info
    @JvmStatic external fun nativeOsName(): String?

    @JvmStatic external fun nativeKernelVersion(): String?

    @JvmStatic external fun nativeOsVersion(): String?

    @JvmStatic external fun nativeLongOsVersion(): String?

    @JvmStatic external fun nativeDistributionId(): String?

    @JvmStatic external fun nativeHostName(): String?

    @JvmStatic external fun nativeCpuArch(): String?

    @JvmStatic external fun nativeUptime(): Long

    @JvmStatic external fun nativeBootTime(): Long

    // Memory
    @JvmStatic external fun nativeTotalMemory(): Long

    @JvmStatic external fun nativeFreeMemory(): Long

    @JvmStatic external fun nativeAvailableMemory(): Long

    @JvmStatic external fun nativeUsedMemory(): Long

    @JvmStatic external fun nativeTotalSwap(): Long

    @JvmStatic external fun nativeFreeSwap(): Long

    @JvmStatic external fun nativeUsedSwap(): Long

    // CPU
    @JvmStatic external fun nativeGlobalCpuUsage(): Float

    @JvmStatic external fun nativePhysicalCoreCount(): Int

    @JvmStatic external fun nativeCpuCount(): Int

    @JvmStatic external fun nativeCpuNames(): Array<String>?

    @JvmStatic external fun nativeCpuVendorIds(): Array<String>?

    @JvmStatic external fun nativeCpuBrands(): Array<String>?

    @JvmStatic external fun nativeCpuFrequencies(): LongArray?

    @JvmStatic external fun nativeCpuUsages(): FloatArray?

    // Disks
    @JvmStatic external fun nativeDiskCount(): Int

    @JvmStatic external fun nativeDiskNames(): Array<String>?

    @JvmStatic external fun nativeDiskFileSystems(): Array<String>?

    @JvmStatic external fun nativeDiskMountPoints(): Array<String>?

    @JvmStatic external fun nativeDiskTotalSpaces(): LongArray?

    @JvmStatic external fun nativeDiskAvailableSpaces(): LongArray?

    @JvmStatic external fun nativeDiskKinds(): Array<String>?

    @JvmStatic external fun nativeDiskRemovable(): BooleanArray?

    @JvmStatic external fun nativeDiskReadOnly(): BooleanArray?

    @JvmStatic external fun nativeDiskVolumeIds(): Array<String>?

    // DiskConnection ordinals, mirrored in nucleus_system_info_disk.c.
    @JvmStatic external fun nativeDiskConnections(): IntArray?

    @JvmStatic external fun nativeStartDiskMonitor(): Boolean

    @JvmStatic external fun nativeStopDiskMonitor()

    @JvmStatic external fun nativeStartEjectApproval(): Boolean

    @JvmStatic external fun nativeStopEjectApproval()

    // Components (temperature sensors)
    @JvmStatic external fun nativeComponentCount(): Int

    @JvmStatic external fun nativeComponentLabels(): Array<String>?

    @JvmStatic external fun nativeComponentTemperatures(): FloatArray?

    @JvmStatic external fun nativeComponentMaxTemperatures(): FloatArray?

    @JvmStatic external fun nativeComponentCriticalTemperatures(): FloatArray?

    // Network interfaces
    @JvmStatic external fun nativeNetworkCount(): Int

    @JvmStatic external fun nativeNetworkNames(): Array<String>?

    @JvmStatic external fun nativeNetworkReceivedBytes(): LongArray?

    @JvmStatic external fun nativeNetworkTransmittedBytes(): LongArray?

    @JvmStatic external fun nativeNetworkReceivedPackets(): LongArray?

    @JvmStatic external fun nativeNetworkTransmittedPackets(): LongArray?

    @JvmStatic external fun nativeNetworkErrorsReceived(): LongArray?

    @JvmStatic external fun nativeNetworkErrorsTransmitted(): LongArray?

    @JvmStatic external fun nativeNetworkMacAddresses(): Array<String>?

    @JvmStatic external fun nativeNetworkMtus(): LongArray?

    // Users
    @JvmStatic external fun nativeUserCount(): Int

    @JvmStatic external fun nativeUserNames(): Array<String>?

    @JvmStatic external fun nativeUserIds(): Array<String>?

    @JvmStatic external fun nativeUserGroupIds(): Array<String>?

    @JvmStatic external fun nativeUserGroups(): Array<String>?

    // Hardware — Motherboard
    @JvmStatic external fun nativeMotherboardName(): String?

    @JvmStatic external fun nativeMotherboardVendor(): String?

    @JvmStatic external fun nativeMotherboardVersion(): String?

    @JvmStatic external fun nativeMotherboardSerial(): String?

    @JvmStatic external fun nativeMotherboardAssetTag(): String?

    // Hardware — Product
    @JvmStatic external fun nativeProductName(): String?

    @JvmStatic external fun nativeProductFamily(): String?

    @JvmStatic external fun nativeProductSerial(): String?

    @JvmStatic external fun nativeProductSku(): String?

    @JvmStatic external fun nativeProductUuid(): String?

    @JvmStatic external fun nativeProductVersion(): String?

    @JvmStatic external fun nativeProductVendor(): String?

    // Processes
    @JvmStatic external fun nativeProcessCount(): Int

    @JvmStatic external fun nativeProcessPids(): LongArray?

    @JvmStatic external fun nativeProcessNames(): Array<String>?

    @JvmStatic external fun nativeProcessExes(): Array<String>?

    @JvmStatic external fun nativeProcessMemories(): LongArray?

    @JvmStatic external fun nativeProcessVirtualMemories(): LongArray?

    @JvmStatic external fun nativeProcessCpuUsages(): FloatArray?

    @JvmStatic external fun nativeProcessStatuses(): Array<String>?

    @JvmStatic external fun nativeProcessStartTimes(): LongArray?

    @JvmStatic external fun nativeProcessRunTimes(): LongArray?

    @JvmStatic external fun nativeProcessParentPids(): LongArray?

    @JvmStatic external fun nativeProcessCmds(): Array<String>?

    @JvmStatic external fun nativeProcessCwds(): Array<String>?

    @JvmStatic external fun nativeProcessRoots(): Array<String>?

    // Single process by PID: fills [longs], [floats] and [strings] at the PROCESS_* slots.
    @JvmStatic external fun nativeProcessByPid(
        pid: Long,
        longs: LongArray,
        floats: FloatArray,
        strings: Array<String?>,
    ): Boolean

    // GPUs
    @JvmStatic external fun nativeGpuCount(): Int

    @JvmStatic external fun nativeGpuNames(): Array<String>?

    @JvmStatic external fun nativeGpuVendorIds(): LongArray?

    @JvmStatic external fun nativeGpuDeviceIds(): LongArray?

    @JvmStatic external fun nativeGpuDedicatedVideoMemories(): LongArray?

    @JvmStatic external fun nativeGpuDedicatedSystemMemories(): LongArray?

    @JvmStatic external fun nativeGpuSharedSystemMemories(): LongArray?

    @JvmStatic external fun nativeGpuDriverVersions(): Array<String>?

    // GPU live metrics
    @JvmStatic external fun nativeGpuTemperatures(): FloatArray?

    @JvmStatic external fun nativeGpuUsages(): FloatArray?

    @JvmStatic external fun nativeGpuMemoryUsed(): LongArray?

    @JvmStatic external fun nativeGpuCoreClocks(): IntArray?

    @JvmStatic external fun nativeGpuMemoryClocks(): IntArray?

    @JvmStatic external fun nativeGpuFanSpeeds(): FloatArray?

    @JvmStatic external fun nativeGpuPowerDraws(): FloatArray?

    @JvmStatic external fun nativeRenderTier(): Int

    // Battery
    @JvmStatic external fun nativeBatteryPresent(): Boolean

    @JvmStatic external fun nativeBatteryExternalConnected(): Boolean

    @JvmStatic external fun nativeBatteryIsCharging(): Boolean

    @JvmStatic external fun nativeBatteryFullyCharged(): Boolean

    @JvmStatic external fun nativeBatteryCurrentCapacity(): Int

    @JvmStatic external fun nativeBatteryMaxCapacity(): Int

    @JvmStatic external fun nativeBatteryDesignCapacity(): Int

    @JvmStatic external fun nativeBatteryCycleCount(): Int

    @JvmStatic external fun nativeBatteryVoltage(): Int

    @JvmStatic external fun nativeBatteryAmperage(): Int

    @JvmStatic external fun nativeBatteryTemperature(): Float

    @JvmStatic external fun nativeBatteryTimeRemaining(): Int

    @JvmStatic external fun nativeBatteryManufacturer(): String?

    @JvmStatic external fun nativeBatteryModelName(): String?

    @JvmStatic external fun nativeBatterySerialNumber(): String?

    // Idle time
    @JvmStatic external fun nativeIdleTimeSeconds(): Long

    // Connectivity: { available (0/1), metered, level }, codes mirrored in
    // nucleus_system_info_connectivity.c and decoded by connectivityInfoOf().
    @JvmStatic external fun nativeQueryConnectivity(): IntArray

    @JvmStatic external fun nativeStartConnectivityMonitor(): Boolean

    @JvmStatic external fun nativeStopConnectivityMonitor()

    // Called from the NWPathMonitor queue on every connectivity change.
    @JvmStatic
    @NativeImageAccess(jni = true)
    fun onConnectivityChanged(
        available: Boolean,
        metered: Int,
        level: Int,
    ) {
        MacOsSystemInfo.connectivityMonitor.onChanged(connectivityInfoOf(available, metered, level))
    }

    // Power: the state as an int array of POWER_SLOT_* values, decoded by powerStateOf().
    @JvmStatic external fun nativeQueryPower(): IntArray

    @JvmStatic external fun nativeStartPowerMonitor(generation: Long): Boolean

    @JvmStatic external fun nativeStopPowerMonitor()

    // Nothing is held on macOS: picks whether the sleep / logout handshake waits for the handlers.
    @JvmStatic external fun nativeSetPowerInhibitors(
        suspend: Boolean,
        shutdown: Boolean,
    )

    // Called from the native power monitor thread on every state change.
    @JvmStatic
    @NativeImageAccess(jni = true)
    fun onPowerState(
        generation: Long,
        values: IntArray,
    ) {
        powerStateOf(values)?.let { MacOsSystemInfo.powerMonitor.onState(generation, it) }
    }

    // Called from the native power monitor thread for the events that run no handler.
    @JvmStatic
    @NativeImageAccess(jni = true)
    fun onPowerEvent(
        generation: Long,
        kind: Int,
        value: Long,
    ) {
        powerEventOf(kind, value)?.let { MacOsSystemInfo.powerMonitor.onEvent(generation, it) }
    }

    // Called from the native power monitor thread on kIOMessageSystemWillSleep; the sleep is
    // allowed (IOAllowPowerChange) when this returns.
    @JvmStatic
    @NativeImageAccess(jni = true)
    fun onPowerSuspending(
        generation: Long,
        budgetMs: Long,
    ) {
        MacOsSystemInfo.powerMonitor.onSuspending(generation, budgetMs)
    }

    // Called on AppKit's main thread on NSWorkspaceWillPowerOffNotification; the main thread (and
    // with it the logout) waits until this returns.
    @JvmStatic
    @NativeImageAccess(jni = true)
    fun onPowerShuttingDown(
        generation: Long,
        budgetMs: Long,
    ) {
        MacOsSystemInfo.powerMonitor.onShuttingDown(generation, budgetMs)
    }

    // Called from the DiskArbitration queue whenever a volume appeared, disappeared or was
    // (un)mounted.
    @JvmStatic
    @NativeImageAccess(jni = true)
    fun onDisksChanged() {
        MacOsSystemInfo.diskMonitor.onChanged()
    }

    // Called from the DiskArbitration approval queue before a volume is unmounted; returns
    // whether the unmount may proceed.
    @JvmStatic
    @NativeImageAccess(jni = true)
    fun onEjectRequest(mountPoint: String): Boolean = MacOsSystemInfo.onEjectRequest(mountPoint)
}
