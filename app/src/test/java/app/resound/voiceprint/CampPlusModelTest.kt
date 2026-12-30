package app.resound.voiceprint

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

class CampPlusModelTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun verifiedCopyIsReusedAndDamageOfTheSameLengthIsRepaired() {
        val asset = File("src/main/assets", CampPlusModel.ASSET)
        var opens = 0
        fun load() = CampPlusModel.file(folder.root) { opens++; asset.inputStream() }
        val file = load()
        assertEquals(file, load())
        assertEquals(1, opens)
        RandomAccessFile(file, "rw").use {
            val changed = it.readUnsignedByte() xor 1
            it.seek(0)
            it.writeByte(changed)
        }
        assertEquals(file, load())
        assertEquals(2, opens)
        assertEquals(file, load())
        assertEquals(2, opens)
    }

    @Test fun incompleteAssetIsNeverPublished() {
        assertThrows(IllegalStateException::class.java) {
            CampPlusModel.file(folder.root) { byteArrayOf(1, 2, 3).inputStream() }
        }
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }
}
