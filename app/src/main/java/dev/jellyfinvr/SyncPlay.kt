package dev.jellyfinvr

import org.json.JSONException
import org.json.JSONObject
import java.time.Instant
import java.time.format.DateTimeParseException
import kotlin.math.abs

/** A SyncPlay group on the server: what the join list shows. */
data class SyncGroup(val id: String, val name: String, val participants: List<String>, val state: String)

/** One title in the group's play queue: the library item and the queue entry's own id. */
internal data class SyncEntry(val itemId: String, val playlistItemId: String)

/** What the server tells a group member over the session's WebSocket. */
internal sealed interface SyncMessage {
    enum class Kind { PAUSE, UNPAUSE, SEEK, STOP }

    /** Play, pause or seek the group's title. [whenMs] is server time. */
    data class Command(
        val groupId: String, val kind: Kind, val whenMs: Long, val positionMs: Long, val playlistItemId: String?,
    ) : SyncMessage

    data class Joined(val group: SyncGroup) : SyncMessage
    /** This session is not, or no longer, in a group: left, never joined, or the group is gone. */
    data class Left(val type: String) : SyncMessage
    /** The server refused to create or join a group, or a member can't open the title. */
    data class Denied(val type: String) : SyncMessage
    data class Member(val name: String, val joined: Boolean) : SyncMessage
    data class State(val state: String) : SyncMessage
    data class Queue(
        val entries: List<SyncEntry>, val index: Int, val startMs: Long, val playing: Boolean, val reason: String,
    ) : SyncMessage {
        val current: SyncEntry? get() = entries.getOrNull(index)
    }
    /** The server expects a KeepAlive at least this often. */
    data class KeepAlive(val seconds: Int) : SyncMessage
}

/** Requests a group member sends to the server. */
internal sealed interface SyncRequest {
    data object Pause : SyncRequest
    data object Unpause : SyncRequest
    data class Seek(val positionMs: Long) : SyncRequest
    /** Loaded at [positionMs] and able to play. [whenMs] is server time. */
    data class Ready(val whenMs: Long, val positionMs: Long, val playing: Boolean, val playlistItemId: String) : SyncRequest
    /** Make [itemId] the group's only title, starting at [startMs]. */
    data class NewQueue(val itemId: String, val startMs: Long) : SyncRequest
}

