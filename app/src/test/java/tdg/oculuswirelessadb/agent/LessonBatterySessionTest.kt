package tdg.oculuswirelessadb.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LessonBatterySessionTest {
    @Test fun activeOnlyAndBoundaries() {
        LessonBatterySession.clear()
        try {
            LessonBatterySession.event("A", "open", 1L)
            assertNull(LessonBatterySession.current())
            LessonBatterySession.event("A", "active", 2L)
            LessonBatterySession.event("A", "active", 3L)
            assertEquals(2L, LessonBatterySession.current().start)
            LessonBatterySession.event("A", "paused", 4L)
            assertNull(LessonBatterySession.current())
            LessonBatterySession.event("B", "active", 5L)
            LessonBatterySession.event("A", "closed", 6L)
            assertEquals("B", LessonBatterySession.current().name)
            LessonBatterySession.event("B", "closed", 7L)
            assertNull(LessonBatterySession.current())
        } finally {
            LessonBatterySession.clear()
        }
    }
}
