package app.airhand.android.ui.session

internal fun videoTop(viewHeight: Float, videoHeight: Float, atTop: Boolean): Float =
    if (atTop) 0f else (viewHeight - videoHeight) / 2f

internal fun statsHudBottomOffset(letterboxHeight: Int, hudHeight: Int, margin: Int): Int? {
    val remaining = letterboxHeight - hudHeight
    return if (remaining >= 2 * margin) remaining / 2 else null
}

internal fun remoteCoordinate(point: Float, start: Float, extent: Float): Float =
    ((point - start) / extent).coerceIn(0f, 1f)
