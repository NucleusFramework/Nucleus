package dev.nucleusframework.systeminfo.windows

import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.systeminfo.ConnectivityMonitor
import dev.nucleusframework.systeminfo.DiskMonitor
import dev.nucleusframework.systeminfo.EjectArbiter
import dev.nucleusframework.systeminfo.PlatformSystemInfo
import dev.nucleusframework.systeminfo.PowerMonitor
import dev.nucleusframework.systeminfo.PowerNative
import dev.nucleusframework.systeminfo.connectivityInfoOf
import dev.nucleusframework.systeminfo.diskScanLock
import dev.nucleusframework.systeminfo.model.BatteryInfo
import dev.nucleusframework.systeminfo.model.BatteryState
import dev.nucleusframework.systeminfo.model.ComponentInfo
import dev.nucleusframework.systeminfo.model.ConnectivityInfo
import dev.nucleusframework.systeminfo.model.CpuGlobalInfo
import dev.nucleusframework.systeminfo.model.CpuInfo
import dev.nucleusframework.systeminfo.model.DiskConnection
import dev.nucleusframework.systeminfo.model.DiskInfo
import dev.nucleusframework.systeminfo.model.GpuInfo
import dev.nucleusframework.systeminfo.model.MemoryInfo
import dev.nucleusframework.systeminfo.model.MotherboardInfo
import dev.nucleusframework.systeminfo.model.NetworkInterfaceInfo
import dev.nucleusframework.systeminfo.model.OsInfo
import dev.nucleusframework.systeminfo.model.PowerEvent
import dev.nucleusframework.systeminfo.model.PowerState
import dev.nucleusframework.systeminfo.model.ProcessInfo
import dev.nucleusframework.systeminfo.model.ProductInfo
import dev.nucleusframework.systeminfo.model.RenderTier
import dev.nucleusframework.systeminfo.model.UserInfo
import dev.nucleusframework.systeminfo.powerStateOf
import dev.nucleusframework.systeminfo.splitCommandLine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

@Suppress("TooManyFunctions", "ReturnCount")
internal object WindowsSystemInfo : PlatformSystemInfo {
    private val bridge = NativeWindowsSystemInfoBridge

    // isLoaded can be true off-Windows: NativeLibraryLoader caches by library name,
    // and every platform ships nucleus_system_info. JNI symbols are class-specific.
    private fun ready(): Boolean = Platform.Current == Platform.Windows && bridge.isLoaded

    override fun isAvailable(): Boolean = ready()

    override fun osInfo(): OsInfo? {
        if (!ready()) return null
        return OsInfo(
            name = bridge.nativeOsName(),
            kernelVersion = bridge.nativeKernelVersion(),
            osVersion = bridge.nativeOsVersion(),
            longOsVersion = bridge.nativeLongOsVersion(),
            distributionId = bridge.nativeDistributionId(),
            hostName = bridge.nativeHostName(),
            cpuArch = bridge.nativeCpuArch(),
            uptime = bridge.nativeUptime(),
            bootTime = bridge.nativeBootTime(),
        )
    }

    override fun memoryInfo(): MemoryInfo? {
        if (!ready()) return null
        return MemoryInfo(
            totalMemory = bridge.nativeTotalMemory(),
            freeMemory = bridge.nativeFreeMemory(),
            availableMemory = bridge.nativeAvailableMemory(),
            usedMemory = bridge.nativeUsedMemory(),
            totalSwap = bridge.nativeTotalSwap(),
            freeSwap = bridge.nativeFreeSwap(),
            usedSwap = bridge.nativeUsedSwap(),
        )
    }

