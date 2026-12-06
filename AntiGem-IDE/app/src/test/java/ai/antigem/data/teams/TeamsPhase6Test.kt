package ai.antigem.data.teams

import ai.antigem.data.teams.tasks.TaskEngine
import ai.antigem.data.teams.timers.RoutineSchedule
import ai.antigem.data.teams.timers.Routines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class TeamsPhase6Test {
    /** Friday 4 Dec 2026, 10:30 local time. */
    private val fri1030 = at(2026, 12, 4, 10, 30)

    private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int) = Calendar.getInstance().apply { clear(); set(y, mo - 1, d, h, mi) }.timeInMillis

    @Test fun specsRoundTripAndNextRuns() {
        listOf("daily 09:00", "weekdays 09:00", "weekly mon,thu 09:00", "every 3h", "once 2026-12-06 09:00").forEach {
            assertEquals(it, RoutineSchedule.format(RoutineSchedule.parse(it)!!))
        }
        assertNull(RoutineSchedule.parse("every 0h"))
        assertNull(RoutineSchedule.parse("daily 25:00"))
        // daily 09:00 after Fri 10:30 → Sat 09:00; weekdays → Mon 09:00; weekly mon,thu → Mon 09:00
        assertEquals(at(2026, 12, 5, 9, 0), RoutineSchedule.next(RoutineSchedule.parse("daily 09:00")!!, fri1030))
        assertEquals(at(2026, 12, 7, 9, 0), RoutineSchedule.next(RoutineSchedule.parse("weekdays 09:00")!!, fri1030))
        assertEquals(at(2026, 12, 7, 9, 0), RoutineSchedule.next(RoutineSchedule.parse("weekly mon,thu 09:00")!!, fri1030))
        assertEquals(at(2026, 12, 4, 11, 0), RoutineSchedule.next(RoutineSchedule.parse("daily 11:00")!!, fri1030))
        assertEquals(fri1030 + 3 * 3_600_000L, RoutineSchedule.next(RoutineSchedule.parse("every 3h")!!, fri1030))
        assertEquals(at(2026, 12, 6, 9, 0), RoutineSchedule.next(RoutineSchedule.parse("once 2026-12-06 09:00")!!, fri1030))
        assertNull(RoutineSchedule.next(RoutineSchedule.parse("once 2026-12-03 09:00")!!, fri1030))
    }

    @Test fun membersWords() {
        val w = { s: String -> RoutineSchedule.fromWords(s, fri1030) }
        assertEquals("weekdays 09:00", w("every weekday 9:00"))
        assertEquals("weekdays 09:00", w("Every weekday at 9am"))
        assertEquals("daily 18:30", w("every day 18:30"))
        assertEquals("daily 08:00", w("daily 8"))
        assertEquals("weekly mon,thu 09:00", w("every Monday and Thursday at 9"))
        assertEquals("weekly tue 21:00", w("every tues 9pm"))
        assertEquals("every 3h", w("every 3 hours"))
        assertEquals("every 1h", w("every hour"))
        assertEquals("once 2026-12-05 09:00", w("tomorrow 9:00"))
        assertEquals("once 2026-12-04 12:30", w("in 2h"))
        assertEquals("once 2026-12-04 11:00", w("in 30 min"))
        assertEquals("once 2026-12-11 09:00", w("friday 9:00"))
        assertEquals("once 2026-12-04 17:00", w("at 17:00"))
        assertEquals("once 2026-12-05 08:00", w("at 8:00"))
        assertEquals("daily 07:00", w("daily 07:00"))
        assertNull(w("every month"))
        assertNull(w("soon"))
    }

    @Test fun nothingNewAndQa() {
        assertTrue(Routines.isNothingNew("NOTHING NEW"))
        assertTrue(Routines.isNothingNew(" nothing new. "))
        assertTrue(Routines.isNothingNew("**NOTHING NEW**"))
        assertFalse(Routines.isNothingNew("Nothing new in the repo, but 2 issues opened"))
        val qa = TaskEngine.qaLine(TaskEngine.qaLine("", "Lin asks: which ticket?"), "The user answered (their own words): none,\nfinish")
        assertEquals("Lin asks: which ticket?\nThe user answered (their own words): none, finish", qa)
    }
}
