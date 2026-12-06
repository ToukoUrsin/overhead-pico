package fi.toukoursin.overhead.orbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrightnessTest {
    @Test fun standardGeometryGivesStandardMagnitude() {
        assertEquals(5.0, Brightness.apparent(5.0f, 1000.0, 0.0), 1e-9)
    }

    @Test fun twiceTheRangeIsAboutOnePointFiveMagFainter() {
        assertEquals(5.0 + 5 * Math.log10(2.0), Brightness.apparent(5.0f, 2000.0, 0.0), 1e-9)
    }

    @Test fun fullPhaseIsBrighterThanCrescent() {
        val full = Brightness.apparent(5.0f, 1000.0, 1.0)   // Sun behind the observer
        val crescent = Brightness.apparent(5.0f, 1000.0, -0.9)
        assertEquals(5.0 - 2.5 * Math.log10(Math.PI), full, 1e-9)
        assertTrue(crescent > 7.0)
    }

    @Test fun limitsFollowTwilight() {
        assertEquals(null, Brightness.limit(-3.0))
        assertEquals(4.0, Brightness.limit(-8.0)!!, 0.0)
        assertEquals(5.5, Brightness.limit(-20.0)!!, 0.0)
    }
}
