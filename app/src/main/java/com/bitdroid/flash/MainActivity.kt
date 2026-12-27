package com.bitdroid.flash

import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Flasher.init(applicationContext)
        setContent { BitFlashTheme { App() } }
    }
}

@Composable
fun BitFlashTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 && dark -> dynamicDarkColorScheme(ctx)
        Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

private val CardShape = RoundedCornerShape(32.dp)

@Composable
fun App() {
    val f = Flasher
    val found = f.found
    val inFastboot = found?.mode == Mode.FASTBOOT
    val inAdb = found?.mode == Mode.ADB
    val dev = f.device
    val isFrankel = dev != null

    var pickTarget by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val tgt = pickTarget
        if (uri != null && tgt != null) {
            val pf = f.describe(uri)
            when (tgt) {
                "rom" -> f.rom = pf
                "gapps" -> f.gapps = pf
                "stock" -> { f.stock = pf; f.checkStock() }
                else -> f.parts.firstOrNull { it.name == tgt }?.file = pf
            }
        }
        pickTarget = null
    }
    fun pick(tgt: String) { pickTarget = tgt; picker.launch(arrayOf("*/*")) }

    var confirmFlash by remember { mutableStateOf(false) }
    var confirmUnlock by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        bottomBar = { if (f.busy) BusyBar() }
    ) { pad ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(pad),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item { Header() }
            item { ConnectionCard() }

            item {
                val unlocked = f.info["unlocked"]
                Card(shape = CardShape, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
                    Column(Modifier.padding(20.dp)) {
                        Text("Unlock bootloader", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            when (unlocked) {
                                "yes" -> "Unlocked ✓ You're good, skip to step 1."
                                "no" -> "Locked. Needed once before flashing anything. Wipes the Pixel."
                                else -> "Plug the Pixel in fastboot to check."
                            },
                            style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp, bottom = 10.dp)
                        )
                        if (unlocked != "yes") {
                            Hint("First, on the Pixel in Android: Settings → System → Developer options → turn on OEM unlocking.")
                            PillButton("Unlock bootloader", enabled = inFastboot && isFrankel && unlocked == "no" && !f.busy) { confirmUnlock = true }
                        }
                    }
                }
            }

            item {
                StepCard(1, "Flash partitions", "${dev?.name ?: "Fastboot"} · current slot only", enabled = inFastboot && isFrankel) {
                    f.parts.filter { dev == null || it.name in dev.partitions }.forEach { row ->
                        FileRow(row.name, row.file, onPick = { pick(row.name) }, onClear = { row.file = null }, enabled = !f.busy)
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Only these partitions can ever be flashed. Bootloader, radio and firmware are locked out.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(10.dp))
                    PillButton(
                        "Flash to slot ${f.info["current-slot"]?.ifBlank { "?" } ?: "?"}",
                        enabled = inFastboot && isFrankel && !f.busy && f.parts.any { it.file != null }
                    ) { confirmFlash = true }
                }
            }

            item {
                StepCard(2, "Reboot to recovery", "From fastboot", enabled = inFastboot) {
                    PillButton("Reboot to recovery", enabled = inFastboot && !f.busy) { f.rebootFastboot("recovery") }
                }
            }

            item {
                StepCard(3, "Format data", "Tap this on the Pixel", enabled = true) {
                    Hint("On the Pixel: Factory reset → Format data / factory reset → Format data. Then go back to the main menu.")
                }
            }

            item {
                StepCard(4, "Install ROM", "ADB sideload", enabled = inAdb) {
                    FileRow("ROM zip", f.rom, onPick = { pick("rom") }, onClear = { f.rom = null }, enabled = !f.busy)
                    Hint("On the Pixel: Apply update → Apply from ADB. bitFlash checks the zip is for this exact Pixel and ${dev?.minAndroid ?: "Android 17"}+ before installing.")
                    Spacer(Modifier.height(10.dp))
                    PillButton("Send ROM", enabled = inAdb && f.rom != null && !f.busy) { f.sideload(f.rom, "rom") }
                }
            }

            item {
                StepCard(5, "GApps", "Optional", enabled = inAdb) {
                    Hint("First on the Pixel: Advanced → Reboot to recovery (so GApps land on the new slot). Then Apply update → Apply from ADB. If it says 'Signature verification failed', tap Yes.")
                    FileRow("GApps zip", f.gapps, onPick = { pick("gapps") }, onClear = { f.gapps = null }, enabled = !f.busy)
                    Spacer(Modifier.height(10.dp))
                    PillButton("Send GApps", enabled = inAdb && f.gapps != null && !f.busy) { f.sideload(f.gapps, "gapps") }
                }
            }

            item {
                StepCard(6, "Reboot", "Into bitDroid", enabled = found != null) {
                    PillButton("Reboot Pixel", enabled = found != null && !f.busy) {
                        if (inFastboot) f.rebootFastboot("system") else f.rebootFromRecovery()
                    }
                    Hint("Or tap 'Reboot system now' on the Pixel.")
                }
            }

            item {
                BackToStock(
                    inFastboot = inFastboot, inAdb = inAdb, supported = isFrankel,
                    onPick = { pick("stock") }
                )
            }
            item { LogCard() }
            item { DangerZone(enabled = inFastboot && isFrankel && !f.busy) }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }

    f.error?.let { msg ->
        AlertDialog(
            onDismissRequest = { f.error = null },
            title = { Text("Stopped") },
            text = { Text(msg) },
            confirmButton = { Button(onClick = { f.error = null }) { Text("OK") } }
        )
    }

    if (confirmUnlock) {
        AlertDialog(
            onDismissRequest = { confirmUnlock = false },
            title = { Text("Unlock the bootloader?") },
            text = {
                Text("This ERASES EVERYTHING on the Pixel (apps, photos, files). It can't be undone.\n\n" +
                    "Next, the Pixel shows a warning: use Volume keys to pick \"Unlock the bootloader\", then press Power.")
            },
            confirmButton = {
                Button(onClick = { confirmUnlock = false; f.unlockBootloader() },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) { Text("Erase & unlock") }
            },
            dismissButton = { TextButton(onClick = { confirmUnlock = false }) { Text("Cancel") } }
        )
    }

    if (confirmFlash) {
        val chosen = f.parts.filter { it.file != null }
        AlertDialog(
            onDismissRequest = { confirmFlash = false },
            title = { Text("Flash ${chosen.size} image${if (chosen.size == 1) "" else "s"}?") },
            text = {
                Column {
                    chosen.forEach { Text("${it.name}_${f.info["current-slot"] ?: ""}  ←  ${it.file?.name}", fontFamily = FontFamily.Monospace, fontSize = 13.sp) }
                    Spacer(Modifier.height(8.dp))
                    Text("Every file is checked before anything is written.")
                }
            },
            confirmButton = { Button(onClick = { confirmFlash = false; f.flashSelected() }) { Text("Flash") } },
            dismissButton = { TextButton(onClick = { confirmFlash = false }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun Header() {
    Column(Modifier.padding(top = 24.dp, bottom = 8.dp, start = 8.dp)) {
        Text("bitFlash", style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
        Text("Flash a Pixel 10, 10 Pro, 10 Pro XL, 7 Pro or 6a from this phone. No PC.", color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ConnectionCard() {
    val f = Flasher
    val found = f.found
    val (title, sub, color) = when {
        f.waitingPermission -> Triple("Allow USB access", "Tap OK on the prompt on this phone", MaterialTheme.colorScheme.tertiaryContainer)
        found == null -> Triple("No Pixel connected", "USB-C to USB-C cable. Hold Power + Vol Down on the Pixel for fastboot.", MaterialTheme.colorScheme.surfaceContainerHigh)
        found.mode == Mode.FASTBOOT && f.info["product"] != null && f.device == null ->
            Triple("Unsupported phone", "product=${f.info["product"]} — bitFlash won't write to it", MaterialTheme.colorScheme.errorContainer)
        found.mode == Mode.FASTBOOT -> Triple("Fastboot", "${f.device?.name ?: "Pixel"} connected", MaterialTheme.colorScheme.primaryContainer)
        else -> Triple("Recovery / ADB", "Ready for sideload when the Pixel is on 'Apply from ADB'", MaterialTheme.colorScheme.secondaryContainer)
    }
    Card(shape = CardShape, colors = CardDefaults.cardColors(containerColor = color)) {
        Column(Modifier.padding(20.dp).animateContentSize()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(12.dp).background(if (found != null) Color(0xFF34C759) else Color.Gray, CircleShape))
                Spacer(Modifier.width(10.dp))
                Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            }
            Text(sub, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp))
            if (f.info.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                f.info.forEach { (k, v) ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                        Text(k, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        Text(v.ifBlank { "—" }, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                }
            }
            if (found?.mode == Mode.FASTBOOT) {
                TextButton(onClick = { f.readInfo() }, enabled = !f.busy) { Text("Refresh") }
            }
        }
    }
}

@Composable
private fun StepCard(n: Int, title: String, sub: String, enabled: Boolean, content: @Composable ColumnScope.() -> Unit) {
    Card(shape = CardShape, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(34.dp).background(
                        if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                        RoundedCornerShape(12.dp)
                    ),
                    contentAlignment = Alignment.Center
                ) {
                    Text("$n", color = if (enabled) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(12.dp))
            content()
        }
    }
}

@Composable
private fun FileRow(label: String, file: PickedFile?, onPick: () -> Unit, onClear: () -> Unit, enabled: Boolean) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(18.dp))
            .clickable(enabled = enabled) { onPick() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium)
            Text(
                file?.let { "${it.name} · ${human(it.size)}" } ?: "Tap to pick a file",
                style = MaterialTheme.typography.bodySmall,
                color = if (file != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        }
        if (file != null) TextButton(onClick = onClear, enabled = enabled) { Text("Clear") }
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 4.dp))
}

@Composable
private fun PillButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    Button(onClick = onClick, enabled = enabled, shape = RoundedCornerShape(50), modifier = Modifier.fillMaxWidth().height(52.dp)) {
        Text(text, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun BusyBar() {
    val f = Flasher
    Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(20.dp)) {
            val p = f.progress
            Text(
                f.busyLabel + (p?.let { "  ${(it * 100).toInt()}%" } ?: "…"),
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(10.dp))
            if (p != null) LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth().height(8.dp))
            else LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(8.dp))
            if (f.progressDetail.isNotEmpty()) {
                Text(f.progressDetail, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
            }
            Text("Don't unplug either phone. Verifying then installing a ROM takes 10–15 min.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
        }
    }
}

@Composable
private fun LogCard() {
    val lines = Flasher.logLines
    Card(shape = CardShape, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.padding(20.dp)) {
            val clip = LocalClipboardManager.current
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Log", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                TextButton(onClick = { clip.setText(AnnotatedString(lines.joinToString("\n"))) }) { Text("Copy log") }
            }
            Spacer(Modifier.height(8.dp))
            lines.takeLast(60).forEach {
                Text(it, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 16.sp)
            }
        }
    }
}

@Composable
private fun BackToStock(inFastboot: Boolean, inAdb: Boolean, supported: Boolean, onPick: () -> Unit) {
    val f = Flasher
    val ctx = LocalContext.current
    var open by remember { mutableStateOf(false) }
    val codename = f.device?.codename ?: "frankel"
    val stockOk = f.stockInfo?.startsWith("✓") == true
    Card(shape = CardShape, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(20.dp).animateContentSize()) {
            Row(Modifier.fillMaxWidth().clickable { open = !open }, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Back to stock", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("Official Google Android, installed by Google's own installer", style = MaterialTheme.typography.bodySmall)
                }
                Text(if (open) "Hide" else "Show")
            }
            if (open) {
                Spacer(Modifier.height(10.dp))
                val olderOk = (f.device?.minSdk ?: 37) < 37
                Hint(
                    if (olderOk) "1. Download a FULL OTA for your ${f.device?.name} from Google. ${f.device?.minAndroid} and newer are allowed. Going to an older version always needs the data wipe in step 4."
                    else "1. Download the newest FULL OTA for your Pixel from Google. Always pick the top (newest) one: older builds are the anti-rollback brick."
                )
                OutlinedButton(
                    onClick = {
                        try {
                            ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse("https://developers.google.com/android/ota#$codename"))
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                        } catch (_: Exception) {}
                    },
                    shape = RoundedCornerShape(50), modifier = Modifier.fillMaxWidth()
                ) { Text("Open Google's OTA page ($codename)") }
                Spacer(Modifier.height(6.dp))
                FileRow("Stock OTA zip", f.stock, onPick = onPick, onClear = { f.stock = null }, enabled = !f.busy)
                f.stockInfo?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                        color = if (stockOk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(vertical = 4.dp))
                }

                Spacer(Modifier.height(8.dp))
                Hint("2. Pixel in fastboot: put stock recovery on it. bitFlash unpacks Google's boot images from the OTA (checking Google's hashes) and flashes only the safe boot partitions.")
                PillButton("Flash stock recovery", enabled = inFastboot && supported && stockOk && !f.busy) { f.flashStockRecovery() }
                Spacer(Modifier.height(8.dp))
                PillButton("Reboot to recovery", enabled = inFastboot && !f.busy) { f.rebootFastboot("recovery") }
                Hint("Stock recovery shows \"No command\". Hold Power and tap Volume Up once to open the menu, then pick \"Apply update from ADB\".")

                Spacer(Modifier.height(8.dp))
                Hint("3. Install stock. Google's installer writes everything (bootloader and radio too) and refuses anything older than the recovery that's running, so do step 2 with this same OTA first.")
                PillButton("Install stock Android", enabled = inAdb && stockOk && !f.busy) { f.sideload(f.stock, "stock") }

                Spacer(Modifier.height(8.dp))
                Hint("4. When it says it finished: \"Wipe data/factory reset\" → \"Factory data reset\" (needed when coming from a custom ROM), then \"Reboot system now\". First boot takes a few minutes.")
                Hint("Relocking the bootloader is optional and only safe once stock boots fine. It's in Danger zone and wipes the phone again.")
            }
        }
    }
}

@Composable
private fun DangerZone(enabled: Boolean) {
    var open by remember { mutableStateOf(false) }
    var typed by remember { mutableStateOf("") }
    Card(shape = CardShape, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f))) {
        Column(Modifier.padding(20.dp).animateContentSize()) {
            Row(Modifier.fillMaxWidth().clickable { open = !open }, verticalAlignment = Alignment.CenterVertically) {
                Text("Danger zone", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(if (open) "Hide" else "Show")
            }
            if (open) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Lock bootloader. Only do this on 100% stock Google firmware. Locking with bitDroid or any custom build on it can leave the Pixel unbootable.",
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = typed, onValueChange = { typed = it },
                    label = { Text("Type LOCK MY PIXEL") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = { typed = ""; Flasher.lockBootloader() },
                    enabled = enabled && typed == "LOCK MY PIXEL",
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    shape = RoundedCornerShape(50),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Lock bootloader") }
            }
        }
    }
}

private fun human(b: Long): String = when {
    b < 0 -> "?"
    b >= 1L shl 30 -> "%.2f GB".format(b / (1L shl 30).toDouble())
    b >= 1L shl 20 -> "%.1f MB".format(b / (1L shl 20).toDouble())
    else -> "${b / 1024} KB"
}