/** Parses the session WebSocket's messages; anything else, or anything malformed, is null. */
internal object SyncMessages {
    private const val TICKS_PER_MS = 10_000L
    private const val MAX_TEXT = 256
    private val ID = Regex("[0-9a-fA-F]{32}|[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
    private val NO_ID = "0".repeat(32)

    /** A Jellyfin GUID in the server's 32-digit form, or null for anything else or the empty GUID. */
    fun id(value: Any?): String? {
        val text = (value as? String)?.takeIf { it.matches(ID) } ?: return null
        return text.replace("-", "").lowercase().takeIf { it != NO_ID }
    }

    fun time(value: Any?): Long? = try {
        (value as? String)?.let { Instant.parse(it).toEpochMilli() }
    } catch (_: DateTimeParseException) {
        null
    }

    fun parse(text: String): SyncMessage? = try {
        val json = JSONObject(text)
        when (json.opt("MessageType")) {
            "SyncPlayCommand" -> command(json.getJSONObject("Data"))
            "SyncPlayGroupUpdate" -> update(json.getJSONObject("Data"))
            "ForceKeepAlive" -> (json.opt("Data") as? Number)?.toInt()?.takeIf { it > 0 }?.let(SyncMessage::KeepAlive)
            else -> null
        }
    } catch (_: JSONException) {
        null
    }

    fun group(json: JSONObject): SyncGroup? {
        val id = id(json.opt("GroupId")) ?: return null
        val people = json.optJSONArray("Participants")
        val names = (0 until (people?.length() ?: 0)).mapNotNull { (people?.opt(it) as? String)?.let(::clean) }
        return SyncGroup(id, clean(json.opt("GroupName") as? String ?: ""), names, json.opt("State") as? String ?: "")
    }

    private fun command(json: JSONObject): SyncMessage? {
        val kind = when (json.opt("Command")) {
            "Pause" -> SyncMessage.Kind.PAUSE
            "Unpause" -> SyncMessage.Kind.UNPAUSE
            "Seek" -> SyncMessage.Kind.SEEK
            "Stop" -> SyncMessage.Kind.STOP
            else -> return null
        }
        val group = id(json.opt("GroupId")) ?: return null
        val at = time(json.opt("When")) ?: return null
        val ticks = (json.opt("PositionTicks") as? Number)?.toLong() ?: 0L
        return SyncMessage.Command(group, kind, at, (ticks / TICKS_PER_MS).coerceAtLeast(0), id(json.opt("PlaylistItemId")))
    }

    private fun update(json: JSONObject): SyncMessage? {
        val type = json.opt("Type") as? String ?: return null
        val data = json.opt("Data")
        return when (type) {
            "GroupJoined" -> (data as? JSONObject)?.let(::group)?.let(SyncMessage::Joined)
            "GroupLeft", "NotInGroup", "GroupDoesNotExist" -> SyncMessage.Left(type)
            "CreateGroupDenied", "JoinGroupDenied", "LibraryAccessDenied" -> SyncMessage.Denied(type)
            "UserJoined", "UserLeft" -> SyncMessage.Member(clean(data as? String ?: ""), type == "UserJoined")
            "StateUpdate" -> ((data as? JSONObject)?.opt("State") as? String)?.let(SyncMessage::State)
            "PlayQueue" -> (data as? JSONObject)?.let(::queue)
            else -> null
        }
    }

    private fun queue(json: JSONObject): SyncMessage.Queue? {
        val list = json.optJSONArray("Playlist") ?: return null
        val entries = (0 until list.length()).map { index ->
            val entry = list.optJSONObject(index) ?: return null
            SyncEntry(id(entry.opt("ItemId")) ?: return null, id(entry.opt("PlaylistItemId")) ?: return null)
        }
        val ticks = (json.opt("StartPositionTicks") as? Number)?.toLong() ?: 0L
        return SyncMessage.Queue(
            entries, (json.opt("PlayingItemIndex") as? Number)?.toInt() ?: -1,
            (ticks / TICKS_PER_MS).coerceAtLeast(0), json.opt("IsPlaying") == true, json.opt("Reason") as? String ?: "",
        )
    }

    /** Names come from other people: one line, bounded, no control characters. */
    private fun clean(text: String) = text.filter { !it.isISOControl() }.trim().take(MAX_TEXT)
}

/**
 * The offset between this device's clock and the server's, from `GetUtcTime` round trips. The
 * sample with the shortest network delay wins, since its offset is the least uncertain.
 */
internal class SyncClock(private val keep: Int = 8) {
    private class Sample(val offsetMs: Long, val delayMs: Long)
    private val samples = ArrayDeque<Sample>()

    /** Server time minus local time, or 0 before the first sample. */
    val offsetMs: Long get() = samples.minByOrNull { it.delayMs }?.offsetMs ?: 0L
    /** The best round trip seen, or null before the first sample. */
    val delayMs: Long? get() = samples.minOfOrNull { it.delayMs }

