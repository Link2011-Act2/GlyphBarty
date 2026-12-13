package jp.linkserver.glyphvisualizer.audio

internal class MediaPlaybackActivityTracker(
    private val resumeConfirmMs: Long,
    private val openReelGraceMs: Long,
    private val openReelPausedHoldMs: Long,
) {
    internal enum class Event {
        OPEN_REEL_GRACE_STARTED,
        OPEN_REEL_GRACE_KEEPING_ALIVE,
        OPEN_REEL_GRACE_RECOVERED,
        OPEN_REEL_GRACE_EXPIRED,
        OPEN_REEL_PAUSED_HOLD_STARTED,
        OPEN_REEL_PAUSED_HOLD_CLEARED,
        OPEN_REEL_PAUSED_HOLD_EXPIRED,
        PLAYBACK_RESUMED_CONFIRMED,
    }

    internal data class Result(
        val allowed: Boolean,
        val events: List<Event> = emptyList(),
    )

    private val playing = Result(allowed = true)
    private val inactive = Result(allowed = false)

    private fun result(allowed: Boolean, events: List<Event>): Result = when {
        events.isNotEmpty() -> Result(allowed, events)
        allowed -> playing
        else -> inactive
    }

    var lastMediaPlaybackActive: Boolean = false
        private set

    var mediaPlaybackResumeCandidateAtMs: Long = 0L
        private set

    var openReelMediaSessionMissingSinceMs: Long = 0L
        private set

    var openReelPausedSinceMs: Long = 0L
        private set

    private var openReelGraceKeepAliveLogged: Boolean = false
    private var openReelPausedHoldExpired: Boolean = false

    fun update(
        nowMs: Long,
        rawMediaPlaybackActive: Boolean,
        allowPaused: Boolean,
        openReelNonPlayingSessionActive: Boolean,
        openReelMotionPaused: Boolean = false,
    ): Result {
        var events = emptyList<Event>()

        if (!rawMediaPlaybackActive) {
            if (clearOpenReelPausedHold()) events += Event.OPEN_REEL_PAUSED_HOLD_CLEARED
            if (allowPaused && lastMediaPlaybackActive) {
                if (openReelMediaSessionMissingSinceMs == 0L) {
                    openReelMediaSessionMissingSinceMs = nowMs
                    openReelGraceKeepAliveLogged = false
                    events += Event.OPEN_REEL_GRACE_STARTED
                }

                if (nowMs - openReelMediaSessionMissingSinceMs < openReelGraceMs) {
                    if (!openReelGraceKeepAliveLogged &&
                        nowMs > openReelMediaSessionMissingSinceMs
                    ) {
                        openReelGraceKeepAliveLogged = true
                        events += Event.OPEN_REEL_GRACE_KEEPING_ALIVE
                    }
                    return result(allowed = true, events = events)
                }

                clearOpenReelGrace()
                lastMediaPlaybackActive = false
                mediaPlaybackResumeCandidateAtMs = 0L
                events += Event.OPEN_REEL_GRACE_EXPIRED
                return Result(allowed = false, events = events)
            }

            clearOpenReelGrace()
            lastMediaPlaybackActive = false
            mediaPlaybackResumeCandidateAtMs = 0L
            return inactive
        }

        if (allowPaused &&
            openReelMediaSessionMissingSinceMs != 0L &&
            lastMediaPlaybackActive
        ) {
            events += Event.OPEN_REEL_GRACE_RECOVERED
        }
        clearOpenReelGrace()

        if (allowPaused && openReelMotionPaused) {
            if (openReelPausedHoldExpired) {
                return result(allowed = false, events = events)
            }
            if (openReelPausedSinceMs == 0L) {
                openReelPausedSinceMs = nowMs
                events += Event.OPEN_REEL_PAUSED_HOLD_STARTED
            }
            if (nowMs - openReelPausedSinceMs >= openReelPausedHoldMs) {
                openReelPausedSinceMs = 0L
                openReelPausedHoldExpired = true
                lastMediaPlaybackActive = false
                mediaPlaybackResumeCandidateAtMs = 0L
                events += Event.OPEN_REEL_PAUSED_HOLD_EXPIRED
                return Result(allowed = false, events = events)
            }
            lastMediaPlaybackActive = true
            mediaPlaybackResumeCandidateAtMs = 0L
            return result(allowed = true, events = events)
        }

        if (clearOpenReelPausedHold()) events += Event.OPEN_REEL_PAUSED_HOLD_CLEARED
        if (allowPaused && openReelNonPlayingSessionActive) {
            lastMediaPlaybackActive = true
            mediaPlaybackResumeCandidateAtMs = 0L
        } else if (!lastMediaPlaybackActive) {
            if (mediaPlaybackResumeCandidateAtMs == 0L) {
                mediaPlaybackResumeCandidateAtMs = nowMs
            }
            if (nowMs - mediaPlaybackResumeCandidateAtMs >= resumeConfirmMs) {
                lastMediaPlaybackActive = true
                mediaPlaybackResumeCandidateAtMs = 0L
                events += Event.PLAYBACK_RESUMED_CONFIRMED
            }
        } else {
            mediaPlaybackResumeCandidateAtMs = 0L
        }

        return result(allowed = lastMediaPlaybackActive, events = events)
    }

    fun reset() {
        lastMediaPlaybackActive = false
        mediaPlaybackResumeCandidateAtMs = 0L
        clearOpenReelGrace()
        clearOpenReelPausedHoldState()
    }

    fun clearOpenReelPausedHoldState() {
        openReelPausedSinceMs = 0L
        openReelPausedHoldExpired = false
    }

    private fun clearOpenReelGrace() {
        openReelMediaSessionMissingSinceMs = 0L
        openReelGraceKeepAliveLogged = false
    }

    private fun clearOpenReelPausedHold(): Boolean {
        val hadHold = openReelPausedSinceMs != 0L || openReelPausedHoldExpired
        clearOpenReelPausedHoldState()
        return hadHold
    }
}
