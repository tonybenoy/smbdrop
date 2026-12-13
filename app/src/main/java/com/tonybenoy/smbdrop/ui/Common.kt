package com.tonybenoy.smbdrop.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tonybenoy.smbdrop.data.Destination
import com.tonybenoy.smbdrop.data.TState
import com.tonybenoy.smbdrop.data.TransferItem
import com.tonybenoy.smbdrop.transfer.TransferWorker

fun fmtBytes(b: Long) = TransferWorker.fmt(b)
fun fmtEta(secs: Long): String = when { secs < 60 -> trf("%1\$d s", secs); secs < 3600 -> trf("%1\$d min", secs / 60); else -> trf("%1\$d h %2\$d min", secs / 3600, (secs % 3600) / 60) }

data class Tab(val label: String, val icon: ImageVector)
val Tabs = listOf(Tab("Home", Icons.Filled.Home), Tab("Browse", Icons.Filled.Folder), Tab("Backup", Icons.Filled.CloudUpload), Tab("Settings", Icons.Filled.Settings))

/** Standard Material 3 bottom navigation bar. */
@Composable
fun AppNavBar(selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    NavigationBar(modifier) {
        Tabs.forEachIndexed { i, t ->
            NavigationBarItem(selected = i == selected, onClick = { onSelect(i) }, icon = { Icon(t.icon, null) }, label = { Text(tr(t.label)) },
                modifier = Modifier.semantics { contentDescription = tr(t.label) })
        }
    }
}

/** Always-visible compact pill showing the active queue; tap to expand. */
@Composable
fun TransferPill(items: List<TransferItem>, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val active = items.filter { it.state == TState.ACTIVE }
    val waiting = items.count { it.state == TState.QUEUED || it.state == TState.WAITING }
    val failed = items.count { it.state == TState.FAILED }
    val paused = items.count { it.state == TState.PAUSED }
    val total = items.filter { it.state != TState.FAILED && it.state != TState.PAUSED }.sumOf { maxOf(it.size, 0) }
    val done = items.filter { it.state != TState.FAILED && it.state != TState.PAUSED }.sumOf { it.bytesDone }
    val frac = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
    val anim by animateFloatAsState(frac, spring(Spring.DampingRatioMediumBouncy), label = "fill")
    val text = when {
        active.isNotEmpty() -> trf("Uploading %1\$d · %2\$s/s", active.size + waiting, fmtBytes(active.sumOf { it.speed }))
        waiting > 0 -> trf("%1\$d waiting", waiting)
        failed > 0 -> trf("%1\$d failed", failed)
        else -> trf("%1\$d paused", paused)
    }
    Surface(modifier.fillMaxWidth().clickable(onClick = onClick).semantics { contentDescription = trf("Transfer queue: %1\$s", text) }, color = MaterialTheme.colorScheme.secondaryContainer) {
        Column {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(if (failed > 0 && active.isEmpty()) Icons.Filled.Warning else if (active.isNotEmpty()) Icons.Filled.CloudUpload else Icons.Filled.Pause, null, Modifier.size(20.dp))
                Text(text, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"))
                Icon(Icons.Filled.KeyboardArrowUp, null)
            }
            if (active.isNotEmpty()) LinearProgressIndicator(progress = { anim }, Modifier.fillMaxWidth())
        }
    }
}

@Composable
fun ScreenTitle(text: String, sub: String? = null, modifier: Modifier = Modifier, hPad: androidx.compose.ui.unit.Dp = 20.dp) {
    Column(modifier.statusBarsPadding().padding(horizontal = hPad, vertical = 12.dp)) {
        Text(text, style = MaterialTheme.typography.headlineMedium)
        if (sub != null) Text(sub, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun Card28(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val m = modifier.fillMaxWidth().clip(Shapes28).background(MaterialTheme.colorScheme.surfaceContainer).let { if (onClick != null) it.clickable(onClick = onClick) else it }
    Column(m.padding(16.dp), content = content)
}

/** Solid card with a coloured left edge for warnings/errors, each with one action. */
@Composable
fun StatusCard(title: String, body: String, color: Color, action: String? = null, onAction: () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.surfaceContainer).height(IntrinsicSize.Min)) {
        Box(Modifier.width(6.dp).fillMaxHeight().background(color))
        Column(Modifier.padding(14.dp).weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium)
            Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (action != null) TextButton(onAction, contentPadding = PaddingValues(0.dp)) { Text(action) }
        }
    }
}

/** Server badge: the pill is filled with the server's own colour. Status is never shown here, only by [StatusDot]. */
@Composable
fun DestChip(d: Destination?, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    val fill = d?.let { Color(it.colour) } ?: MaterialTheme.colorScheme.surfaceContainerHigh
    val ink = if (d == null) MaterialTheme.colorScheme.onSurface else if (fill.luminance() > 0.5f) Color.Black else Color.White
    val m = modifier.clip(Pill).background(fill).let { if (onClick != null) it.clickable(onClick = onClick) else it }
    Row(m.padding(horizontal = 14.dp, vertical = 6.dp).heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(d?.nickname ?: tr("Choose destination"), style = MaterialTheme.typography.labelLarge, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Connection status only: green online, red offline, grey unknown. */
@Composable
fun StatusDot(online: Boolean?) {
    Box(Modifier.size(10.dp).clip(CircleShape).background(when (online) { true -> success(); false -> danger(); else -> Color.Gray }))
}

@Composable
fun StateLabel(i: TransferItem): Pair<String, Color> = when (i.state) {
    TState.ACTIVE -> tr("Uploading") to MaterialTheme.colorScheme.primary
    TState.QUEUED -> tr("Waiting") to MaterialTheme.colorScheme.onSurfaceVariant
    TState.WAITING -> tr(i.error ?: "Waiting for network") to warning()
    TState.PAUSED -> tr("Paused") to MaterialTheme.colorScheme.onSurfaceVariant
    TState.FAILED -> tr(i.error ?: "Failed") to danger()
    else -> tr("Done") to success()
}

@Composable
fun SwitchRow(title: String, sub: String? = null, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 8.dp).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (sub != null) Text(sub, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked, onChange)
    }
}

@Composable
fun SectionLabel(text: String) = Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 20.dp, bottom = 6.dp))

/** True when the user turned animations off in Android settings; we then skip our own motion too. */
@Composable
fun rememberReduceMotion(): Boolean {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    return remember { android.provider.Settings.Global.getFloat(ctx.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
}

/** Friendly empty state: a glass medallion that springs in, a title, an optional hint and one action. */
@Composable
fun EmptyState(emoji: String, title: String, action: String? = null, hint: String? = null, onAction: () -> Unit = {}) {
    val icon = when (emoji) { "📂" -> Icons.Filled.FolderOpen; "🔎" -> Icons.Filled.Search; else -> null }
    Column(Modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(88.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
            if (icon != null) Icon(icon, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer) else Text(emoji, fontSize = 40.sp)
        }
        Text(title, style = MaterialTheme.typography.titleMedium, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        if (hint != null) Text(hint, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        if (action != null) FilledTonalButton(onAction, shape = Pill) { Text(action) }
    }
}

/** Standard Material 3 modal bottom sheet. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlassSheet(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        content = { Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp).navigationBarsPadding(), content = content) },
    )
}