    override fun cpuInfo(): CpuGlobalInfo? {
        if (!ready()) return null
        val count = bridge.nativeCpuCount()
        val names = bridge.nativeCpuNames() ?: emptyArray()
        val vendorIds = bridge.nativeCpuVendorIds() ?: emptyArray()
        val brands = bridge.nativeCpuBrands() ?: emptyArray()
        val frequencies = bridge.nativeCpuFrequencies() ?: LongArray(0)
        val usages = bridge.nativeCpuUsages() ?: FloatArray(0)
        val cpus =
            (0 until count).map { i ->
                CpuInfo(
                    name = names.getOrElse(i) { "" },
                    vendorId = vendorIds.getOrElse(i) { "" },
                    brand = brands.getOrElse(i) { "" },
                    frequency = frequencies.getOrElse(i) { 0L },
                    cpuUsage = usages.getOrElse(i) { 0f },
                )
            }
        val physicalCores = bridge.nativePhysicalCoreCount()
        return CpuGlobalInfo(
            globalCpuUsage = bridge.nativeGlobalCpuUsage(),
            physicalCoreCount = if (physicalCores > 0) physicalCores else null,
            cpus = cpus,
        )
    }

    override fun disks(): List<DiskInfo> {
        if (!ready()) return emptyList()
        val count = bridge.nativeDiskCount()
        if (count <= 0) return emptyList()
        val names = bridge.nativeDiskNames() ?: return emptyList()
        val fileSystems = bridge.nativeDiskFileSystems() ?: return emptyList()
        val mountPoints = bridge.nativeDiskMountPoints() ?: return emptyList()
        val totalSpaces = bridge.nativeDiskTotalSpaces() ?: return emptyList()
        val availableSpaces = bridge.nativeDiskAvailableSpaces() ?: return emptyList()
        val kinds = bridge.nativeDiskKinds() ?: return emptyList()
        val removable = bridge.nativeDiskRemovable() ?: return emptyList()
        val readOnly = bridge.nativeDiskReadOnly() ?: return emptyList()
        val volumeIds = bridge.nativeDiskVolumeIds() ?: return emptyList()
        val connections = bridge.nativeDiskConnections() ?: return emptyList()
        return (0 until count).map { i ->
            DiskInfo(
                name = names.getOrElse(i) { "" },
                fileSystem = fileSystems.getOrElse(i) { "" },
                mountPoint = mountPoints.getOrElse(i) { "" },
                totalSpace = totalSpaces.getOrElse(i) { 0L },
                availableSpace = availableSpaces.getOrElse(i) { 0L },
                kind = kinds.getOrElse(i) { "Unknown" },
                isRemovable = removable.getOrElse(i) { false },
                isReadOnly = readOnly.getOrElse(i) { false },
                volumeId = volumeIds.getOrElse(i) { "" }.ifEmpty { null },
                connection =
                    DiskConnection.entries.getOrElse(
                        connections.getOrElse(i) { 0 },
                    ) { DiskConnection.UNKNOWN },
            )
        }
    }

    override fun components(): List<ComponentInfo> {
        if (!ready()) return emptyList()
        val count = bridge.nativeComponentCount()
        if (count <= 0) return emptyList()
        val labels = bridge.nativeComponentLabels() ?: return emptyList()
        val temps = bridge.nativeComponentTemperatures() ?: return emptyList()
        val maxTemps = bridge.nativeComponentMaxTemperatures() ?: return emptyList()
        val critTemps = bridge.nativeComponentCriticalTemperatures() ?: return emptyList()
        return (0 until count).map { i ->
            val temp = temps.getOrElse(i) { Float.NaN }
            val max = maxTemps.getOrElse(i) { Float.NaN }
            val crit = critTemps.getOrElse(i) { Float.NaN }
            ComponentInfo(
                label = labels.getOrElse(i) { "" },
                temperature = if (temp.isNaN()) null else temp,
                max = if (max.isNaN()) null else max,
                critical = if (crit.isNaN()) null else crit,
            )
        }
    }

