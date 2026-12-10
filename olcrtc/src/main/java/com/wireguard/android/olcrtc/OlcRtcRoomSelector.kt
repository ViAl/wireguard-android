package com.wireguard.android.olcrtc

/**
 * Decides which room of a rotating server to join. Pure logic, no I/O; [OlcRtcVpnService]
 * feeds it subscriptions (cache, tunnel, public mirrors) and persists the room it picks.
 * Thread-safe: the subscription refresher, the health monitor and reconnects all call it.
 */
class OlcRtcRoomSelector(private val config: OlcRtcConfig, cached: OlcRtcSubscription?) {

    enum class Adoption { SWITCHED, SAME_ROOM, OLDER, NO_ROOMS }

    /** Last accepted subscription that lists rooms for [config]. */
    @get:Synchronized
    var subscription: OlcRtcSubscription? = cached?.takeIf { it.roomsFor(config).isNotEmpty() }
        private set

    /** The room to join now. */
    @get:Synchronized
    var activeRoom: String
        private set

    /**
     * Room we moved away from because it did not work, with the subscription's `#update` at that
     * time: a refresh must not send us straight back there unless the server has republished since.
     */
    private var abandoned: Pair<String, Long?>? = null

    init {
        // The cache knows newer rooms only if it also knows the saved one; a room it has never
        // seen comes from a freshly imported link and wins over an old cache.
        val rooms = subscription?.roomsFor(config).orEmpty()
        activeRoom = if (config.roomId in rooms) rooms.first() else config.roomId
    }

    /**
     * Take a fetched subscription unless it is older than the one we have (a stale mirror) and
     * point [activeRoom] at its newest usable room. With [abandonCurrent] (failover) the room we
     * leave is not chosen again until the server republishes.
     */
    @Synchronized
    fun adopt(sub: OlcRtcSubscription, abandonCurrent: Boolean = false): Adoption {
        val rooms = sub.roomsFor(config)
        if (rooms.isEmpty()) return Adoption.NO_ROOMS
        val known = subscription
        if (known != null && (sub.updatedAtEpochSec ?: 0) < (known.updatedAtEpochSec ?: 0)) return Adoption.OLDER
        subscription = sub
        val current = activeRoom
        if (abandonCurrent) abandoned = current to sub.updatedAtEpochSec
        val skip = abandoned
        val target = rooms.firstOrNull { skip == null || it != skip.first || sub.updatedAtEpochSec != skip.second }
            ?: rooms.first()
        if (target == current) return Adoption.SAME_ROOM
        activeRoom = target
        return Adoption.SWITCHED
    }

    /** Move to the next room of the subscription after [activeRoom] failed; null if there is none. */
    @Synchronized
    fun failover(): String? {
        val sub = subscription ?: return null
        val current = activeRoom
        val next = sub.nextRoomAfter(config, current) ?: return null
        abandoned = current to sub.updatedAtEpochSec
        activeRoom = next
        return next
    }

    /** How many rooms the subscription offers for [config]. */
    @Synchronized
    fun roomCount(): Int = subscription?.roomsFor(config)?.size ?: 0
}
