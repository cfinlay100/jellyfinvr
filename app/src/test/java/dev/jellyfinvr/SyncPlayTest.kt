package dev.jellyfinvr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** SyncPlay's message parsing, clock and group state machine, against a scripted player. */
class SyncPlayTest {
    private class Player : SyncPlayer {
        override var itemId: String? = null
        val actions = mutableListOf<String>()
        override fun pause() { actions += "pause" }
        override fun resume() { actions += "resume" }
        override fun seekTo(positionMs: Long) { actions += "seek $positionMs" }
        override fun open(itemId: String, startMs: Long) { actions += "open $itemId $startMs" }
    }

    private val group = "f4faf129e15c4ef79fddace6c6bb101d"
    private val film = "ed68012c357409210cc5d316fb9c93b6"
    private val other = "a1b2c3d4e5f60718293a4b5c6d7e8f90"
    private val entry = "0ba08e58d06a493abe2acbf3037d6141"
    private var now = 1_000_000L
    private val player = Player()
    private val sent = mutableListOf<SyncRequest>()
    private val notices = mutableListOf<String>()
    private val session = SyncSession(player, { sent += it }, { now }, { notices += it })

    private fun at(ms: Long) = Instant.ofEpochMilli(ms).toString()

    // Shapes captured from a Jellyfin 12.4 server.
    private fun joined(state: String) = SyncMessages.parse("""{"MessageType":"SyncPlayGroupUpdate","Data":{"GroupId":"$group",
        "Type":"GroupJoined","Data":{"GroupId":"$group","GroupName":"tester's group","State":"$state","Participants":["tester"],
        "LastUpdatedAt":"2026-12-17T02:22:47.4937125Z"}}}""")!!

    private fun queue(item: String, startMs: Long, reason: String = "NewPlaylist", playlistItem: String = entry) =
        SyncMessages.parse("""{"MessageType":"SyncPlayGroupUpdate","Data":{"GroupId":"$group","Type":"PlayQueue","Data":{
        "Reason":"$reason","LastUpdate":"2026-12-17T02:22:48.7814385Z","Playlist":[{"ItemId":"$item","PlaylistItemId":"$playlistItem"}],
        "PlayingItemIndex":0,"StartPositionTicks":${startMs * 10_000},"IsPlaying":false,"ShuffleMode":"Sorted","RepeatMode":"RepeatNone"}}}""")!!

    private fun command(kind: String, whenMs: Long, positionMs: Long, playlistItem: String = entry, groupId: String = group) =
        SyncMessages.parse("""{"MessageType":"SyncPlayCommand","Data":{"GroupId":"$groupId","PlaylistItemId":"$playlistItem",
        "When":"${at(whenMs)}","PositionTicks":${positionMs * 10_000},"Command":"$kind","EmittedAt":"${at(whenMs - 1000)}"}}""")!!

    private fun state(value: String) = SyncMessages.parse(
        """{"MessageType":"SyncPlayGroupUpdate","Data":{"GroupId":"$group","Type":"StateUpdate","Data":{"State":"$value","Reason":"x"}}}""")!!

    /** In a group, playing [film], loaded and ready at [positionMs]. */
    private fun readyAt(positionMs: Long) {
        player.itemId = film
        session.begin(offer = false)
        session.onMessage(joined("Waiting"))
        session.onMessage(queue(film, positionMs))
        session.onTime(positionMs, true)
        player.actions.clear()
        sent.clear()
    }

    @Test fun parsesServerMessagesAndIgnoresTheRest() {
        val update = joined("Idle") as SyncMessage.Joined
        assertEquals(SyncGroup(group, "tester's group", listOf("tester"), "Idle"), update.group)
        val list = queue(film, 60_000) as SyncMessage.Queue
        assertEquals(SyncEntry(film, entry), list.current)
        assertEquals(60_000L, list.startMs)
        val pause = command("Pause", 5_000, 1_475) as SyncMessage.Command
        assertEquals(SyncMessage.Kind.PAUSE, pause.kind)
        assertEquals(1_475L, pause.positionMs)
        assertEquals(5_000L, pause.whenMs)
        // Seven fractional digits, as .NET sends them.
        assertEquals(Instant.parse("2026-12-17T02:23:16.062Z").toEpochMilli(),
            SyncMessages.time("2026-12-17T02:23:16.0622116Z"))
        assertEquals(SyncMessage.KeepAlive(60), SyncMessages.parse("""{"MessageType":"ForceKeepAlive","Data":60}"""))
        assertEquals(SyncMessage.Left("GroupLeft"), SyncMessages.parse("""{"MessageType":"SyncPlayGroupUpdate","Data":{
            "GroupId":"$group","Data":"4f180708-f8a0-4473-a281-717e352ba11a","Type":"GroupLeft"}}"""))
        assertEquals(SyncMessage.Member("tester", false), SyncMessages.parse("""{"MessageType":"SyncPlayGroupUpdate",
            "Data":{"GroupId":"$group","Data":"tester\u0007","Type":"UserLeft"}}"""))
        assertNull(SyncMessages.parse("""{"MessageType":"Play","Data":{}}"""))
        assertNull(SyncMessages.parse("not json"))
        assertNull(SyncMessages.parse("""{"MessageType":"SyncPlayCommand","Data":{"GroupId":"x","Command":"Pause"}}"""))
        // The empty GUID is "no entry", not an id.
        assertNull(SyncMessages.id("00000000000000000000000000000000"))
        assertEquals(group, SyncMessages.id("F4FAF129-E15C-4EF7-9FDD-ACE6C6BB101D"))
    }

