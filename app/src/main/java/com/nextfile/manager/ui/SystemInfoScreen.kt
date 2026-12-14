package com.nextfile.manager.ui

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.nextfile.manager.R
import com.nextfile.manager.util.Formats
import com.nextfile.manager.util.StorageUtils
import kotlinx.coroutines.delay
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

/** One label/value pair. [textRes] wins over [text] when non-zero. */
private data class InfoRow(val labelRes: Int, val text: String = "", val textRes: Int = 0)

private data class InfoSection(val titleRes: Int, val rows: List<InfoRow>)

/**
 * Read-only system dashboard.
 *
 * Everything here comes from public Android APIs (`Build`, `ActivityManager`,
 * `StatFs`, the sticky `ACTION_BATTERY_CHANGED` broadcast) plus `/proc` for the
 * CPU model — no root, no shell, no new permission. Values that can change while
 * the page is open (memory, battery, free storage) are refreshed every 2 s
 * instead of being frozen at first composition.
 */
@Composable
fun SystemInfoScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val sections = remember(tick) { collectSections(context) }

    LaunchedEffect(Unit) {
        while (true) {
            delay(2000)
            tick++
        }
    }

    val allText = remember(sections) {
        sections.joinToString("\n\n") { section ->
            val title = context.getString(section.titleRes)
            val body = section.rows.joinToString("\n") { row ->
                val label = context.getString(row.labelRes)
                val value = when {
                    row.textRes != 0 -> context.getString(row.textRes)
                    else -> row.text
                }
                "$label: $value"
            }
            "$title\n$body"
        }
    }

    Column(modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 4.dp, top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // The page title already sits in the app bar; this row only carries
            // the copy action, so nothing is duplicated.
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { copyToClipboard(context, allText) }) {
                Icon(
                    Icons.Outlined.ContentCopy,
                    contentDescription = stringResource(R.string.sys_copy),
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }

        LazyColumn(Modifier.fillMaxSize()) {
            sections.forEach { section ->
                item(key = "h${section.titleRes}") {
                    Text(
                        stringResource(section.titleRes),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 16.dp, top = 18.dp, bottom = 6.dp),
                    )
                }
                itemsIndexed(section.rows) { index, row ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Text(
                            stringResource(row.labelRes),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.size(12.dp))
                        Text(
                            if (row.textRes != 0) stringResource(row.textRes) else row.text,
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.End,
                            modifier = Modifier.weight(1.2f),
                        )
                    }
                }
                item(key = "d${section.titleRes}") {
                    HorizontalDivider(
                        color = paneHairline(),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

private fun copyToClipboard(context: Context, text: String) {
    try {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("system info", text))
        android.widget.Toast.makeText(context, R.string.sys_copied, android.widget.Toast.LENGTH_SHORT)
            .show()
    } catch (_: Throwable) {
    }
}

private fun collectSections(context: Context): List<InfoSection> {
    val na = context.getString(R.string.sys_na)
    fun orNa(v: String?): String = v?.takeIf { it.isNotBlank() } ?: na

    val sections = ArrayList<InfoSection>()

    // ---- Device ----
    sections.add(
        InfoSection(
            R.string.sys_device,
            listOf(
                InfoRow(R.string.sys_brand, orNa(Build.MANUFACTURER.replaceFirstChar { it.uppercase() })),
                InfoRow(R.string.sys_model, orNa(Build.MODEL)),
                InfoRow(R.string.sys_device_code, "${Build.DEVICE} / ${Build.PRODUCT}"),
                InfoRow(R.string.sys_hardware, orNa(Build.HARDWARE)),
            ),
        )
    )

    // ---- System ----
    val uptimeMs = SystemClock.elapsedRealtime()
    val uptime = run {
        val totalMin = uptimeMs / 60000
        val days = totalMin / (60 * 24)
        val hours = (totalMin % (60 * 24)) / 60
        val mins = totalMin % 60
        buildString {
            if (days > 0) append("${days}d ")
            append(String.format(Locale.US, "%dh %02dm", hours, mins))
        }
    }
    sections.add(
        InfoSection(
            R.string.sys_system,
            listOf(
                InfoRow(
                    R.string.sys_android,
                    // CODENAME is "REL" on every stable build — printing it only
                    // made the row look broken.
                    Build.VERSION.RELEASE + Build.VERSION.CODENAME
                        .takeIf { it != "REL" && it.isNotBlank() }
                        ?.let { " ($it)" }.orEmpty(),
                ),
                InfoRow(R.string.sys_sdk, "${Build.VERSION.SDK_INT} / target ${context.applicationInfo.targetSdkVersion}"),
                InfoRow(R.string.sys_patch, orNa(Build.VERSION.SECURITY_PATCH)),
                InfoRow(R.string.sys_build, orNa(Build.DISPLAY)),
                InfoRow(R.string.sys_kernel, orNa(System.getProperty("os.version"))),
                InfoRow(R.string.sys_uptime, uptime),
            ),
        )
    )

    // ---- CPU ----
    val cpuModel = socModel()
    val maxFreq = readMaxCpuFreqKhz()
    sections.add(
        InfoSection(
            R.string.sys_cpu,
            listOf(
                InfoRow(R.string.sys_cpu_model, orNa(cpuModel)),
                // Only the primary ABI is shown: listing arm64 + arm + thumb makes
                // the row wrap into three lines and reads like three CPUs.
                InfoRow(R.string.sys_cpu_arch, Build.SUPPORTED_ABIS.firstOrNull() ?: na),
                InfoRow(R.string.sys_cpu_cores, Runtime.getRuntime().availableProcessors().toString()),
                InfoRow(
                    R.string.sys_cpu_freq,
                    if (maxFreq > 0) String.format(Locale.US, "%.2f GHz", maxFreq / 1_000_000f) else na,
                ),
            ),
        )
    )

    // ---- Memory ----
    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
    sections.add(
        InfoSection(
            R.string.sys_memory,
            listOf(
                InfoRow(R.string.sys_ram_total, Formats.size(mi.totalMem)),
                InfoRow(R.string.sys_ram_used, Formats.size(mi.totalMem - mi.availMem)),
                InfoRow(R.string.sys_ram_avail, Formats.size(mi.availMem)),
            ),
        )
    )

    // ---- Storage ----
    // /data and the emulated "internal storage" are the same filesystem on most
    // phones, so printing both looked like two identical volumes. Only volumes
    // with a different total (SD card, USB OTG) get their own row.
    val storageRows = ArrayList<InfoRow>()
    val dataDir = Environment.getDataDirectory()
    val dataTotal = totalOf(dataDir)
    storageRows.add(
        InfoRow(
            R.string.sys_storage_internal,
            "${Formats.size(freeOf(dataDir))} / ${Formats.size(dataTotal)}",
        )
    )
    StorageUtils.getRoots()
        .filter { totalOf(it) != dataTotal }
        .forEach { root ->
            storageRows.add(
                InfoRow(
                    R.string.sys_storage_volume,
                    "${StorageUtils.name(root, context)}: ${Formats.size(StorageUtils.freeSpace(root))} / " +
                        Formats.size(StorageUtils.totalSpace(root)),
                )
            )
        }
    sections.add(InfoSection(R.string.sys_storage, storageRows))

    // ---- Battery ----
    val batteryRows = ArrayList<InfoRow>()
    try {
        val status = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (status != null) {
            val level = status.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = status.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val percent = if (level >= 0 && scale > 0) level * 100 / scale else -1
            batteryRows.add(
                InfoRow(R.string.sys_battery_level, if (percent >= 0) "$percent%" else na)
            )
            batteryRows.add(
                InfoRow(
                    R.string.sys_battery_status,
                    textRes = when (status.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
                        BatteryManager.BATTERY_STATUS_CHARGING -> R.string.battery_charging
                        BatteryManager.BATTERY_STATUS_FULL -> R.string.battery_full
                        BatteryManager.BATTERY_STATUS_DISCHARGING -> R.string.battery_discharging
                        BatteryManager.BATTERY_STATUS_NOT_CHARGING -> R.string.battery_not_charging
                        else -> 0
                    },
                    text = na,
                )
            )
            val temp = status.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            batteryRows.add(
                InfoRow(
                    R.string.sys_battery_temp,
                    if (temp != Int.MIN_VALUE) String.format(Locale.US, "%.1f °C", temp / 10f) else na,
                )
            )
            batteryRows.add(
                InfoRow(
                    R.string.sys_battery_health,
                    textRes = when (status.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)) {
                        BatteryManager.BATTERY_HEALTH_GOOD -> R.string.battery_health_good
                        BatteryManager.BATTERY_HEALTH_OVERHEAT -> R.string.battery_health_overheat
                        BatteryManager.BATTERY_HEALTH_DEAD -> R.string.battery_health_dead
                        BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> R.string.battery_health_overvoltage
                        BatteryManager.BATTERY_HEALTH_COLD -> R.string.battery_health_cold
                        else -> 0
                    },
                    text = na,
                )
            )
            batteryRows.add(
                InfoRow(
                    R.string.sys_battery_tech,
                    orNa(status.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY)),
                )
            )
        }
    } catch (_: Throwable) {
    }
    if (batteryRows.isEmpty()) batteryRows.add(InfoRow(R.string.sys_battery_level, na))
    sections.add(InfoSection(R.string.sys_battery, batteryRows))

    // ---- Display ----
    val dm = context.resources.displayMetrics
    val refresh = run {
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) context.display else null
        display?.refreshRate?.takeIf { it > 0 }?.let {
            // 60.000004 Hz and 120.0 Hz both exist; nobody needs the decimals.
            String.format(Locale.US, "%.0f Hz", it)
        } ?: na
    }
    sections.add(
        InfoSection(
            R.string.sys_display,
            listOf(
                InfoRow(R.string.sys_screen_size, "${dm.widthPixels} × ${dm.heightPixels} px"),
                InfoRow(R.string.sys_screen_density, "${dm.densityDpi} dpi (${String.format(Locale.US, "%.2f", dm.density)}×)"),
                InfoRow(R.string.sys_screen_refresh, refresh),
            ),
        )
    )

    // ---- Network ----
    val netType = activeNetworkLabel(context)
    sections.add(
        InfoSection(
            R.string.sys_network,
            listOf(
                InfoRow(R.string.sys_net_type, netType),
                InfoRow(R.string.sys_net_ip, lastIpv4()),
            ),
        )
    )

    return sections
}

