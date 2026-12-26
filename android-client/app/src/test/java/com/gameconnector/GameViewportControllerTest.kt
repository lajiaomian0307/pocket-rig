package com.gameconnector

import com.gameconnector.display.*
import org.junit.Assert.*
import org.junit.Test

class GameViewportControllerTest {
    private val rect = WindowRect(.125f, .1f, .875f, .9f, 1920, 1080, 2560, 1350, false)
    private fun view(r: WindowRect? = rect, scope: StreamViewScope = StreamViewScope.GAME_ONLY,
                     aspect: DisplayAspectMode = DisplayAspectMode.RATIO_16_9) =
        GameViewportController(scope, aspect, 2560, 1350, 3136, 1440, r)

    @Test fun identityWhenUnavailableFullOrTiny() {
        for (v in listOf(view(null), view(scope = StreamViewScope.FULL_SCREEN),
            view(rect.copy(fullscreen = true)), view(rect.copy(left = .01f, top = 0f, right = 1f, bottom = .99f)), view(rect.copy(right = .15f)), view(rect.copy(bottom = .13f)))) {
            assertNull(v.clipBounds)
            assertFalse(v.cropped)
            assertEquals(listOf(1f, 1f, 0f, 0f), listOf(v.scaleX, v.scaleY, v.tx, v.ty))
        }
    }

    @Test fun centeredFitRejectsDesktopAndRoundTripsTouches() {
        for (aspect in DisplayAspectMode.values()) {
            val v = view(aspect = aspect)
            assertEquals(Clip(320, 135, 2240, 1215), v.clipBounds)
            if (aspect == DisplayAspectMode.FULL_STRETCH) {
                assertNotEquals(v.scaleX, v.scaleY)
                assertNotNull(v.mapScreenTouchToStreamNormalized(10f, 720f))
            } else {
                assertEquals(v.scaleX, v.scaleY, 0f)
                assertNull(v.mapScreenTouchToStreamNormalized(280f, 720f))
                assertNull(v.mapScreenTouchToStreamNormalized(2856f, 720f))
            }
            assertEquals(.5f, v.mapScreenTouchToStreamNormalized(1568f, 720f)!!.first, .00001f)
            for (i in 1..99) {
                val x = rect.left + i * .0075f
                val y = rect.top + i * .008f
                val pt = v.mapScreenTouchToStreamNormalized(x * 2560 * v.scaleX + v.tx,
                    y * 1350 * v.scaleY + v.ty)!!
                assertEquals(x, pt.first, .00001f)
                assertEquals(y, pt.second, .00001f)
            }
        }
    }

    @Test fun offCenterCropAndJitter() {
        assertTrue(rect.similar(rect.copy(left = .129f)))
        assertFalse(rect.similar(rect.copy(left = .131f)))
        assertFalse(rect.similar(null))
        val v = view(rect.copy(left = .05f, right = .55f, top = .2f, bottom = .7f))
        val pt = v.mapScreenTouchToStreamNormalized(1568f, 720f)!!
        assertEquals(.30f, pt.first, .00001f)
        assertEquals(.45f, pt.second, .00001f)
    }
}
