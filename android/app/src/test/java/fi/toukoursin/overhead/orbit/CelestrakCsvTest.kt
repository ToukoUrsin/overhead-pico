package fi.toukoursin.overhead.orbit

import org.junit.Assert.assertEquals
import org.junit.Test

/** The headset's own CelesTrak download (FORMAT=csv) parses into the same elements and groups as the backend's CSV. */
class CelestrakCsvTest {
    private val csv = """
OBJECT_NAME,OBJECT_ID,EPOCH,MEAN_MOTION,ECCENTRICITY,INCLINATION,RA_OF_ASC_NODE,ARG_OF_PERICENTER,MEAN_ANOMALY,EPHEMERIS_TYPE,CLASSIFICATION_TYPE,NORAD_CAT_ID,ELEMENT_SET_NO,REV_AT_EPOCH,BSTAR,MEAN_MOTION_DOT,MEAN_MOTION_DDOT
ISS (ZARYA),1998-067A,2026-12-04T22:34:13.069056,15.49720822,.0007325,51.6302,175.0393,95.9538,264.2285,0,U,25544,999,59822,.13896E-3,.7409E-4,0
"STARLINK-1008, TEST",2019-074B,2026-12-04T10:00:00.000000,15.06,.0001,53.05,10.0,20.0,30.0,0,U,44714,999,1,.1E-3,0,0
NAVSTAR 81 (USA 319),2021-054A,2026-12-04T12:00:00.000000,2.0056,.002,55.1,100.0,200.0,300.0,0,U,48859,999,1,0,0,0
"""

    @Test fun parsesCelestrakCsv() {
        val c = Catalog.parseCelestrak(csv, "test")
        assertEquals(3, c.sats.size)
        val iss = c.byNorad(25544)!!
        assertEquals("ISS (ZARYA)", iss.name)
        assertEquals(SatGroup.STATION, iss.group)
        assertEquals("1998-067A", iss.intlDes)
        assertEquals(2461379.44042904, iss.el.epochJd, 1e-8)
        assertEquals(15.49720822, iss.el.meanMotion, 0.0)
        assertEquals(0.13896e-3, iss.el.bstar, 1e-12)
        assertEquals(SatGroup.STARLINK, c.byNorad(44714)!!.group)
        assertEquals("STARLINK-1008, TEST", c.byNorad(44714)!!.name)
        assertEquals(SatGroup.GPS, c.byNorad(48859)!!.group)
    }
}
