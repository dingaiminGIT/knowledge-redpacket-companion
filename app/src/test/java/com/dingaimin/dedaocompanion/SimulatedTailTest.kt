package com.dingaimin.dedaocompanion

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** JVM-only playhead for synthetic courses. Deliberately no Android controller or intent. */
private class FakePlayer(val duration: Long) {
    var position = 0L
    var playing = false
    fun seekForTest(offset: Long) {
        if (duration <= 8000 || offset !in setOf(7000L, 180000L)) return
        position = (duration - offset).coerceAtLeast(0)
        playing = true
    }
}

class SimulatedTailTest {
    @Test fun onlySyntheticPlayheadCanJump() {
        val fake = FakePlayer(713000)
        fake.seekForTest(7000)
        assertTrue(fake.playing)
        assertEquals(706000L, fake.position)
        fake.seekForTest(180000)
        assertEquals(533000L, fake.position)
        assertFalse(FakePlayer(1000).apply { seekForTest(7000) }.playing)
    }

    @Test fun noDailySeekOrTestDispatcher() {
        val sources = File("src/main").walkTopDown().filter { it.extension in setOf("kt","java") }.toList()
        assertTrue(sources.any { it.name == "MainActivity.kt" })
        sources.forEach { file ->
            val source = file.readText()
            for (command in listOf("seek_near_end", "seek_last_three_minutes", "test_click", ".seekTo("))
                assertFalse(file.name, command in source)
        }
    }
}
