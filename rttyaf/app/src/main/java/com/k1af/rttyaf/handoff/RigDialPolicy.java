package com.k1af.rttyaf.handoff;

/**
 * Whether a reconnect puts this app's band back on the rig or leaves the dial alone.
 *
 * <p>The chassis pushes the app's band and mode to the rig a moment after every connect.
 * That is right after a sibling app has had the rig: it left the dial on its own
 * frequency. It is wrong after this app merely let go of the rig in the background (see
 * {@link RigHandoffController#onBackgrounded()}): nobody else touched the rig, so if the
 * dial moved, the operator moved it, and snapping it back would undo what they just did.
 *
 * <p>So the push is skipped for one connection, and only when the rig was let go for the
 * background and no sibling showed itself in between. A sibling shows itself by asking
 * for the rig, or by answering this app's own claim with RELEASED — which a sibling that
 * was holding the rig does even when its request never reached this process, and which
 * can arrive after the reconnect has already started. That is why the question is asked
 * late, when a push is due, rather than when the reconnect begins.
 *
 * <p>The skip stays armed until a connection uses it, however that connection comes
 * about, so a reconnect that only succeeds later still leaves the dial alone.
 */
public final class RigDialPolicy {

    private boolean leaveDialAlone;

    /**
     * The rig was let go.
     *
     * @param forBackgroundOnly true when this app let go on its own in the background,
     *                          false when a sibling app took the rig
     */
    public synchronized void onReleased(boolean forBackgroundOnly) {
        leaveDialAlone = forBackgroundOnly;
    }

    /**
     * The next connection must put the app's band on the rig: a sibling app had the rig,
     * or the operator asked for a hard reset.
     */
    public synchronized void forceBandPush() {
        leaveDialAlone = false;
    }

    /**
     * Asked by a push that comes before the connection has reported in; it does not use
     * the decision up.
     *
     * @return true to push the app's band to the rig
     */
    public synchronized boolean pushesBand() {
        return !leaveDialAlone;
    }

    /**
     * Asked by the push that follows the connection reporting in, the last one a
     * connection makes: it settles the matter, and the connection after it pushes again.
     *
     * @return true to push the app's band to the rig
     */
    public synchronized boolean consumePushDecision() {
        boolean push = !leaveDialAlone;
        leaveDialAlone = false;
        return push;
    }
}
