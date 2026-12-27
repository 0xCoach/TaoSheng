package app.resound.link

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.time.LocalDate
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal val vectorKeys = LinkKeys(ByteArray(32) { it.toByte() }, ByteArray(32) { (32 + it).toByte() })

internal fun verified(bytes: ByteArray): ByteArray {
    val body = bytes.copyOf(bytes.size - 32)
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(vectorKeys.authentication, "HmacSHA256"))
    require(MessageDigest.isEqual(mac.doFinal(body), bytes.takeLast(32).toByteArray()))
    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(vectorKeys.encryption, "AES"), IvParameterSpec(body, 0, 16))
    return cipher.doFinal(body, 16, body.size - 16)
}

class AgentLink348Test {
    @Test fun connectionEligibility() {
        assertTrue(connectionAvailable(0, 1, 101, 100))
        assertFalse(connectionAvailable(0, 0, 101, 100))
        assertFalse(connectionAvailable(0, 1, 100, 100))
        assertTrue(connectionAvailable(101, 0, 0, 100))
    }

    @get:Rule val temp = TemporaryFolder()
    private val link = AgentLink("a", "助手", 1, null, null)
    private val state = AgentLinkState(links = listOf(link), opening = opening(0, null),
        shares = LinkShare.entries.associateWith { LinkShareState() })
    private val shares = ShareSelection(state.shares)

    @Test fun knownVectorAndTampering() {
        val plain = "TaoSheng 348\n".toByteArray()
        val pack = vectorKeys.pack("digest", "2026-12-14", MessageDigest.getInstance("SHA-256").digest(plain))
        assertEquals("c0024ec0ca62086518a03e3278896939", pack)
        val output = ByteArrayOutputStream()
        vectorKeys.encrypt(output, vectorKeys.iv(pack)) { it.write(plain) }
        val bytes = output.toByteArray()
        assertEquals("9fe25f132d55baaa870b429fc8e9ca53e7822de37ac1724c82d51c9d20de724f" +
            "fad96c22f7be90dbe173c80dc53fffb150533ce7b6a54e62f2b52df8c46655fe", bytes.toHexString())
        assertArrayEquals(plain, verified(bytes))
        bytes[18]++
        assertThrows(IllegalArgumentException::class.java) { verified(bytes) }
    }

    @Test fun repeatAndResume() = runBlocking {
        suspend fun build() = sealPack(temp.root, vectorKeys, "digest", "2026-12-14") {
            text("days/2026-12-14.md", "合成记录")
            text("manifest.json", "{}")
        }
        val original = build().file.readBytes()
        val next = build()
        val offset = original.size / 2
        val joined = ByteArrayOutputStream()
        joined.write(original, 0, offset)
        copyRange(next.file, offset.toLong(), next.file.length()) { b, n -> joined.write(b, 0, n) }
        assertArrayEquals(original, next.file.readBytes())
        assertArrayEquals(original, joined.toByteArray())
        ZipInputStream(ByteArrayInputStream(verified(original))).use {
            assertEquals("days/2026-12-14.md", it.nextEntry.name)
            assertEquals("合成记录", it.readBytes().decodeToString())
        }
    }

    @Test fun thursdayDeterminesMonthAndOrdinal() {
        val end = weekOf(LocalDate.parse("2027-01-01"))
        assertEquals(12, end.month)
        assertEquals(5, end.index)
        assertEquals("2026-12-28", end.from.toString())
        val next = weekOf(LocalDate.parse("2026-11-30"))
        assertEquals(12, next.month)
        assertEquals(1, next.index)
    }

    @Test fun transcriptStaysOffUntilTheUserTurnsItOn() {
        assertEquals(setOf(LinkShare.Transcript), LocalLinks().off)
        assertEquals(LinkShare.entries.toSet() - LinkShare.Transcript, ShareSelection(AgentLinkState().shares).enabled)
        assertEquals("2026年12月第5周", PackSpec("digest", LocalDate.parse("2026-12-28"), LocalDate.parse("2027-01-03")).describe().getString("label"))
    }

