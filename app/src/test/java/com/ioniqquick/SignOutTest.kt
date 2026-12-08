package com.ioniqquick

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SignOutTest {
    private val mine = Departure(id = "a", vehicleVin = "VIN1")
    private val demoOne = Departure(id = "d", vehicleVin = "DEMO")
    private val signedInState = QuickState(loggedIn = true, departures = listOf(mine),
        evidence = mapOf("VIN1" to DriveEvidence(odometer = 1000)))

    @Test fun departuresSurviveSigningOutAndBackIn() {
        val out = signedOut(signedInState)
        assertFalse(out.loggedIn)
        assertEquals(listOf(mine), out.departures)
        assertEquals(1000, out.evidence["VIN1"]?.odometer)
        val back = signedIn(out, setOf("VIN1"), demo = false)
        assertTrue(back.loggedIn)
        assertEquals(listOf(mine), back.departures)
    }

    @Test fun anotherAccountDoesNotInheritDepartures() {
        val other = signedIn(signedOut(signedInState), setOf("VIN2"), demo = false)
        assertTrue(other.departures.isEmpty())
    }

    @Test fun demoSetsDeparturesAsideAndGivesThemBack() {
        val demo = signedIn(signedOut(signedInState), setOf("DEMO"), demo = true)
        assertTrue(demo.departures.isEmpty())
        val withDemoDeparture = demo.copy(departures = listOf(demoOne))
        val out = signedOut(withDemoDeparture)
        assertEquals(listOf(mine), out.departures)
        assertTrue(out.setAside.isEmpty())
        assertEquals(listOf(mine), signedIn(out, setOf("VIN1"), demo = false).departures)
    }

    @Test fun signingInStraightFromDemoRestoresTheAccountsDepartures() {
        val demo = signedIn(signedOut(signedInState), setOf("DEMO"), demo = true).copy(departures = listOf(demoOne))
        assertEquals(listOf(mine), signedIn(demo, setOf("VIN1"), demo = false).departures)
    }
}
