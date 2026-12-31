package io.github.zapretkvn.android.vpn.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A changed setting asks before it cuts a call or a download. The speeds are those of the field: a voice call 6 KB/s each way, the app's own checks 1 KB/s. */
class SettingRestartTest {
    private val restarts = mutableListOf<String>()
    private val setting = SettingRestart { restarts += it }
    private var now = 1_000_000L
    private var total = 0L

    private fun run(seconds: Int, bytesPerSecond: Long, session: Long = 1) = repeat(seconds) {
        now += 1000
        total += bytesPerSecond
        setting.onTraffic(session, now, total)
    }

    @Test
    fun `nothing goes through and the setting is applied at once without a word`() {
        run(70, 1_000)
        setting.setting("Смена маскировки", now)
        assertEquals(listOf("Смена маскировки"), restarts)
        assertNull(setting.question.value)
    }

    @Test
    fun `a call asks and several settings are one question and one start`() {
        run(70, 12_000)
        setting.onTalk(now)
        setting.setting("Смена маскировки", now)
        setting.setting("Изменение маршрутизации", now)
        assertTrue(restarts.isEmpty())
        assertEquals(SettingRestart.Question("Смена маскировки", call = true), setting.question.value)
        assertTrue(SettingRestart.text(setting.question.value!!).startsWith("Похоже, у вас идёт звонок. Сейчас через VPN идут данные."))
        setting.applyLater()
        assertTrue(setting.waiting.value)
        run(120, 12_000)
        assertTrue("the call goes on", restarts.isEmpty())
        setting.setting("Смена режима DNS", now)
        assertNull("the wait covers it", setting.question.value)
        run(61, 500)
        assertEquals(listOf("Смена маскировки"), restarts)
        assertFalse(setting.waiting.value)
    }

    @Test
    fun `now is now also after the choice to wait`() {
        run(30, 50_000)   // a download, and less than a minute of the session is known
        setting.setting("Смена MTU для скрытия VPN", now)
        assertEquals(false, setting.question.value?.call)
        setting.applyLater()
        setting.applyNow()
        assertEquals(listOf("Смена MTU для скрытия VPN"), restarts)
        run(120, 0)
        assertEquals("once", 1, restarts.size)
    }

    @Test
    fun `the app's own wish waits without a question and a new session has every setting`() {
        run(70, 12_000)
        setting.whenQuiet("Подписка обновлена пользователем", now)
        assertNull(setting.question.value)
        assertFalse(setting.waiting.value)
        run(20, 100, session = 2)
        run(100, 100, session = 2)
        assertTrue("the session began again meanwhile", restarts.isEmpty())
    }

    @Test
    fun `a gap with the screen off is known by the counters`() {
        run(70, 12_000)
        setting.setting("Смена маскировки", now)
        setting.applyLater()
        now += 600_000
        total += 90_000
        setting.onTraffic(1, now, total)
        assertEquals(listOf("Смена маскировки"), restarts)
    }
}