    @Test fun changingTheRangeRevokesTheOldOne() {
        assertTrue(state.permits("a", 1, state.selection))
        assertFalse(state.copy(range = LinkRange(LinkSpan.Month)).permits("a", 1, state.selection))
        for (range in LinkSpan.entries.map { LinkRange(it, if (it == LinkSpan.Since) LocalDate.parse("2026-11-04") else null) })
            assertEquals(range, linkRange(org.json.JSONObject(range.json().toString())))
        assertEquals(LinkRange(), linkRange(null))
    }

    @Test fun rangeStartsWhereTheUserExpects() {
        val today = LocalDate.parse("2026-12-23")
        fun start(span: LinkSpan, earliest: String? = null, since: String? = null) =
            LinkRange(span, since?.let(LocalDate::parse)).start(today, earliest?.let(LocalDate::parse)).toString()
        assertEquals("2026-09-21", start(LinkSpan.Quarter))
        assertEquals("2026-11-23", start(LinkSpan.Month, "2025-01-01"))
        assertEquals("2026-12-14", start(LinkSpan.Quarter, "2026-12-16")) // 刚用两周，不列空的几个月
        assertEquals("2024-12-30", start(LinkSpan.All, "2025-01-01"))
        assertEquals("2026-11-04", start(LinkSpan.Since, "2025-01-01", "2026-11-04"))
        val first = packSpecs(today, emptySet(), LocalDate.parse("2026-11-04")).last { it.kind == "digest" }
        assertEquals("2026-11-04", first.from.toString()); assertEquals("2026-11-08", first.to.toString())
    }

    @Test fun switchesRevokeOldSelection() {
        for (share in LinkShare.entries) {
            val after = state.copy(shares = state.shares + (share to LinkShareState(on = false)))
            assertFalse(after.permits("a", 1, shares))
            assertFalse(share in ShareSelection(after.shares).enabled)
        }
        val specs = packSpecs(LocalDate.parse("2026-12-22"), shares.enabled - LinkShare.Transcript)
        assertEquals("library", specs.last().kind)
        assertTrue(specs.none { it.kind == "transcript" })
    }

    @Test fun idleDeadlineAndAbsoluteLimit() {
        val gate = state.opening!!
        assertFalse(state.permits("a", 30 * MINUTE, shares))
        val extended = gate.renewAfterUse(25 * MINUTE)
        assertEquals(55 * MINUTE, extended.until)
        assertEquals(120 * MINUTE, extended.renewAfterUse(50 * MINUTE).renewAfterUse(75 * MINUTE).renewAfterUse(100 * MINUTE).until)
    }

    @Test fun openingSurvivesRestartOnlyWhileValid() {
        val gate = opening(0, "a")
        val saved = org.json.JSONObject(gate.json().toString())
        assertEquals(gate, restorable(saved, listOf(link), 29 * MINUTE))
        assertNull("过期要重新问", restorable(saved, listOf(link), 30 * MINUTE))
        assertNull("连接已断开", restorable(saved, emptyList(), 1))
        assertNull(restorable(org.json.JSONObject(gate.copy(until = 500 * MINUTE).json().toString()), listOf(link), 1))
        assertEquals(null, restorable(org.json.JSONObject(opening(0, null).json().toString()), listOf(link), 1)!!.linkId)
        assertNull(restorable(null, listOf(link), 1))
    }

    @Test fun revokedOrOtherLinkNeverGetsOldJob() {
        assertTrue(state.permits("a", 1, shares))
        assertFalse(state.copy(links = emptyList()).permits("a", 1, shares))
        assertFalse(state.copy(opening = opening(0, "b")).permits("a", 1, shares))
        assertFalse(state.copy(opening = null).permits("a", 1, shares))
    }
}