    override fun networks(): List<NetworkInterfaceInfo> {
        if (!ready()) return emptyList()
        val count = bridge.nativeNetworkCount()
        if (count <= 0) return emptyList()
        val names = bridge.nativeNetworkNames() ?: return emptyList()
        val rxBytes = bridge.nativeNetworkReceivedBytes() ?: return emptyList()
        val txBytes = bridge.nativeNetworkTransmittedBytes() ?: return emptyList()
        val rxPackets = bridge.nativeNetworkReceivedPackets() ?: return emptyList()
        val txPackets = bridge.nativeNetworkTransmittedPackets() ?: return emptyList()
        val rxErrors = bridge.nativeNetworkErrorsReceived() ?: return emptyList()
        val txErrors = bridge.nativeNetworkErrorsTransmitted() ?: return emptyList()
        val macs = bridge.nativeNetworkMacAddresses() ?: return emptyList()
        val mtus = bridge.nativeNetworkMtus() ?: return emptyList()
        return (0 until count).map { i ->
            NetworkInterfaceInfo(
                name = names.getOrElse(i) { "" },
                receivedBytes = rxBytes.getOrElse(i) { 0L },
                transmittedBytes = txBytes.getOrElse(i) { 0L },
                receivedPackets = rxPackets.getOrElse(i) { 0L },
                transmittedPackets = txPackets.getOrElse(i) { 0L },
                errorsOnReceived = rxErrors.getOrElse(i) { 0L },
                errorsOnTransmitted = txErrors.getOrElse(i) { 0L },
                macAddress = macs.getOrElse(i) { "" },
                mtu = mtus.getOrElse(i) { 0L },
            )
        }
    }

    override fun users(): List<UserInfo> {
        if (!ready()) return emptyList()
        val count = bridge.nativeUserCount()
        if (count <= 0) return emptyList()
        val names = bridge.nativeUserNames() ?: return emptyList()
        val ids = bridge.nativeUserIds() ?: return emptyList()
        val groupIds = bridge.nativeUserGroupIds() ?: return emptyList()
        val groups = bridge.nativeUserGroups() ?: return emptyList()
        return (0 until count).map { i ->
            UserInfo(
                name = names.getOrElse(i) { "" },
                id = ids.getOrElse(i) { "" },
                groupId = groupIds.getOrElse(i) { "" },
                groups = groups.getOrElse(i) { "" }.split(",").filter { it.isNotEmpty() },
            )
        }
    }

    override fun motherboard(): MotherboardInfo? {
        if (!ready()) return null
        return MotherboardInfo(
            name = bridge.nativeMotherboardName(),
            vendorName = bridge.nativeMotherboardVendor(),
            version = bridge.nativeMotherboardVersion(),
            serialNumber = bridge.nativeMotherboardSerial(),
            assetTag = bridge.nativeMotherboardAssetTag(),
        )
    }

    override fun product(): ProductInfo? {
        if (!ready()) return null
        return ProductInfo(
            name = bridge.nativeProductName(),
            family = bridge.nativeProductFamily(),
            serialNumber = bridge.nativeProductSerial(),
            sku = bridge.nativeProductSku(),
            uuid = bridge.nativeProductUuid(),
            version = bridge.nativeProductVersion(),
            vendorName = bridge.nativeProductVendor(),
        )
    }