    /** [sentMs] and [receivedMs] are local; [serverReceivedMs] and [serverSentMs] are the server's. */
    fun add(sentMs: Long, serverReceivedMs: Long, serverSentMs: Long, receivedMs: Long) {
        val delay = (receivedMs - sentMs) - (serverSentMs - serverReceivedMs)
        if (receivedMs < sentMs || delay < 0) return
        val offset = ((serverReceivedMs - sentMs) + (serverSentMs - receivedMs)) / 2
        samples.addLast(Sample(offset, delay))
        while (samples.size > keep) samples.removeFirst()
    }
}

/** The server side of a membership; [SyncClient] in the app, a script in tests. Blocking calls. */
internal interface SyncLink : java.io.Closeable {
    fun groups(): List<SyncGroup>
    fun connect()
    fun syncClock(samples: Int)
    /** Add to [SyncClient.monotonicMs] for the server's time. */
    fun serverOffsetMs(): Long
    fun create(name: String)
    fun join(groupId: String)
    fun leave()
    fun send(request: SyncRequest)
    fun title(itemId: String): Title?
}

/** The player a group member drives. All calls are on the main thread. */
internal interface SyncPlayer {
    /** The library item playing or loading, as a 32-digit lowercase id, or null. */
    val itemId: String?
    fun pause()
    fun resume()
    fun seekTo(positionMs: Long)
    /** Switch to the group's title at [startMs]. */
    fun open(itemId: String, startMs: Long)
}

/**
 * One SyncPlay group membership: turns the server's commands into player actions and the
 * viewer's play, pause and seek into group requests. While in a group the viewer's controls
 * never move the player directly; the server echoes every change to all members, this one too.
 *
 * Main thread only. [clock] is local monotonic milliseconds; [clockOffsetMs] converts it to the
 * server's time. Nothing here touches the network: requests go to [send].
 */
internal class SyncSession(
    private val player: SyncPlayer,
    private val send: (SyncRequest) -> Unit,
    private val clock: () -> Long,
    private val notify: (String) -> Unit = {},
    private val changed: () -> Unit = {},
) {
    var clockOffsetMs = 0L
    var group: SyncGroup? = null
        private set
    /** Idle, Waiting, Paused or Playing, as the server last said. */
    var state: String = ""
        private set
    val active: Boolean get() = group != null

    private var entry: SyncEntry? = null
    /** Offer this device's title when the group has none yet; set by create and join. */
    private var offerTitle = false
    /** While the group plays: local time and position it (re)started from. */
    private var playingFrom: Pair<Long, Long>? = null
    /** While the group is paused or waiting: where it stands. */
    private var heldAt: Long? = null
    /** A scheduled start: local time and position. */
    private var startAt: Pair<Long, Long>? = null
    /**
     * Loading or seeking for the group: the position, and when the group's title first ticked
     * (MIN_VALUE until then). Ready goes out once the player is there, or after a timeout.
     */
    private var settling: Pair<Long, Long>? = null
    /** The player restarted (new surface, decoder fallback) and must be put back in step. */
    private var realign = false
    private var lastCorrection = Long.MIN_VALUE / 2

    private var lastPosition = 0L
    private var lastSeenAt = 0L
    private var lastPaused = true

    private fun serverNow() = clock() + clockOffsetMs

    /** Where the player is now, extrapolated from its last report. */
    private fun position(now: Long = clock()) = if (lastPaused) lastPosition else lastPosition + (now - lastSeenAt)

    /** Starting a membership: creating or joining. The group's title comes from the server. */
    fun begin(offer: Boolean) {
        offerTitle = offer
    }

    fun onMessage(message: SyncMessage) {
        val current = group
        when (message) {
            is SyncMessage.Joined -> {
                group = message.group
                state = message.group.state
                if (state == "Idle") offerOwnTitle()
                changed()
            }
            is SyncMessage.Left -> if (current != null || message.type == "GroupDoesNotExist") {
                end(if (message.type == "GroupDoesNotExist") "That SyncPlay group no longer exists." else null)
            }
            is SyncMessage.Denied -> end(when (message.type) {
                "CreateGroupDenied" -> "This account isn't allowed to create SyncPlay groups."
                "JoinGroupDenied" -> "This account isn't allowed to join that SyncPlay group."
                else -> "Someone in the group can't access this title, so SyncPlay stopped."
            })
            is SyncMessage.Member -> if (current != null) {
                val names = current.participants.toMutableList()
                if (message.joined) names += message.name else names.remove(message.name)
                group = current.copy(participants = names)
                if (message.name.isNotEmpty()) notify("${message.name} ${if (message.joined) "joined" else "left"} the group.")
                changed()
            }
            is SyncMessage.State -> if (current != null) {
                state = message.state
                changed()
            }
            is SyncMessage.Queue -> if (current != null) queue(message)
            is SyncMessage.Command -> if (current != null && message.groupId == current.id) command(message)
            is SyncMessage.KeepAlive -> Unit
        }
    }

    private fun offerOwnTitle() {
        if (!offerTitle) return
        offerTitle = false
        val item = player.itemId ?: return
        send(SyncRequest.NewQueue(item, position()))
    }

    private fun queue(queue: SyncMessage.Queue) {
        val next = queue.current
        if (next == null) {
            offerOwnTitle()
            entry = null
            return
        }
        offerTitle = false
        val previous = entry
        entry = next
        val sameEntry = previous?.playlistItemId == next.playlistItemId && player.itemId == next.itemId
        // Queue edits that don't move the playing title leave the player alone.
        if (sameEntry && queue.reason !in MOVES) return
        playingFrom = null
        startAt = null
        heldAt = queue.startMs
        settling = queue.startMs to Long.MIN_VALUE
        if (player.itemId != next.itemId) {
            player.open(next.itemId, queue.startMs)
            lastPosition = queue.startMs
            lastPaused = true
        } else {
            player.pause()
            lastPaused = true
            if (abs(position() - queue.startMs) > TOLERANCE_MS) player.seekTo(queue.startMs)
        }
        changed()
    }

    private fun command(command: SyncMessage.Command) {
        val playing = entry?.playlistItemId
        if (command.playlistItemId != null && playing != null && command.playlistItemId != playing) return
        val now = clock()
        when (command.kind) {
            SyncMessage.Kind.PAUSE -> {
                playingFrom = null
                startAt = null
                heldAt = command.positionMs
                hold(command.positionMs)
            }
            SyncMessage.Kind.UNPAUSE -> {
                heldAt = null
                val local = command.whenMs - clockOffsetMs
                playingFrom = local to command.positionMs
                settling = null
                if (local > now) {
                    // Everyone starts together at the server's moment.
                    if (!lastPaused) player.pause()
                    lastPaused = true
                    if (abs(position(now) - command.positionMs) > TOLERANCE_MS) player.seekTo(command.positionMs)
                    startAt = local to command.positionMs
                } else {
                    startAt = null
                    val target = command.positionMs + (now - local)
                    if (abs(position(now) - target) > TOLERANCE_MS) player.seekTo(target)
                    if (lastPaused) player.resume()
                    lastPaused = false
                    lastCorrection = now
                }
            }
            SyncMessage.Kind.SEEK -> {
                playingFrom = null
                startAt = null
                heldAt = command.positionMs
                hold(command.positionMs)
                settling = command.positionMs to Long.MIN_VALUE
            }
            SyncMessage.Kind.STOP -> {
                // Sent on creating a group before it has a title; only a real title stops.
                if (command.playlistItemId == null || playing == null) return
                playingFrom = null
                startAt = null
                heldAt = null
                settling = null
                player.pause()
                lastPaused = true
                notify("The group stopped playback.")
            }
        }
        changed()
    }

    private fun hold(positionMs: Long) {
        if (!lastPaused) player.pause()
        lastPaused = true
        if (abs(position() - positionMs) > TOLERANCE_MS) player.seekTo(positionMs)
        lastPosition = positionMs
    }

    /** The player's tick: main thread, a few times a second. */
    fun onTime(positionMs: Long, paused: Boolean) {
        val now = clock()
        lastPosition = positionMs
        lastSeenAt = now
        lastPaused = paused
        if (group == null) return
        val waiting = settling
        val playlistItem = entry?.playlistItemId
        if (waiting != null) {
            // The previous title's player may still tick while the group's title opens.
            if (player.itemId != entry?.itemId) return
            // Engines start playing as they load; hold still until the whole group is ready.
            if (!paused) player.pause()
            lastPaused = true
            if (waiting.second == Long.MIN_VALUE) settling = waiting.first to now
            val since = settling?.second ?: now
            if (playlistItem != null && (abs(positionMs - waiting.first) <= SETTLED_MS || now - since >= SETTLE_TIMEOUT_MS)) {
                settling = null
                send(SyncRequest.Ready(serverNow(), positionMs, false, playlistItem))
            }
            return
        }
        if (realign) {
            realign = false
            align(now)
            return
        }
        val from = playingFrom
        if (from != null && startAt == null && !paused && now - from.first > SETTLE_MS && now - lastCorrection > CORRECTION_GAP_MS) {
            val expected = from.second + (now - from.first)
            if (abs(positionMs - expected) > DRIFT_MS) {
                // Fell behind (buffering) or ran ahead: skip to where the group is.
                lastCorrection = now
                player.seekTo(expected + SEEK_LEAD_MS)
            }
        }
    }

    /** Main thread, often enough to start on time (every 50–100 ms while a start is scheduled). */
    fun tick() {
        val start = startAt ?: return
        val now = clock()
        if (now < start.first) return
        startAt = null
        val target = start.second + (now - start.first)
        if (abs(position(now) - target) > TOLERANCE_MS) player.seekTo(target)
        player.resume()
        lastPaused = false
        lastCorrection = now
    }

    /** True while a start is scheduled, so the caller can tick faster. */
    val starting: Boolean get() = startAt != null

    /** A new player took over the same title; put it where the group is on its first tick. */
    fun playerRestarted() {
        if (group != null && settling == null) realign = true
    }

    private fun align(now: Long) {
        val held = heldAt
        val from = playingFrom
        when {
            held != null -> {
                player.pause()
                lastPaused = true
                player.seekTo(held)
                lastPosition = held
            }
            from != null && startAt == null -> {
                player.seekTo(from.second + (now - from.first))
                if (lastPaused) player.resume()
                lastPaused = false
                lastCorrection = now
            }
            from != null -> {
                player.pause()
                lastPaused = true
                player.seekTo(from.second)
                lastPosition = from.second
            }
        }
    }

    /** The viewer pressed play or pause: ask the group. */
    fun togglePlay() {
        if (group == null) return
        send(if (state == "Playing" || playingFrom != null) SyncRequest.Pause else SyncRequest.Unpause)
    }

    fun requestPause() {
        if (group != null && (state == "Playing" || playingFrom != null || startAt != null)) send(SyncRequest.Pause)
    }

    fun seek(positionMs: Long) {
        if (group != null) send(SyncRequest.Seek(positionMs.coerceAtLeast(0)))
    }

    /** Back to solo playback, leaving the player where it is. [reason] is shown when given. */
    fun end(reason: String?) {
        val was = group != null
        group = null
        state = ""
        entry = null
        offerTitle = false
        playingFrom = null
        heldAt = null
        startAt = null
        settling = null
        realign = false
        if (reason != null) notify(reason)
        if (was || reason != null) changed()
    }

    private companion object {
        /** Queue changes that put a (possibly the same) title at a new start. */
        val MOVES = setOf("NewPlaylist", "SetCurrentItem", "NextItem", "PreviousItem")
        const val TOLERANCE_MS = 400L
        const val SETTLED_MS = 2_500L
        const val SETTLE_TIMEOUT_MS = 8_000L
        const val SETTLE_MS = 2_000L
        const val DRIFT_MS = 1_500L
        const val CORRECTION_GAP_MS = 6_000L
        /** Seeking takes a moment; land slightly ahead so the player arrives in step. */
        const val SEEK_LEAD_MS = 250L
    }
}
