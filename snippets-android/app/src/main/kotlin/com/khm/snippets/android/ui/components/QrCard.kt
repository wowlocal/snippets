package com.khm.snippets.android.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.sensitiveContent
import com.khm.snippets.android.ui.model.QrCode
import com.khm.snippets.android.ui.theme.Dimens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.floor

/**
 * [text] as a QR code: black on a white card in both themes, because many scanners do not read an
 * inverted one. The card is empty for the moment it takes to make the code.
 */
@Composable
fun QrCard(text: String, description: String, modifier: Modifier = Modifier) {
    val code by produceState<QrCode?>(null, text) { value = withContext(Dispatchers.Default) { QrCode.of(text) } }
    Canvas(
        modifier = modifier
            .widthIn(max = Dimens.qrCard)
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(MaterialTheme.shapes.medium)
            .background(Color.White)
            .border(Dimens.borderThin, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium)
            .sensitiveContent()
            .semantics {
                contentDescription = description
                role = Role.Image
            },
    ) {
        code?.let { draw(it) }
    }
}

/** On whole pixels: with blurred edges a dense code is hard to read. */
private fun DrawScope.draw(code: QrCode) {
    val modules = code.size + 2 * QrCode.QUIET_ZONE
    val module = floor(size.width / modules).coerceAtLeast(1f)
    val start = floor((size.width - module * code.size) / 2)
    for (y in 0 until code.size) {
        var x = 0
        while (x < code.size) {
            val from = x
            while (x < code.size && code.isDark(x, y)) x += 1
            if (x > from) {
                drawRect(Color.Black, Offset(start + from * module, start + y * module), Size((x - from) * module, module))
            } else {
                x += 1
            }
        }
    }
}
