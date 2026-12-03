package com.thekain.video

import android.os.Trace
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.progressSemantics
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.unit.dp

@RequiresApi(29)
@Composable
internal fun ProfiledAnalysisIndicator(mode: String, modifier: Modifier) {
    val trace = remember(mode) { IndicatorTrace("TheKaiN indicator $mode") }
    DisposableEffect(trace) {
        onDispose { trace.finish() }
    }
    val measured = modifier.onPlaced { trace.start() }
    if (mode == "animated") {
        LinearProgressIndicator(measured)
    } else {
        val color = ProgressIndicatorDefaults.linearColor
        val track = ProgressIndicatorDefaults.linearTrackColor
        val cap = ProgressIndicatorDefaults.LinearStrokeCap
        Canvas(measured.height(4.dp).progressSemantics()) {
            val inset = size.height / 2
            // A centered segment keeps the state indeterminate and draws no completion fraction.
            drawLine(track, Offset(inset, center.y), Offset(size.width - inset, center.y), size.height, cap)
            drawLine(color, Offset(size.width * .38f, center.y), Offset(size.width * .62f, center.y), size.height, cap)
        }
    }
}

@RequiresApi(29)
private class IndicatorTrace(private val name: String) {
    private var active = false

    fun start() {
        if (!active && Trace.isEnabled()) {
            Trace.beginAsyncSection(name, 0)
            active = true
        }
    }

    fun finish() {
        if (active) Trace.endAsyncSection(name, 0)
    }
}
