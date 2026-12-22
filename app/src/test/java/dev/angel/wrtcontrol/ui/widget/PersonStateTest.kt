package dev.angel.wrtcontrol.ui.widget

import dev.angel.wrtcontrol.parental.Pause
import dev.angel.wrtcontrol.parental.Profile
import dev.angel.wrtcontrol.parental.Schedule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.LocalTime

class PersonStateTest {

    /** Las 20:00 en el router, sea la hora que sea en el teléfono. */
    private val router = LocalDateTime.of(2026, 11, 4, 20, 0)
    private val night = Schedule("n", DayOfWeek.entries.toSet(), LocalTime.of(21, 0), LocalTime.of(7, 0))
    private val juan = Profile("j1", "Juan", listOf("AA:BB:CC:DD:EE:01"))

    private fun Profile.at(time: LocalDateTime = router) = personState(time, NOW)

    @Test
    fun `cada estado con la hora a la que cambia solo`() {
        assertEquals(PersonState("Juan", PersonAccess.Allowed, null, NOW), juan.at())
        assertEquals(PersonState("Juan", PersonAccess.Allowed, NOW + HOUR, NOW), juan.copy(schedules = listOf(night)).at())
        assertEquals(PersonState("Juan", PersonAccess.Paused, null, NOW), juan.copy(pause = Pause.Indefinite).at())
        assertEquals(PersonState("Juan", PersonAccess.Paused, NOW + 2 * HOUR, NOW), juan.copy(pause = Pause.Until(router.plusHours(2))).at())
        assertEquals(PersonAccess.NoDevices, juan.copy(macs = emptyList()).at().access)
        val late = juan.copy(schedules = listOf(night)).at(router.plusHours(2))
        assertEquals(PersonState("Juan", PersonAccess.Blocked, NOW + 9 * HOUR, NOW), late)
        val extra = juan.copy(schedules = listOf(night), extraUntil = router.plusHours(3)).at(router.plusHours(2))
        assertEquals(PersonState("Juan", PersonAccess.ExtraTime, NOW + HOUR, NOW), extra)
    }

    @Test
    fun `pasada la hora de cambiar ya no se da por bueno`() {
        val person = juan.copy(pause = Pause.Until(router.plusMinutes(30))).at()
        val state = WidgetState(people = mapOf("j1" to person))
        assertTrue(state.current(person, NOW + HOUR / 2 - 1))
        assertFalse(state.current(person, NOW + HOUR / 2))
        assertFalse(state.copy(failed = true).current(person, NOW))
        assertFalse(state.current(juan.at(), NOW + HOUR + 1))
    }

    @Test
    fun `un cambio que se quedo colgado deja volver a tocar`() {
        val state = WidgetState(changes = mapOf("j1" to WidgetChange(pausing = true, at = NOW)))
        assertEquals(true, state.changing("j1", NOW + 60_000)?.pausing)
        assertNull(state.changing("j1", NOW + HOUR))
        assertNull(state.changing("otra", NOW))
    }

    private companion object {
        const val NOW = 1_800_000_000_000L
        const val HOUR = 3_600_000L
    }
}