private fun totalOf(dir: File): Long = try {
    val stat = StatFs(dir.absolutePath)
    stat.blockCountLong * stat.blockSizeLong
} catch (_: Throwable) {
    0L
}

private fun freeOf(dir: File): Long = try {
    val stat = StatFs(dir.absolutePath)
    stat.availableBlocksLong * stat.blockSizeLong
} catch (_: Throwable) {
    0L
}

/**
 * Chip name.
 *
 * Modern kernels hide the model from `/proc/cpuinfo`, which is why the row said
 * "不可用" on Android 12+. `Build.SOC_MODEL` / `SOC_MANUFACTURER` (API 31+) is
 * the public source; the file is only a fallback for older devices.
 */
private fun socModel(): String? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val model = Build.SOC_MODEL?.trim().orEmpty()
        val maker = Build.SOC_MANUFACTURER?.trim().orEmpty()
        if (model.isNotEmpty() && !model.equals("unknown", true)) {
            val pretty = if (maker.isEmpty() || model.startsWith(maker, ignoreCase = true)) {
                model
            } else {
                "$maker $model"
            }
            return pretty
        }
    }
    readProcCpuModel()?.let { return it }
    return Build.HARDWARE?.takeIf { it.isNotBlank() && !it.equals("unknown", true) }
}

