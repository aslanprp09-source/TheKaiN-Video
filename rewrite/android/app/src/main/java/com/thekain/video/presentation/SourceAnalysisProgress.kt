package com.thekain.video.presentation

import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.progressSemantics
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset

@Composable
internal fun SourceAnalysisProgress(modifier: Modifier) {
    // On Android 10 the indeterminate animation competes with source preparation (#61).
    if (Build.VERSION.SDK_INT != Build.VERSION_CODES.Q) {
        LinearProgressIndicator(modifier.testTag("analysis_progress_animated"))
        return
    }

    val color = ProgressIndicatorDefaults.linearColor
    val track = ProgressIndicatorDefaults.linearTrackColor
    val cap = ProgressIndicatorDefaults.LinearStrokeCap
    val semanticsPadding = 10.dp
    Canvas(
        modifier
            // Match Material's accessibility bounds while reserving only the visible track height.
            .layout { measurable, constraints ->
                val inset = semanticsPadding.roundToPx()
                val placeable = measurable.measure(constraints.offset(vertical = 2 * inset))
                layout(placeable.width, placeable.height - 2 * inset) {
                    placeable.placeRelative(0, -inset)
                }
            }
            .testTag("analysis_progress_static")
            .progressSemantics()
            .padding(vertical = semanticsPadding)
            .height(4.dp),
    ) {
        val inset = size.height / 2
        drawLine(track, Offset(inset, center.y), Offset(size.width - inset, center.y), size.height, cap)
        drawLine(color, Offset(size.width * .38f, center.y), Offset(size.width * .62f, center.y), size.height, cap)
    }
}