    override fun processes(): List<ProcessInfo> {
        if (!ready()) return emptyList()
        val count = bridge.nativeProcessCount()
        if (count <= 0) return emptyList()
        val pids = bridge.nativeProcessPids() ?: return emptyList()
        val names = bridge.nativeProcessNames() ?: return emptyList()
        val exes = bridge.nativeProcessExes() ?: return emptyList()
        val memories = bridge.nativeProcessMemories() ?: return emptyList()
        val virtualMemories = bridge.nativeProcessVirtualMemories() ?: return emptyList()
        val cpuUsages = bridge.nativeProcessCpuUsages() ?: return emptyList()
        val statuses = bridge.nativeProcessStatuses() ?: return emptyList()
        val startTimes = bridge.nativeProcessStartTimes() ?: return emptyList()
        val runTimes = bridge.nativeProcessRunTimes() ?: return emptyList()
        val parentPids = bridge.nativeProcessParentPids() ?: return emptyList()
        val cmds = bridge.nativeProcessCmds() ?: return emptyList()
        val cwds = bridge.nativeProcessCwds() ?: return emptyList()
        val roots = bridge.nativeProcessRoots() ?: return emptyList()
        return (0 until count).map { i ->
            val ppid = parentPids.getOrElse(i) { -1L }
            ProcessInfo(
                pid = pids.getOrElse(i) { 0L },
                name = names.getOrElse(i) { "" },
                exe = exes.getOrElse(i) { "" }.ifEmpty { null },
                memory = memories.getOrElse(i) { 0L },
                virtualMemory = virtualMemories.getOrElse(i) { 0L },
                cpuUsage = cpuUsages.getOrElse(i) { 0f },
                status = statuses.getOrElse(i) { "Unknown" },
                startTime = startTimes.getOrElse(i) { 0L },
                runTime = runTimes.getOrElse(i) { 0L },
                parentPid = if (ppid >= 0) ppid else null,
                cmd = splitCommandLine(cmds.getOrNull(i)),
                cwd = cwds.getOrElse(i) { "" }.ifEmpty { null },
                root = roots.getOrElse(i) { "" }.ifEmpty { null },
            )
        }
    }

    override fun process(pid: Long): ProcessInfo? {
        if (!ready()) return null
        val longs = LongArray(PROCESS_LONG_COUNT)
        val strings = arrayOfNulls<String>(PROCESS_STRING_COUNT)
        if (!bridge.nativeProcessByPid(pid, longs, strings)) return null
        val ppid = longs[PROCESS_LONG_PARENT_PID]
        return ProcessInfo(
            pid = pid,
            name = strings[PROCESS_STRING_NAME] ?: "",
            exe = strings[PROCESS_STRING_EXE]?.ifEmpty { null },
            memory = longs[PROCESS_LONG_MEMORY],
            virtualMemory = longs[PROCESS_LONG_VIRTUAL_MEMORY],
            cpuUsage = 0f, // never sampled on Windows, as in processes()
            status = strings[PROCESS_STRING_STATUS] ?: "Unknown",
            startTime = longs[PROCESS_LONG_START_TIME],
            runTime = longs[PROCESS_LONG_RUN_TIME],
            parentPid = if (ppid >= 0) ppid else null,
            cmd = splitCommandLine(strings[PROCESS_STRING_CMD]),
            cwd = strings[PROCESS_STRING_CWD]?.ifEmpty { null },
            root = strings[PROCESS_STRING_ROOT]?.ifEmpty { null },
        )
    }

    override fun renderTier(): RenderTier {
        if (!ready()) return RenderTier.UNKNOWN
        return RenderTier.entries.getOrElse(bridge.nativeRenderTier()) { RenderTier.UNKNOWN }
    }

    override fun idleTime(): Long {
        if (!ready()) return -1L
        return bridge.nativeIdleTimeSeconds()
    }

