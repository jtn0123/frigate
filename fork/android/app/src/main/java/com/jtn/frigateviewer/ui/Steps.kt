package com.jtn.frigateviewer.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.jtn.frigateviewer.R

/** Stepping to the items either side of the one playing; null at an end of the list. */
internal class Steps(
    val previous: (() -> Unit)?,
    val next: (() -> Unit)?,
    ranked: Boolean = false,
    val loadingPrevious: Boolean = false,
    val loadingNext: Boolean = false,
) {
    val previousLabel = if (ranked) R.string.search_previous else R.string.rev_older
    val nextLabel = if (ranked) R.string.search_next else R.string.rev_newer
}

@Composable
internal fun StepIcon(icon: ImageVector, loading: Boolean) {
    if (loading) {
        CircularProgressIndicator(Modifier.size(24.dp).padding(2.dp), strokeWidth = 2.dp)
    } else {
        Icon(icon, contentDescription = null)
    }
}
