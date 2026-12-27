package dev.t1m3.qplayer.app.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import dev.t1m3.qplayer.app.bridge.VocalBridge
import dev.t1m3.qplayer.app.components.GlyphIconButton
import dev.t1m3.qplayer.app.design.BasicText
import dev.t1m3.qplayer.app.design.Ui
import dev.t1m3.qplayer.app.design.uiText
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.roundToInt

private object VocalWindowOriginProvider : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset = IntOffset.Zero
}

/** Desktop vocal-separation popup: switch plus 0 (accompaniment) .. 100 (vocals) slider. */
@Composable
fun VocalMixPopup(
    vocal: VocalBridge,
    open: Boolean,
    anchorCenterX: Float,
    barTop: Float,
    onDismiss: () -> Unit,
) {
    if (!open) return
    var on by remember { mutableStateOf(false) }
    var mix by remember { mutableFloatStateOf(50f) }
    LaunchedEffect(open) {
        if (open) {
            on = vocal.state() > 0
            mix = 50f
        }
    }
    Popup(
        popupPositionProvider = VocalWindowOriginProvider,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        val density = LocalDensity.current
        val window = LocalWindowInfo.current.containerSize
        val windowW = with(density) { window.width.toDp() }
        val windowH = with(density) { window.height.toDp() }
        val cardW = (windowW - 32.dp).coerceIn(0.dp, 300.dp)
        val cardH = 128.dp
        val targetX = with(density) { anchorCenterX.toDp() }
        val targetY = with(density) { barTop.toDp() }
        val x = (targetX - cardW / 2).coerceAtMost(windowW - cardW - 16.dp).coerceAtLeast(16.dp)
        val y = (targetY - cardH - 12.dp).coerceAtMost(windowH - cardH - 16.dp).coerceAtLeast(16.dp)
        Box(
            Modifier.size(windowW, windowH).pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown()
                    onDismiss()
                }
            },
        ) {
            val shape = RoundedCornerShape(Ui.radiusLg)
            Column(
                Modifier
                    .offset(x, y)
                    .size(cardW, cardH)
                    .background(MiuixTheme.colorScheme.surfaceContainerHigh, shape)
                    .border(1.dp, Ui.colors.hairline, shape)
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false).consume()
                        }
                    }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    GlyphIconButton(
                        icon = if (on) "volume_up" else "volume_off",
                        onClick = {
                            on = !on
                            vocal.setOn(on)
                        },
                        contentColor = if (on) Ui.colors.accent else Ui.colors.textTertiary,
                    )
                    Spacer(Modifier.width(8.dp))
                    BasicText(
                        text = if (on) "人声分离已开启" else "人声分离已关闭",
                        style = uiText(Ui.textCallout, bold = true, color = Ui.colors.textPrimary),
                        modifier = Modifier.weight(1f),
                    )
                    BasicText(
                        text = "延迟 ${vocal.delayMs()}ms",
                        style = uiText(Ui.textCaption, color = Ui.colors.textSecondary),
                    )
                }
                Slider(
                    value = mix,
                    onValueChange = {
                        val stepped = it.roundToInt().toFloat()
                        if (stepped != mix) {
                            mix = stepped
                            vocal.setMix(stepped.roundToInt())
                        }
                    },
                    valueRange = 0f..100f,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                )
                BasicText(
                    text = "伴奏 ← 混合比例 ${mix.roundToInt()}% → 人声",
                    style = uiText(Ui.textCaption, color = Ui.colors.textSecondary)
                        .copy(textAlign = TextAlign.Center),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