    override fun batteryInfo(): BatteryInfo? {
        if (!ready()) return null
        if (!bridge.nativeBatteryPresent()) return null
        val currentCapacity = bridge.nativeBatteryCurrentCapacity()
        val maxCapacity = bridge.nativeBatteryMaxCapacity()
        val designCapacity = bridge.nativeBatteryDesignCapacity()
        val isCharging = bridge.nativeBatteryIsCharging()
        val fullyCharged = bridge.nativeBatteryFullyCharged()
        val isPluggedIn = bridge.nativeBatteryExternalConnected()
        val timeRemaining = bridge.nativeBatteryTimeRemaining()
        val temperature = bridge.nativeBatteryTemperature()
        val state =
            when {
                fullyCharged -> BatteryState.Full
                isCharging -> BatteryState.Charging
                !isPluggedIn -> BatteryState.Discharging
                else -> BatteryState.Unknown
            }
        val stateOfCharge =
            if (maxCapacity > 0) {
                (currentCapacity.toFloat() / maxCapacity).coerceIn(0f, 1f)
            } else {
                0f
            }
        val health =
            if (designCapacity > 0) {
                (maxCapacity.toFloat() / designCapacity).coerceIn(0f, 1f)
            } else {
                0f
            }
        return BatteryInfo(
            stateOfCharge = stateOfCharge,
            state = state,
            isPluggedIn = isPluggedIn,
            currentCapacity = currentCapacity,
            maxCapacity = maxCapacity,
            designCapacity = designCapacity,
            cycleCount = bridge.nativeBatteryCycleCount(),
            voltage = bridge.nativeBatteryVoltage(),
            amperage = bridge.nativeBatteryAmperage(),
            temperature = if (temperature.isNaN()) null else temperature,
            health = health,
            timeToFull = if (state == BatteryState.Charging && timeRemaining >= 0) timeRemaining else null,
            timeToEmpty = if (state == BatteryState.Discharging && timeRemaining >= 0) timeRemaining else null,
            manufacturer = bridge.nativeBatteryManufacturer(),
            modelName = bridge.nativeBatteryModelName(),
            serialNumber = bridge.nativeBatterySerialNumber(),
        )
    }

    @Suppress("CyclomaticComplexMethod")
    override fun gpus(): List<GpuInfo> {
        if (!ready()) return emptyList()
        val count = bridge.nativeGpuCount()
        if (count <= 0) return emptyList()
        val names = bridge.nativeGpuNames() ?: return emptyList()
        val vendorIds = bridge.nativeGpuVendorIds() ?: return emptyList()
        val deviceIds = bridge.nativeGpuDeviceIds() ?: return emptyList()
        val dedicatedVideo = bridge.nativeGpuDedicatedVideoMemories() ?: return emptyList()
        val dedicatedSystem = bridge.nativeGpuDedicatedSystemMemories() ?: return emptyList()
        val sharedSystem = bridge.nativeGpuSharedSystemMemories() ?: return emptyList()
        val driverVersions = bridge.nativeGpuDriverVersions() ?: return emptyList()
        val temperatures = bridge.nativeGpuTemperatures()
        val usages = bridge.nativeGpuUsages()
        val memoryUsed = bridge.nativeGpuMemoryUsed()
        val coreClocks = bridge.nativeGpuCoreClocks()
        val memoryClocks = bridge.nativeGpuMemoryClocks()
        val fanSpeeds = bridge.nativeGpuFanSpeeds()
        val powerDraws = bridge.nativeGpuPowerDraws()
        return (0 until count).map { i ->
            val temp = temperatures?.getOrElse(i) { Float.NaN } ?: Float.NaN
            val usage = usages?.getOrElse(i) { Float.NaN } ?: Float.NaN
            val memUsed = memoryUsed?.getOrElse(i) { -1L } ?: -1L
            val coreClock = coreClocks?.getOrElse(i) { -1 } ?: -1
            val memClock = memoryClocks?.getOrElse(i) { -1 } ?: -1
            val fan = fanSpeeds?.getOrElse(i) { Float.NaN } ?: Float.NaN
            val power = powerDraws?.getOrElse(i) { Float.NaN } ?: Float.NaN
            GpuInfo(
                name = names.getOrElse(i) { "" },
                vendorId = vendorIds.getOrElse(i) { 0L },
                deviceId = deviceIds.getOrElse(i) { 0L },
                dedicatedVideoMemory = dedicatedVideo.getOrElse(i) { 0L },
                dedicatedSystemMemory = dedicatedSystem.getOrElse(i) { 0L },
                sharedSystemMemory = sharedSystem.getOrElse(i) { 0L },
                driverVersion = driverVersions.getOrElse(i) { "" }.ifEmpty { null },
                temperature = if (temp.isNaN()) null else temp,
                gpuUsage = if (usage.isNaN()) null else usage,
                memoryUsed = if (memUsed < 0) null else memUsed,
                coreClockMhz = if (coreClock < 0) null else coreClock,
                memoryClockMhz = if (memClock < 0) null else memClock,
                fanSpeedPercent = if (fan.isNaN()) null else fan,
                powerDrawWatts = if (power.isNaN()) null else power,
            )
        }
    }

