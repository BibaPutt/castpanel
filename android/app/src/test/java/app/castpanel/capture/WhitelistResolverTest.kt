package app.castpanel.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** WH018 B2 / U11: whitelist -> UID resolution rules (pure). */
class WhitelistResolverTest {

    private val uids = mapOf("com.music.bitchord" to 10245, "com.google.android.youtube" to 10200)

    @Test
    fun `resolves installed packages in whitelist order`() {
        val r = WhitelistResolver.resolve(
            listOf("com.music.bitchord", "com.google.android.youtube"),
        ) { uids[it] }
        assertEquals(listOf("com.music.bitchord", "com.google.android.youtube"), r.packages)
        assertEquals(listOf(10245, 10200), r.uids)
        assertTrue(r.dropped.isEmpty())
        assertEquals(0, r.duplicatesRemoved)
    }

    @Test
    fun `uninstalled packages are dropped and surfaced`() {
        val r = WhitelistResolver.resolve(listOf("com.gone.app", "com.music.bitchord")) { uids[it] }
        assertEquals(listOf("com.gone.app"), r.dropped)
        assertEquals(listOf("com.music.bitchord"), r.packages)
    }

    @Test
    fun `duplicates and blanks are removed`() {
        val r = WhitelistResolver.resolve(
            listOf("com.music.bitchord", " com.music.bitchord ", "", "  "),
        ) { uids[it] }
        assertEquals(1, r.packages.size)
        assertEquals(1, r.duplicatesRemoved)
    }

    @Test
    fun `empty whitelist resolves empty - caller must refuse cast`() {
        val r = WhitelistResolver.resolve(emptyList()) { uids[it] }
        assertTrue(r.isEmpty)
        val r2 = WhitelistResolver.resolve(listOf("com.gone.app")) { uids[it] }
        assertTrue(r2.isEmpty)
    }
}
