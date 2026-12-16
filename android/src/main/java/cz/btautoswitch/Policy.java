package cz.btautoswitch;

/** Phone side of the handoff: linux/bt_autoswitch.py step() without the idle release
 *  (the phone is home: it keeps the headphones when nothing plays). Times in seconds. */
final class Policy {
    // RELEASE_EVERY: Samsung takes the headphones straight back; releasing on every WANT made a loop
    static final double MIN_PLAY = 2, RETRY = 30, RELEASE_EVERY = 60;
    private Double activeSince, idleSince, playWall;
    private double retryAt, releasedAt = Double.NEGATIVE_INFINITY;
    private boolean suppressed, wasConnected, expectDisconnect;

    /** "connect", "disconnect" or null. peerSince: a fresh WANT arrived; its sender started playing then. */
    String step(boolean active, boolean connected, double now, double wall, Long peerSince, boolean inCall) {
        if (active) {
            idleSince = null;
            if (activeSince == null) { activeSince = now; playWall = wall; }
        } else {
            activeSince = null;
            playWall = null;
            if (idleSince == null) idleSince = now;
            if (now - idleSince >= MIN_PLAY) suppressed = false;
        }
        if (wasConnected && !connected && active && !expectDisconnect) suppressed = true; // taken over
        expectDisconnect = false;
        wasConnected = connected;

        if (peerSince != null && connected && !inCall && now - releasedAt >= RELEASE_EVERY
                && (!active || peerSince > playWall)) {
            expectDisconnect = true; // last to start playing wins
            suppressed = active;
            releasedAt = now;
            return "disconnect";
        }
        if (active && !connected && !suppressed && now - activeSince >= MIN_PLAY && now >= retryAt) {
            retryAt = now + (now - activeSince < 30 ? 2 : RETRY); // the holder may be letting go right now
            return "connect";
        }
        return null;
    }

    boolean wants(boolean active, boolean connected, double now) {
        return active && !connected && !suppressed && activeSince != null && now - activeSince >= MIN_PLAY;
    }

    Double playWall() { return playWall; }
}
