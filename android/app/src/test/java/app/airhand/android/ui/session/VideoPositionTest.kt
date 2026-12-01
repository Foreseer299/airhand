package app.airhand.android.ui.session

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoPositionTest {
    @Test
    fun y900MapsTouchAndMouseAgainstVideoInBothPositions() {
        val viewHeight = 2560f
        val videoHeight = 2160f
        val centered = videoTop(viewHeight, videoHeight, false)
        val top = videoTop(viewHeight, videoHeight, true)
        assertEquals(200f, centered, 0f)
        assertEquals(0f, top, 0f)
        assertEquals(0.25f, remoteCoordinate(740f, centered, videoHeight), 0f)
        assertEquals(0.25f, remoteCoordinate(540f, top, videoHeight), 0f)
        assertEquals(0.75f, remoteCoordinate(1820f, centered, videoHeight), 0f)
        assertEquals(0.75f, remoteCoordinate(1620f, top, videoHeight), 0f)
        assertEquals(1f, remoteCoordinate(2500f, top, videoHeight), 0f)
    }
}
