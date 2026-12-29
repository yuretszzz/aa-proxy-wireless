package me.aap.aaproxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

private const val FERMATA = "me.aap.fermata.companion"
private const val MAPS = "com.google.android.apps.maps"

class NavHudTest {
	@Test
	fun nothingStopsTheHint() {
		assertNull(hintBlocked(false, null, null, null))
		assertNull(hintBlocked(false, null, null, MAPS))
		assertNull(hintBlocked(false, null, setOf(FERMATA), FERMATA))
		// The app on the car screen is not known yet: the filter stops nothing
		assertNull(hintBlocked(false, null, setOf(FERMATA), null))
	}

	@Test
	fun theReasonIsNamed() {
		assertEquals("$MAPS on the car screen is not a chosen app", hintBlocked(false, null, setOf(FERMATA), MAPS))
		assertEquals("$FERMATA draws them", hintBlocked(false, FERMATA, setOf(FERMATA), MAPS))
		// The setting comes first: with it on, nothing else makes the proxy draw
		assertEquals(
			"\"Only in apps that draw hints themselves\" is on",
			hintBlocked(true, FERMATA, setOf(FERMATA), MAPS)
		)
	}
}
