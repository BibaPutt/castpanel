package app.castpanel.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** WH015 T-04 (phone side): token format and constant-time bearer check. */
class PhoneApiAuthTest {

    @Test
    fun `generated token is 32 random bytes hex`() {
        val a = generateApiToken()
        val b = generateApiToken()
        assertEquals(64, a.length)
        assertTrue(a.all { it in '0'..'9' || it in 'a'..'f' })
        assertFalse(a == b)
    }

    @Test
    fun `authorized accepts exact bearer token only`() {
        val token = "deadbeef".repeat(8)
        assertTrue(authorized("Bearer $token", token))
        assertFalse(authorized("Bearer ${token}x", token))
        assertFalse(authorized("Bearer deadbeef", token))
        assertFalse(authorized(token, token))
        assertFalse(authorized("bearer $token", token))
    }

    @Test
    fun `authorized rejects missing or blank header and blank token`() {
        assertFalse(authorized(null, "sometoken"))
        assertFalse(authorized("", "sometoken"))
        assertFalse(authorized("   ", "sometoken"))
        assertFalse(authorized("Bearer ", ""))
        assertFalse(authorized("Bearer x", ""))
    }
}
