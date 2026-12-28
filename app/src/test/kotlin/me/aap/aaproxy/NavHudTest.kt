package me.aap.aaproxy

import me.aap.aaproxy.proto.NavEvents.NavigationDistance
import me.aap.aaproxy.proto.NavEvents.NavigationDistance.DistanceUnits
import me.aap.aaproxy.proto.NavEvents.NavigationManeuver.NavigationType
import me.aap.aaproxy.proto.NavEvents.NavigationNextTurnDistanceEvent
import me.aap.aaproxy.proto.NavEvents.NavigationNextTurnEvent
import me.aap.aaproxy.proto.NavEvents.NavigationStepDistance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class NavHudTest {
	private val turn =
		Turn.Legacy(
			NavigationNextTurnEvent
				.newBuilder()
				.setRoad("Str. Test")
				.setEvent(NavigationNextTurnEvent.NextTurnEnum.TURN_VALUE)
				.setTurnSide(NavigationNextTurnEvent.TurnSide.LEFT_VALUE)
				.build()
		)

	private fun progress(meters: Int?, seconds: Int?) = Progress.Legacy(
		NavigationNextTurnDistanceEvent
			.newBuilder()
			.apply {
				meters?.let(::setDistanceMeters)
				seconds?.let(::setTimeToTurnSeconds)
			}.build()
	)

	private fun displayed(value: String, unit: Int) = Progress.Modern(
		NavigationStepDistance
			.newBuilder()
			.setDistance(
				NavigationDistance.newBuilder().setMeters(300).setDisplayValue(value).setDisplayUnits(unit)
			)
			.build()
	)

	private fun show(p: Progress?, rerouting: Boolean = false, t: Turn? = turn) = hint(Guidance(rerouting, t, p, null))

	@Test
	fun shownNearTheManeuver() {
		assertNotNull(show(progress(500, null)))
		assertNull(show(progress(501, null)))
		// At speed earlier, by time
		assertNotNull(show(progress(1800, 60)))
		assertNull(show(progress(1800, 61)))
		// Stopped: a long time, but near
		assertNotNull(show(progress(100, 900)))
		// 0 s far away is no time at all
		assertNull(show(progress(1800, 0)))
	}

	@Test
	fun nothingToShow() {
		assertNull(show(null))
		assertNull(show(progress(100, 10), t = null))
		assertNull(show(progress(100, 10), rerouting = true))
		assertNull(show(progress(null, 10)))
	}

	/** The start of the route: the way without a distance. */
	@Test
	fun departure() {
		val e = NavigationNextTurnEvent.newBuilder().setEvent(NavigationNextTurnEvent.NextTurnEnum.DEPART_VALUE)
		assertNull(show(progress(0, 0), t = Turn.Legacy(e.build())))
		val t = Turn.Legacy(e.setRoad("Str. Test").build())
		val way = Hint(NavigationType.DEPART_VALUE, null, null, 0, "Str. Test")
		assertEquals(way, show(progress(0, 0), t = t))
		assertEquals(way, show(null, t = t))
		assertNull(show(null, rerouting = true, t = t))
	}

	/** The distance as the phone rounds it, in its unit; else from the meters. */
	@Test
	fun distance() {
		val left = NavigationType.TURN_NORMAL_LEFT_VALUE
		val feet = DistanceUnits.FEET_VALUE
		assertEquals(Hint(left, null, 950.0, feet, "Str. Test"), show(displayed("950", feet)))
		assertEquals(0.2, show(displayed("0,2", DistanceUnits.MILES_P1_VALUE))!!.distance!!, 0.0)
		assertEquals(Hint(left, null, 300.0, DistanceUnits.METERS_VALUE, "Str. Test"), show(displayed("?", feet)))
		assertEquals(
			Hint(left, null, 1.8, DistanceUnits.KILOMETERS_P1_VALUE, "Str. Test"),
			show(progress(1800, 50))
		)
	}

	@Test
	fun turnAngles() {
		assertEquals(-45, turnAngle(NavigationType.KEEP_LEFT_VALUE))
		assertEquals(90, turnAngle(NavigationType.TURN_NORMAL_RIGHT_VALUE))
		assertEquals(-135, turnAngle(NavigationType.ON_RAMP_SHARP_LEFT_VALUE))
		assertEquals(180, turnAngle(NavigationType.ON_RAMP_U_TURN_RIGHT_VALUE))
		assertEquals(0, turnAngle(NavigationType.STRAIGHT_VALUE))
		// Every sided maneuver has its mirror
		for (t in NavigationType.KEEP_LEFT_VALUE..NavigationType.MERGE_RIGHT_VALUE step 2) {
			assertEquals(turnAngle(t + 1)!!, -turnAngle(t)!!)
		}
		// Never a direction for what has none
		for (t in listOf(0, 30, 35, 37, 39, 46, 12345)) assertNull(turnAngle(t))
	}
}
