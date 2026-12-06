package com.jtn.frigateviewer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Session
import kotlinx.coroutines.delay

internal val LocalReviewPeek = staticCompositionLocalOf { ReviewPeek() }

/** A second finger cannot start another transcode or dismiss the first finger's preview. */
internal class ReviewPeek {
    var owner by mutableStateOf<Any?>(null)
        private set
    var held by mutableStateOf(false)
        private set

    fun open(row: Any, held: Boolean) {
        if (owner != null) return
        this.held = held
        owner = row
    }

    fun close(row: Any) {
        if (owner === row) owner = null
    }

    fun release(row: Any) {
        if (held) close(row)
    }
}

private object PeekPosition : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val above = anchorBounds.top - popupContentSize.height
        val y = if (above >= 0) above else anchorBounds.bottom.coerceAtMost(windowSize.height - popupContentSize.height)
        return IntOffset((windowSize.width - popupContentSize.width) / 2, y.coerceAtLeast(0))
    }
}

@Composable
internal fun ReviewPeekPopup(session: Session, id: String, held: Boolean, dismiss: () -> Unit) {
    // A non-focusable window lets the original row keep receiving the finger's release.
    Popup(PeekPosition, onDismissRequest = dismiss, properties = PopupProperties(focusable = !held)) {
        var startPlayer by remember(id) { mutableStateOf(false) }
        LaunchedEffect(id) {
            delay(300L)
            startPlayer = true
        }
        val shape = RoundedCornerShape(12.dp)
        Box(
            Modifier.widthIn(max = 300.dp).aspectRatio(16f / 9f).clip(shape).background(Color.Black).border(1.dp, Palette.Outline, shape),
            contentAlignment = Alignment.Center,
        ) {
            if (startPlayer) ReviewPreview(session, id, Modifier.fillMaxSize()) else PreviewLoading()
            Box(Modifier.align(Alignment.TopEnd)) {
                OverlayIconButton(Icons.Outlined.Close, stringResource(R.string.cam_close), onClick = dismiss)
            }
        }
    }
}
