package io.github.jesperandersson89.timecapsule.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import io.github.jesperandersson89.timecapsule.data.CapsuleStatus
import io.github.jesperandersson89.timecapsule.data.CapsuleView
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.FormatStyle

private val dateTime: DateTimeFormatter = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
private val date: DateTimeFormatter = DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG)

fun formatDateTime(instant: Instant): String = dateTime.format(instant.atZone(ZoneId.systemDefault()))

/** The relay's `receivedAt`, as a date ("written on …"). */
fun formatWrittenAt(timestamp: String): String = try {
    date.format(OffsetDateTime.parse(timestamp).atZoneSameInstant(ZoneId.systemDefault()))
} catch (_: DateTimeParseException) {
    timestamp
}

/** "in 3 years", "in 5 days", "in 2 minutes". */
fun formatUntil(instant: Instant, now: Instant): String {
    val left: Duration = Duration.between(now, instant)
    val days: Long = left.toDays()
    return when {
        days >= 730 -> "in ${days / 365} years"
        days >= 60 -> "in ${days / 30} months"
        days >= 2 -> "in $days days"
        left.toHours() >= 2 -> "in ${left.toHours()} hours"
        left.toMinutes() >= 1 -> "in ${left.toMinutes()} minutes"
        else -> "in a moment"
    }
}

/** Who wrote it: a friend's own name, or the sender's unverified claim, marked as such. */
fun authorLabel(capsule: CapsuleView): String =
    if (capsule.authorKnown) capsule.author.name else "\u201C${capsule.author.name}\u201D (not one of your friends)"

fun statusLine(capsule: CapsuleView, now: Instant): String = when (capsule.status) {
    CapsuleStatus.VERIFYING -> "Checking who wrote it…"
    CapsuleStatus.SEALED -> "Opens ${formatUntil(capsule.openAt, now)} (${formatDateTime(capsule.openAt)})"
    CapsuleStatus.WAITING -> "Waiting for friends: ${capsule.sharesHeld} of ${capsule.threshold} pieces of the key"
    CapsuleStatus.OPEN -> "Opened. Written ${formatWrittenAt(capsule.writtenAt)}"
    CapsuleStatus.BROKEN -> "Enough pieces arrived but they do not fit: someone sent a bad piece"
}

/** A QR code for [text], black on white. */
fun qrBitmap(text: String, size: Int = 640): ImageBitmap {
    val matrix: BitMatrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1))
    val pixels = IntArray(size * size) { i: Int -> if (matrix.get(i % size, i / size)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
    return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888).asImageBitmap()
}
