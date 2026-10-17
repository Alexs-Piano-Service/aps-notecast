package com.alexanderpeppe.pianobeam.data

/** Changes presentation without overwriting imported or user-edited titles. */
fun MidiLibraryItem.displayTitle(source: SongTitleSource): String {
    val fileTitle = originalName.trim().let { name ->
        when {
            name.endsWith(".midi", ignoreCase = true) -> name.dropLast(5)
            name.endsWith(".mid", ignoreCase = true) -> name.dropLast(4)
            else -> name
        }
    }.trim().takeIf { it.isNotBlank() }
    val savedTitle = title.takeIf { it.isNotBlank() }
    return when (source) {
        SongTitleSource.MidiTitle -> savedTitle ?: fileTitle
        SongTitleSource.FileName -> fileTitle ?: savedTitle
    } ?: storedFileName.takeIf { it.isNotBlank() }
        ?: id.takeIf { it.isNotBlank() }
        ?: "Untitled"
}
