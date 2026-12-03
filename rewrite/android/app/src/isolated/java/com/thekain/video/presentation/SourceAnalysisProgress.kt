package com.thekain.video.presentation

import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

internal object SourceAnalysisIndicatorExperiment {
    @Volatile
    var content: (@Composable (Modifier) -> Unit)? = null
}

@Composable
internal fun SourceAnalysisProgress(modifier: Modifier) {
    val experiment = SourceAnalysisIndicatorExperiment.content
    if (experiment == null) LinearProgressIndicator(modifier) else experiment(modifier)
}