private fun readProcCpuModel(): String? = try {
    File("/proc/cpuinfo").useLines { lines ->
        lines.mapNotNull { line ->
            val key = line.substringBefore(':', "").trim()
            if (key in setOf("Hardware", "model name", "Processor", "CPU model")) {
                line.substringAfter(':', "").trim().takeIf { it.isNotEmpty() }
            } else {
                null
            }
        }.firstOrNull()
    }
} catch (_: Throwable) {
    null
}

/**
 * Highest clock across all cores.
 *
 * Reading cpu0 only reports the little cluster (1.8 GHz on a 2.4 GHz SoC), so
 * every core is scanned and the maximum wins. Values come from sysfs, in kHz.
 */
private fun readMaxCpuFreqKhz(): Long {
    var max = 0L
    val cores = Runtime.getRuntime().availableProcessors().coerceIn(1, 32)
    for (cpu in 0 until cores) {
        for (file in listOf("cpuinfo_max_freq", "scaling_max_freq")) {
            val v = runCatching {
                File("/sys/devices/system/cpu/cpu$cpu/cpufreq/$file").readText().trim().toLongOrNull()
            }.getOrNull() ?: 0L
            if (v > max) max = v
        }
    }
    return max
}

private fun activeNetworkLabel(context: Context): String {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
        as android.net.ConnectivityManager
    val network = cm.activeNetwork ?: return context.getString(R.string.sys_net_none)
    val caps = cm.getNetworkCapabilities(network) ?: return context.getString(R.string.sys_na)
    return when {
        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ->
            context.getString(R.string.sys_net_wifi)
        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) ->
            context.getString(R.string.sys_net_cellular)
        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) ->
            context.getString(R.string.sys_net_ethernet)
        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) ->
            context.getString(R.string.sys_net_vpn)
        else -> context.getString(R.string.sys_net_other)
    }
}

/**
 * LAN IPv4.
 *
 * Iteration order of [NetworkInterface] is arbitrary, so a VPN/tethering
 * interface could win over Wi-Fi and show an address that is useless for
 * LocalSend. Physical LAN interfaces are preferred by name.
 */
private fun lastIpv4(): String = try {
    val candidates = NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }
    val preferred = candidates.firstOrNull { n ->
        val name = n.name.lowercase()
        name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("ap")
    }
    fun ipOf(n: NetworkInterface): String? = n.inetAddresses.toList()
        .filterIsInstance<Inet4Address>()
        .firstOrNull { it.isSiteLocalAddress }
        ?.hostAddress

    (preferred?.let { ipOf(it) })
        ?: candidates.firstNotNullOfOrNull { ipOf(it) }
        ?: "—"
} catch (_: Throwable) {
    "—"
}