    override fun connectivityInfo(): ConnectivityInfo? {
        if (!ready()) return null
        val (available, metered, level) = bridge.nativeQueryConnectivity()
        return connectivityInfoOf(available != 0, metered, level)
    }

    override fun connectivityChanges(): Flow<ConnectivityInfo> =
        if (ready()) connectivityMonitor.changes() else emptyFlow()

    val connectivityMonitor =
        ConnectivityMonitor(
            start = bridge::nativeStartConnectivityMonitor,
            stop = bridge::nativeStopConnectivityMonitor,
            fallback = ::connectivityInfo,
        )

    override fun powerState(): PowerState? {
        if (!ready()) return null
        return powerMonitor.current() ?: powerStateOf(bridge.nativeQueryPower())
    }

    override fun powerStateChanges(): Flow<PowerState> = if (ready()) powerMonitor.stateChanges() else emptyFlow()

    override fun powerEvents(): Flow<PowerEvent> = if (ready()) powerMonitor.eventChanges() else emptyFlow()

    override fun beforeSuspend(handler: () -> Unit): AutoCloseable =
        if (ready()) powerMonitor.onBeforeSuspend(handler) else AutoCloseable { }

    // The end of the session belongs to window-runtime's session-end path (onCloseRequest): a
    // second answerer would break its veto (#751), so shutdown handlers are never called here.
    override fun beforeShutdown(handler: () -> Unit): AutoCloseable =
        if (ready()) powerMonitor.onBeforeShutdown(handler) else AutoCloseable { }

    val powerMonitor =
        PowerMonitor(
            native =
                object : PowerNative {
                    override fun start(generation: Long): Boolean = bridge.nativeStartPowerMonitor(generation)

                    override fun stop() = bridge.nativeStopPowerMonitor()

                    // Nothing to hold: the suspend callback's own duration is the delay.
                    override fun setInhibitors(
                        suspend: Boolean,
                        shutdown: Boolean,
                    ) = Unit
                },
            fallback = { powerStateOf(bridge.nativeQueryPower()) },
        )

    override fun diskChanges(): Flow<List<DiskInfo>> = if (ready()) diskMonitor.changes() else emptyFlow()

    val diskMonitor =
        DiskMonitor(
            start = bridge::nativeStartDiskMonitor,
            stop = bridge::nativeStopDiskMonitor,
            scan = ::disks,
        )

    override fun ejectRequests(handler: (DiskInfo) -> Boolean): AutoCloseable =
        if (ready()) ejectArbiter.register(handler) else AutoCloseable { }

    private val ejectArbiter =
        EjectArbiter(
            start = bridge::nativeStartEjectApproval,
            stop = bridge::nativeStopEjectApproval,
        )

    // The volume is still mounted while the PnP manager waits for the answer.
    fun onEjectRequest(mountPoint: String): Boolean {
        val disk =
            synchronized(diskScanLock) { disks() }.firstOrNull { it.mountPoint == mountPoint }
                ?: DiskInfo(
                    name = mountPoint,
                    fileSystem = "",
                    mountPoint = mountPoint,
                    totalSpace = 0,
                    availableSpace = 0,
                    kind = "Unknown",
                    isRemovable = false,
                    isReadOnly = false,
                )
        return ejectArbiter.decide(disk)
    }
}
