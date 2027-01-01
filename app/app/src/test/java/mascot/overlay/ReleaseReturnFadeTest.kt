package mascot.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseReturnFadeTest {
    @Test
    fun jump4ReturnUsesLongerFade() {
        assertEquals(650L, ReleaseReturnFade.fadeMs(isJump4 = true))
        assertTrue(
            ReleaseReturnFade.fadeMs(isJump4 = true) >
                ReleaseReturnFade.fadeMs(isJump4 = false)
        )
    }

    @Test
    fun otherReleasesKeepStateFade() {
        assertEquals(250L, ReleaseReturnFade.fadeMs(isJump4 = false))
    }
}