    @Test fun clockTrustsTheShortestRoundTrip() {
        val clock = SyncClock()
        assertEquals(0L, clock.offsetMs)
        // Server is 5 s ahead; 40 ms each way.
        clock.add(sentMs = 1_000, serverReceivedMs = 6_040, serverSentMs = 6_041, receivedMs = 1_081)
        // A slow, lopsided round trip that would suggest a different offset.
        clock.add(sentMs = 2_000, serverReceivedMs = 7_400, serverSentMs = 7_400, receivedMs = 2_500)
        assertEquals(5_000L, clock.offsetMs)
        assertEquals(80L, clock.delayMs)
        // Impossible samples are dropped.
        clock.add(sentMs = 3_000, serverReceivedMs = 0, serverSentMs = 0, receivedMs = 2_000)
        assertEquals(80L, clock.delayMs)
    }

    @Test fun creatingAGroupOffersTheTitleAlreadyPlaying() {
        player.itemId = film
        session.onTime(10_000, false) // Not in a group yet: only remembered.
        assertEquals(emptyList<String>(), player.actions)
        session.begin(offer = true)
        session.onMessage(joined("Idle"))
        assertEquals(listOf<SyncRequest>(SyncRequest.NewQueue(film, 10_000)), sent)
        assertTrue(session.active)
        // The server's own Stop on a new, empty group must not stop the film.
        session.onMessage(command("Stop", now, 0, playlistItem = "00000000000000000000000000000000"))
        assertEquals(emptyList<String>(), player.actions)
        // The queue comes back with this title: hold it, then report ready with the queue entry.
        session.onMessage(queue(film, 10_000))
        assertEquals(listOf("pause"), player.actions)
        session.onTime(10_200, true)
        assertEquals(SyncRequest.Ready(now, 10_200, false, entry), sent.last())
    }

    @Test fun joiningAGroupOpensItsTitleAndWaitsUntilLoaded() {
        player.itemId = other
        session.begin(offer = true)
        session.onMessage(joined("Waiting"))
        assertTrue(sent.isEmpty())
        session.onMessage(queue(film, 90_000))
        assertEquals(listOf("open $film 90000"), player.actions)
        // The old title still ticks while the group's title opens.
        session.onTime(5_000, false)
        assertTrue(sent.isEmpty())
        player.itemId = film
        // The new engine starts playing as it loads; it is held at once.
        session.onTime(90_100, false)
        assertEquals(listOf("open $film 90000", "pause"), player.actions)
        assertEquals(listOf<SyncRequest>(SyncRequest.Ready(now, 90_100, false, entry)), sent)
    }

    @Test fun readyIsSentAfterATimeoutWhenThePlayerNeverGetsThere() {
        player.itemId = film
        session.onMessage(joined("Waiting"))
        session.onMessage(queue(film, 90_000))
        session.onTime(0, true)
        assertTrue(sent.isEmpty())
        now += 8_000
        session.onTime(0, true)
        assertEquals(listOf<SyncRequest>(SyncRequest.Ready(now, 0, false, entry)), sent)
    }

    @Test fun everyoneStartsTogetherAtTheServersMoment() {
        readyAt(30_000)
        // Server clock is 2 s ahead of ours; the server starts the group 1 s from now.
        session.clockOffsetMs = 2_000
        session.onMessage(command("Unpause", now + 3_000, 30_000))
        assertTrue(session.starting)
        session.tick()
        now += 900
        session.tick()
        assertEquals(emptyList<String>(), player.actions)
        now += 150
        session.tick()
        // 50 ms late is within tolerance: no seek, just play.
        assertEquals(listOf("resume"), player.actions)
        assertFalse(session.starting)
    }

