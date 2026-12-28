package de.buendel.app

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.system.Os
import android.util.Log
import de.buendel.core.Platform
import de.buendel.core.Power
import java.io.File
import java.io.IOException
import java.io.InputStream

/** Verbindet den Kern mit dem echten Handy. */
class AndroidPlatform(private val context: Context) : Platform {
    private val activity = context.getSystemService(ActivityManager::class.java)
    private val battery = context.getSystemService(BatteryManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)

    private val wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "buendel:rechnen").apply { setReferenceCounted(false) }

    @Suppress("DEPRECATION")
    private val wifiLocks = listOf(WifiManager.WIFI_MODE_FULL_HIGH_PERF, WifiManager.WIFI_MODE_FULL_LOW_LATENCY.takeIf { Build.VERSION.SDK_INT >= 29 })
        .filterNotNull().map { mode -> wifi.createWifiLock(mode, "buendel:$mode").apply { setReferenceCounted(false) } }

    override val defaultName: String =
        Settings.Global.getString(context.contentResolver, "device_name")?.takeIf { it.isNotBlank() } ?: Build.MODEL

    override val chip: String = run {
        val soc = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else Build.HARDWARE
        CHIPS.entries.firstOrNull { soc.startsWith(it.key, ignoreCase = true) }?.value ?: soc
    }

    /** Kerne, die mindestens 70 Prozent des schnellsten Kerns schaffen. */
    override val threads: Int = run {
        val speeds = (0 until Runtime.getRuntime().availableProcessors()).mapNotNull { core ->
            runCatching { File("/sys/devices/system/cpu/cpu$core/cpufreq/cpuinfo_max_freq").readText().trim().toLong() }.getOrNull()
        }
        val fast = speeds.count { it >= speeds.max() * 0.7 }
        if (speeds.isEmpty()) 4 else fast.coerceIn(2, 6)
    }

    override val dataDir: File = context.filesDir

    /** Android löscht mit der App auch ihre Dateien. Dieser Ordner gehört niemandem und bleibt. */
    override fun sharedModels(): File? =
        if (Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()) File(Environment.getExternalStorageDirectory(), "Buendel") else null
    override val libDir = File(context.applicationInfo.nativeLibraryDir)

    // Android startet nur Programme aus dem Bibliotheksordner der App, deshalb die Namen.
    override val serverBinary = File(libDir, "libllama-server.so")
    override val rpcBinary = File(libDir, "libbuendel-rpc.so")

    /**
     * Das Bildprogramm ist für Prozessoren mit schneller Matrixrechnung (i8mm) gebaut, die es seit etwa 2022 gibt. Ohne sie
     * würde es abstürzen. Und mit weniger als 12 GB Arbeitsspeicher, von denen Android gut 11 meldet, würde Android es beenden.
     */
    override val paintBinary: File? by lazy {
        val cores = runCatching { File("/proc/cpuinfo").readLines().filter { it.startsWith("Features") } }.getOrDefault(emptyList())
        val fast = cores.isNotEmpty() && cores.all { core -> core.substringAfter(':').trim().split(' ').containsAll(listOf("i8mm", "asimddp", "asimdhp")) }
        File(libDir, "libbuendel-bild.so").takeIf { fast && ramTotal() >= 10_000_000_000 && it.exists() }
    }

    private fun memory() = ActivityManager.MemoryInfo().also(activity::getMemoryInfo)
    override fun ramTotal(): Long = memory().totalMem
    override fun ramFree(): Long = memory().availMem

    override val updates = AppUpdates(context)

    override fun power() = Power(
        battery = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100),
        charging = battery.isCharging,
        thermal = if (Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else 0,
    )

    override fun asset(path: String): InputStream? = try {
        context.assets.open("www/$path")
    } catch (_: IOException) {
        null
    }

    @SuppressLint("WakelockTimeout")
    override fun busy(active: Boolean) {
        if (active) {
            wakeLock.acquire()
            wifiLocks.forEach { it.acquire() }
        } else {
            wakeLock.release()
            wifiLocks.forEach { it.release() }
        }
    }

    override fun log(message: String) {
        Log.i("Buendel", message)
    }

    /** Beendet Rechenprozesse, die ein Absturz der App übrig gelassen hat. Sie würden sonst Gigabytes belegen. */
    fun killStrays() {
        File("/proc").list()?.mapNotNull { it.toIntOrNull() }?.filter { it != Process.myPid() }?.forEach { pid ->
            runCatching {
                if (Os.stat("/proc/$pid").st_uid == Process.myUid() && File("/proc/$pid/cmdline").readText().startsWith(libDir.path)) {
                    Process.killProcess(pid)
                }
            }
        }
    }

    private companion object {
        val CHIPS = mapOf(
            "MT6991" to "Dimensity 9400", "MT6989" to "Dimensity 9300", "MT6985" to "Dimensity 9200", "MT6983" to "Dimensity 9000",
            "SM8850" to "Snapdragon 8 Elite Gen 5", "SM8750" to "Snapdragon 8 Elite", "SM8650" to "Snapdragon 8 Gen 3",
            "SM8550" to "Snapdragon 8 Gen 2", "SM8475" to "Snapdragon 8+ Gen 1", "SM8450" to "Snapdragon 8 Gen 1",
        )
    }
}
