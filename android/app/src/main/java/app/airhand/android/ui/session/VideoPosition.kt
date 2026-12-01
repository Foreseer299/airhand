package app.airhand.android.ui.session

internal fun videoTop(viewHeight: Float, videoHeight: Float, atTop: Boolean): Float =
    if (atTop) 0f else (viewHeight - videoHeight) / 2f

internal fun remoteCoordinate(point: Float, start: Float, extent: Float): Float =
    ((point - start) / extent).coerceIn(0f, 1f)
