package com.jtn.frigateviewer.ui

import androidx.compose.runtime.compositionLocalOf
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.TrackedObject

internal val LocalObjectAttributes = compositionLocalOf { emptySet<String>() }

internal fun displayObjectLabel(label: String) = label.replace('_', ' ').replaceFirstChar(Char::uppercase)

internal fun ReviewItem.title(configuredAttributes: Set<String> = emptySet()): String {
    val types = labels
    val label = types.joinToString(transform = ::displayObjectLabel)
        .ifEmpty { severity.replaceFirstChar(Char::uppercase) }
    // The server does not pair each sub-label with an object type in a mixed review.
    if (types.size != 1) return (listOf(label) + data.names).joinToString(" · ")
    val (attributes, names) = data.names.partition { it in configuredAttributes }
    return (listOf(identifiedLabel(label, names)) + attributes).joinToString(" · ")
}

internal fun TrackedObject.title(configuredAttributes: Set<String>): String {
    val (attributes, names) = subLabels.partition { it in configuredAttributes || it in this.attributes }
    val identified = identifiedLabel(displayObjectLabel(label), (names + plates).distinct())
    return (listOf(identified) + attributes).joinToString(" · ")
}

private fun identifiedLabel(label: String, names: List<String>) = if (names.isEmpty()) label else "$label: ${names.joinToString()}"
