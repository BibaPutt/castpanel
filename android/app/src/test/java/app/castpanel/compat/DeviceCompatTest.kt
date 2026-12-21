package app.castpanel.compat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Compatibility matrix checks, with Android 11 (API 30) as the key target. */
class DeviceCompatTest {

    @Test
    fun `android 11 api 30 is fully supported`() {
        val r = DeviceCompat.check(30, "11")
        assertTrue(r.supported)
        assertTrue(r.audioCast)
        assertTrue(r.screenCast)
        assertTrue(r.liveTv)
        assertTrue(r.packageVisibilityQueries)
        assertFalse(r.notificationsPermission)
        assertTrue(r.notes.any { it.contains("Android 11 check") })
        assertTrue(r.notes.none { it.contains("not supported") })
    }

    @Test
    fun `android 8 api 26 works without audio lane`() {
        val r = DeviceCompat.check(26, "8.0")
        assertTrue(r.supported)
        assertFalse(r.audioCast)
        assertTrue(r.screenCast)
        assertTrue(r.liveTv)
        assertFalse(r.packageVisibilityQueries)
        assertTrue(r.notes.any { it.contains("Android 10") })
    }

    @Test
    fun `android 10 api 29 has audio cast`() {
        val r = DeviceCompat.check(29, "10")
        assertTrue(r.supported)
        assertTrue(r.audioCast)
        assertFalse(r.notificationsPermission)
    }

    @Test
    fun `android 13+ asks for notifications`() {
        val r = DeviceCompat.check(33, "13")
        assertTrue(r.supported)
        assertTrue(r.notificationsPermission)
        assertTrue(r.notes.any { it.contains("notifications") })
        val r36 = DeviceCompat.check(36, "16")
        assertTrue(r36.supported)
        assertTrue(r36.notificationsPermission)
    }

    @Test
    fun `below api 26 is rejected`() {
        val r = DeviceCompat.check(25, "7.1")
        assertFalse(r.supported)
        assertTrue(r.notes.any { it.contains("not supported") })
    }

    @Test
    fun `api level is kept in the report`() {
        assertEquals(30, DeviceCompat.check(30, "11").apiLevel)
        assertEquals("11", DeviceCompat.check(30, "11").release)
    }
}