    @Test fun aLateStartCatchesUpWithTheGroup() {
        readyAt(30_000)
        session.onMessage(command("Unpause", now - 3_000, 30_000))
        assertEquals(listOf("seek 33000", "resume"), player.actions)
    }

    @Test fun pauseAndSeekCommandsMoveThePlayerAndSeekReportsReady() {
        readyAt(30_000)
        session.onMessage(command("Unpause", now, 30_000))
        session.onTime(40_000, false)
        player.actions.clear()
        session.onMessage(command("Pause", now, 41_000))
        assertEquals(listOf("pause", "seek 41000"), player.actions)
        player.actions.clear()
        session.onTime(41_000, true)
        session.onMessage(command("Seek", now, 600_000))
        assertEquals(listOf("seek 600000"), player.actions)
        session.onTime(41_000, true) // The seek hasn't landed yet.
        assertTrue(sent.isEmpty())
        session.onTime(600_050, true)
        assertEquals(listOf<SyncRequest>(SyncRequest.Ready(now, 600_050, false, entry)), sent)
    }

    @Test fun driftIsCorrectedWhileTheGroupPlays() {
        readyAt(0)
        session.onMessage(command("Unpause", now, 0))
        player.actions.clear()
        now += 10_000
        session.onTime(10_100, false) // In step.
        assertEquals(emptyList<String>(), player.actions)
        now += 1_000
        session.onTime(8_000, false) // Fell 3 s behind (buffering).
        assertEquals(listOf("seek 11250"), player.actions)
        now += 1_000
        session.onTime(9_000, false) // Not again straight away.
        assertEquals(1, player.actions.size)
        now += 6_000
        session.onTime(14_000, false)
        assertEquals("seek 18250", player.actions.last())
    }

    @Test fun theViewersControlsAskTheGroupInsteadOfMovingThePlayer() {
        readyAt(30_000)
        session.onMessage(state("Paused"))
        session.togglePlay()
        session.seek(-5)
        session.seek(120_000)
        assertEquals(listOf(SyncRequest.Unpause, SyncRequest.Seek(0), SyncRequest.Seek(120_000)), sent)
        session.onMessage(state("Playing"))
        session.togglePlay()
        assertEquals(SyncRequest.Pause, sent.last())
        assertEquals(emptyList<String>(), player.actions)
    }

    @Test fun commandsForAnotherGroupOrEntryAreIgnored() {
        readyAt(30_000)
        session.onMessage(command("Pause", now, 1_000, groupId = other))
        session.onMessage(command("Pause", now, 1_000, playlistItem = other))
        assertEquals(emptyList<String>(), player.actions)
    }

    @Test fun aRestartedPlayerIsPutBackInStep() {
        readyAt(30_000)
        session.onMessage(command("Unpause", now, 30_000))
        player.actions.clear()
        now += 5_000
        session.playerRestarted()
        session.onTime(20_000, false)
        assertEquals(listOf("seek 35000"), player.actions)
        session.onMessage(command("Pause", now, 36_000))
        player.actions.clear()
        session.playerRestarted()
        session.onTime(20_000, false)
        assertEquals(listOf("pause", "seek 36000"), player.actions)
    }

    @Test fun leavingOrRefusalEndsTheMembershipButNotPlayback() {
        readyAt(30_000)
        session.onMessage(SyncMessage.Left("GroupLeft"))
        assertFalse(session.active)
        assertTrue(notices.isEmpty())
        session.onMessage(command("Pause", now, 1_000))
        session.onTime(1_000, false)
        assertEquals(emptyList<String>(), player.actions)

        session.onMessage(SyncMessage.Denied("JoinGroupDenied"))
        assertEquals("This account isn't allowed to join that SyncPlay group.", notices.last())
        session.onMessage(SyncMessage.Left("GroupDoesNotExist"))
        assertEquals("That SyncPlay group no longer exists.", notices.last())
        assertEquals(emptyList<String>(), player.actions)
    }

    @Test fun membersComingAndGoingAreAnnounced() {
        readyAt(0)
        session.onMessage(SyncMessages.parse("""{"MessageType":"SyncPlayGroupUpdate","Data":{"GroupId":"$group",
            "Data":"bob","Type":"UserJoined"}}""")!!)
        assertEquals(listOf("tester", "bob"), session.group?.participants)
        assertEquals("bob joined the group.", notices.last())
        assertEquals("In tester's group (waiting for everyone) with tester, bob",
            SyncUi.summary(session.group!!, session.state))
        assertEquals("Join Film night · 1 person", SyncUi.joinLabel(SyncGroup(group, "Film night", listOf("a"), "Idle")))
        assertEquals("alice's group", SyncUi.groupName("alice"))
    }
}
