package app.orangedrop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun OrangeLogo(logoSize: Dp = 40.dp) {
    Canvas(Modifier.size(logoSize)) {
        val w = this.size.width
        val h = this.size.height
        drawRoundRect(OrangeColors.Card, cornerRadius = CornerRadius(w * 0.26f, w * 0.26f))
        val drop = Path().apply {
            moveTo(w * 0.5f, h * 0.12f)
            cubicTo(w * 0.5f, h * 0.12f, w * 0.2f, h * 0.46f, w * 0.2f, h * 0.62f)
            cubicTo(w * 0.2f, h * 0.78f, w * 0.34f, h * 0.88f, w * 0.5f, h * 0.88f)
            cubicTo(w * 0.66f, h * 0.88f, w * 0.8f, h * 0.78f, w * 0.8f, h * 0.62f)
            cubicTo(w * 0.8f, h * 0.46f, w * 0.5f, h * 0.12f, w * 0.5f, h * 0.12f)
            close()
        }
        drawPath(drop, OrangeColors.Orange)
    }
}

/** Rounded surface used for every grouped block. */
@Composable
fun Panel(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(OrangeColors.Card)
            .padding(18.dp),
    ) { content() }
}

@Composable
fun BigAction(title: String, subtitle: String, primary: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val bg = when {
        !enabled -> OrangeColors.Raised
        primary -> OrangeColors.Orange
        else -> OrangeColors.Raised
    }
    val fg = when {
        !enabled -> OrangeColors.Muted
        primary -> OrangeColors.OnOrange
        else -> OrangeColors.Text
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(bg)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 22.dp),
    ) {
        Text(title, color = fg, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        Text(subtitle, color = if (primary && enabled) OrangeColors.OnOrange.copy(alpha = 0.75f) else OrangeColors.Muted, fontSize = 14.sp)
    }
}

@Composable
fun PrimaryButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = modifier,
        colors = ButtonDefaults.buttonColors(containerColor = OrangeColors.Orange, contentColor = OrangeColors.OnOrange),
    ) { Text(text, fontWeight = FontWeight.SemiBold) }
}

@Composable
fun SecondaryButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = modifier,
        colors = ButtonDefaults.buttonColors(containerColor = OrangeColors.Raised, contentColor = OrangeColors.Text),
    ) { Text(text, fontWeight = FontWeight.SemiBold) }
}

@Composable
fun DangerButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = OrangeColors.Danger),
    ) { Text(text, fontWeight = FontWeight.SemiBold) }
}

@Composable
fun LinkButton(text: String, onClick: () -> Unit) {
    TextButton(onClick = onClick) { Text(text, color = OrangeColors.OrangeSoft) }
}

@Composable
fun Notice(text: String, onDismiss: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF3A2B26))
            .padding(start = 16.dp, top = 4.dp, bottom = 4.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, color = OrangeColors.OrangeSoft, fontSize = 14.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = onDismiss) { Text("OK", color = OrangeColors.OrangeSoft) }
    }
}

@Composable
fun StatusPill(text: String, ok: Boolean) {
    Row(
        Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(OrangeColors.Card)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(8.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(if (ok) OrangeColors.Orange else OrangeColors.Muted),
        )
        Spacer(Modifier.width(8.dp))
        Text(text, color = OrangeColors.Muted, fontSize = 13.sp)
    }
}

@Composable
fun ProgressBar(fraction: Float) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(OrangeColors.Track),
    ) {
        Box(
            Modifier
                .fillMaxWidth(fraction.coerceIn(0f, 1f))
                .fillMaxHeight()
                .background(OrangeColors.Orange),
        )
    }
}

@Composable
fun FileBadge(name: String) = Badge(extensionBadge(name))

@Composable
fun Badge(label: String) {
    Box(
        Modifier
            .width(48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF3F3A36))
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = OrangeColors.OrangeSoft, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}

/** One file row: badge, name, size, and an optional action (remove). */
@Composable
fun FileRow(
    file: UiFile,
    actionLabel: String?,
    actionColor: Color = OrangeColors.Danger,
    onAction: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(OrangeColors.Raised)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FileBadge(file.name)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(file.name, color = OrangeColors.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(formatBytes(file.size), color = OrangeColors.Muted, fontSize = 13.sp)
        }
        if (actionLabel != null) {
            TextButton(onClick = onAction) { Text(actionLabel, color = actionColor) }
        }
    }
}

/** A shared file or a whole shared folder, with a remove action. */
@Composable
fun ShareItemRow(item: UiShareItem, onRemove: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(OrangeColors.Raised)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (item.isFolder) Badge("FOLDER") else FileBadge(item.label)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(item.label, color = OrangeColors.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val details = if (item.isFolder) "${item.count} plików · ${formatBytes(item.totalSize)}" else formatBytes(item.totalSize)
            Text(details, color = OrangeColors.Muted, fontSize = 13.sp)
        }
        TextButton(onClick = onRemove) { Text("Usuń", color = OrangeColors.Danger) }
    }
}

/** Progress for a running transfer, or a one-line result for a finished one. */
@Composable
fun TransferRow(t: UiTransfer, onCancel: (() -> Unit)?) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(OrangeColors.Raised)
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            FileBadge(t.name)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(t.name, color = OrangeColors.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val meta = when (t.status) {
                    UiStatus.ACTIVE -> buildList {
                        add(formatBytes(t.done) + (t.total?.let { " z " + formatBytes(it) } ?: ""))
                        if (t.speed > 0) add(formatSpeed(t.speed))
                        if (t.etaSeconds != null) add("zostało " + formatEta(t.etaSeconds))
                    }.joinToString(" · ")
                    UiStatus.DONE -> (if (t.upload) "Odebrano" else "Wysłano") + " · " + formatBytes(t.done)
                    UiStatus.FAILED -> failureText(t.message)
                    UiStatus.CANCELLED -> "Anulowano"
                }
                Text(
                    meta,
                    color = if (t.status == UiStatus.FAILED) OrangeColors.Danger else OrangeColors.Muted,
                    fontSize = 13.sp,
                )
            }
            if (t.status == UiStatus.ACTIVE && onCancel != null) {
                TextButton(onClick = onCancel) { Text("Anuluj", color = OrangeColors.Danger) }
            }
        }
        if (t.status == UiStatus.ACTIVE) {
            Spacer(Modifier.height(10.dp))
            val fraction = if (t.total != null && t.total > 0) t.done.toFloat() / t.total.toFloat() else 0f
            ProgressBar(fraction)
        }
    }
}

@Composable
fun QrView(matrix: Array<BooleanArray>, qrSize: Dp = 220.dp) {
    Canvas(
        Modifier
            .size(qrSize)
            .clip(RoundedCornerShape(14.dp))
            .background(OrangeColors.Text)
            .padding(14.dp),
    ) {
        val n = matrix.size
        if (n == 0) return@Canvas
        val cell = this.size.width / n
        for (y in 0 until n) {
            for (x in 0 until n) {
                if (matrix[y][x]) {
                    drawRect(
                        OrangeColors.Background,
                        topLeft = Offset(x * cell, y * cell),
                        size = Size(cell + 0.6f, cell + 0.6f),
                    )
                }
            }
        }
    }
}

@Composable
fun SectionTitle(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onBackground, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
fun VSpace(height: Dp) {
    Spacer(Modifier.height(height))
}

@Composable
fun SpacedColumn(modifier: Modifier = Modifier, gap: Dp = 12.dp, content: @Composable () -> Unit) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(gap)) { content() }
}
