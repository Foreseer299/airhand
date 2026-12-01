package app.airhand.android.ui.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoPositionTest {
    @Test
    fun hudFitsOnlyWhenTheBottomLetterboxLeavesRoomForBothMargins() {
        assertEquals(160, statsHudBottomOffset(400, 80, 12))
        assertEquals(12, statsHudBottomOffset(104, 80, 12))
        assertNull(statsHudBottomOffset(103, 80, 12))
        assertNull(statsHudBottomOffset(0, 80, 12))
    }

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
