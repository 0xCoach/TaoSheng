package app.resound.official

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class AndroidRunNamesTest {
    @Test fun keepsNameAtThatTimeAndDropsOldest() {
        val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("names", Context.MODE_PRIVATE)
        val names = AndroidRunNames(prefs)
        names.remember("first", "旧名")
        repeat(3) { names.remember("second", "新名") }
        assertEquals("旧名", names.lookup("first"))
        repeat(1023) { names.remember("run-$it", "名$it") }
        assertNull(names.lookup("first"))
        assertEquals("新名", names.lookup("second"))
        assertEquals("名1022", AndroidRunNames(prefs).lookup("run-1022"))
        assertEquals(1024, prefs.all.keys.count { it.startsWith("name:") })
    }
}
