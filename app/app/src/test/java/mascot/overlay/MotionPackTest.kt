package mascot.overlay

import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MotionPackTest {
    @get:Rule val temporary = TemporaryFolder()

    private val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private val json = """
        {
          "url": "https://example.org/assets.zip",
          "zipSize": 10,
          "zipSha256": "$hash",
          "files": [{"name": "anim_browser_read", "file": "anim_browser_read.webp",
                     "size": 3, "sha256": "$hash", "offset": 7}]
        }
    """.trimIndent()

    private fun pack() = MotionPack.fromJson(temporary.root, json)

    @Test fun parsesManifestAndClassifiesPackAndCore() {
        val pack = pack()
        val manifest = checkNotNull(pack.downloadManifest())
        assertEquals("https://example.org/assets.zip", manifest.url.toString())
        assertEquals(10L, manifest.zipSize)
        assertEquals(hash, manifest.zipSha256)
        assertEquals(MotionPack.Entry("anim_browser_read", "anim_browser_read.webp", 3, hash, 7), manifest.files.single())
        assertTrue(pack.isPackName("anim_browser_read"))
        assertFalse(pack.isPackName("anim_idle_main"))
        assertNull(pack.fileFor("anim_idle_main"))
    }

    @Test fun rejectsOutOfBoundsRangeAndUnsafePath() {
        assertThrows(IllegalArgumentException::class.java) {
            MotionPack.fromJson(temporary.root, json.replace("\"offset\": 7", "\"offset\": 8"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            MotionPack.fromJson(temporary.root, json.replace("anim_browser_read.webp", "../anim_browser_read.webp"))
        }
    }

    @Test fun availabilityRequiresInstalledFileWithExactSize() {
        val pack = pack()
        val name = "anim_browser_read"
        val file = checkNotNull(pack.fileFor(name))
        assertEquals(File(temporary.root, "anim_browser_read.webp"), file)
        assertFalse(pack.isAvailable(name))
        partFor(file).writeText("ab")
        assertFalse(pack.isAvailable(name))
        assertEquals(MotionPack.Progress(1, 0, 1), pack.progress())
        file.writeText("abcd")
        assertFalse(pack.isAvailable(name))
        file.writeText("abc")
        assertTrue(pack.isAvailable(name))
        assertEquals(MotionPack.Progress(1, 1, 0), pack.progress())
    }

    @Test fun sameSizeReplacementWithDifferentBytesIsNotAvailable() {
        val pack = pack()
        val name = "anim_browser_read"
        val file = checkNotNull(pack.fileFor(name))
        // Same size as the manifest entry (3 bytes) but different bytes:
        // size-only判定 would have accepted this stale file.
        file.writeText("xyz")
        assertFalse(pack.isAvailable(name))
        assertFalse(pack.isVerified(name))
        assertEquals(MotionPack.Progress(1, 0, 3), pack.progress())
        // (no .part file in this test, so all 3 bytes remain to download)
        // Replacing with the correct bytes (new mtime) becomes available.
        file.writeText("abc")
        assertTrue(file.setLastModified(file.lastModified() + 2_000))
        assertTrue(pack.isAvailable(name))
        assertTrue(pack.isVerified(name))
    }

    @Test fun verifiedRecordPersistsAndSameSizeSwapAfterVerifyIsDetected() {
        val name = "anim_browser_read"
        val first = pack()
        val file = checkNotNull(first.fileFor(name))
        file.writeText("abc")
        assertTrue(first.isAvailable(name))
        assertTrue(File(temporary.root, ".verified.json").isFile)

        // A fresh instance trusts the persisted record without re-hashing.
        val second = pack()
        assertTrue(second.isVerified(name))
        assertTrue(second.isAvailable(name))

        // Same-size swap after verification: mtime changes, record no longer
        // matches, and the hash check rejects the stale bytes.
        file.writeText("xyz")
        assertTrue(file.setLastModified(file.lastModified() + 2_000))
        assertFalse(second.isVerified(name))
        assertFalse(second.isAvailable(name))

        // markVerified (the downloader path) records the installed file.
        file.writeText("abc")
        assertTrue(file.setLastModified(file.lastModified() + 2_000))
        second.markVerified(name)
        assertTrue(second.isVerified(name))
        assertTrue(pack().isAvailable(name))
    }

    @Test fun selectionRechecksAvailabilityAndFallsBackToIdle() {
        val pack = pack()
        fun eligible(pool: List<String>) = availableMotions(pool, "anim_idle_main") { name ->
            !pack.isPackName(name) || pack.isAvailable(name)
        }
        val name = "anim_browser_read"
        assertEquals(listOf("anim_idle_main"), eligible(listOf(name)))
        assertEquals(listOf("anim_idle_main"), eligible(listOf(name, "anim_idle_main")))
        checkNotNull(pack.fileFor(name)).writeText("abc")
        assertEquals(listOf(name), eligible(listOf(name)))
        assertEquals(listOf(name, "anim_idle_main"), eligible(listOf(name, "anim_idle_main")))
    }

    @Test fun hashVerificationChecksBothSizeAndBytes() {
        val entry = checkNotNull(pack().downloadManifest()).files.single()
        val file = temporary.newFile()
        file.writeText("ab")
        assertFalse(verifyMotion(file, entry))
        file.writeText("xyz")
        assertFalse(verifyMotion(file, entry))
        file.writeText("abc")
        assertTrue(verifyMotion(file, entry))
    }

    @Test fun partialCanResumeOrBeReset() {
        val part = partFor(File(temporary.root, "motion.webp"))
        assertEquals("motion.webp.part", part.name)
        assertEquals(0L, preparePartial(part, 3))
        part.writeText("ab")
        assertEquals(2L, preparePartial(part, 3))
        part.appendText("c")
        assertEquals(3L, preparePartial(part, 3))
        part.appendText("d")
        assertEquals(0L, preparePartial(part, 3))
        assertFalse(part.exists())
    }

    @Test fun truncatedRangeKeepsResumeBytesAndOverlongRangeCannotCompletePart() {
        val part = partFor(File(temporary.root, "motion.webp"))
        assertThrows(IOException::class.java) {
            part.outputStream().use { copyMotionRange("ab".byteInputStream(), it, 3) {} }
        }
        assertEquals(2L, preparePartial(part, 3))
        assertThrows(IOException::class.java) {
            part.appendRangeForTest("cd")
        }
        assertEquals("ab", part.readText())
        part.appendRangeForTest("c")
        assertEquals("abc", part.readText())
    }

    private fun File.appendRangeForTest(bytes: String) {
        java.io.FileOutputStream(this, true).use { copyMotionRange(bytes.byteInputStream(), it, 1) {} }
    }
}
