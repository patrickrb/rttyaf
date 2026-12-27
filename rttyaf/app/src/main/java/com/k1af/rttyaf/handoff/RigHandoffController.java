package com.k1af.rttyaf.handoff;

/**
 * Decides what this app does with the rig when it, or a sibling app, comes to the
 * foreground. Android-free: the rig, the broadcasts and the delays are injected, so the
 * whole state machine is unit-tested on the JVM. See {@link RigHandoffProtocol} for why.
 *
 * <p>Rule: the app in front of the operator owns the rig.
 * <ul>
 *   <li>{@link #onForegrounded} — tell the siblings to let go; if we had lent the rig
 *       out, or let go of it in the background, take it back shortly after.</li>
 *   <li>{@link #onBackgrounded} — this app keeps nothing running in the background, so
 *       after a short grace it lets go of the rig unasked (see
 *       {@link #BACKGROUND_RELEASE_DELAY_MS}).</li>
 *   <li>{@link #onTakeoverRequested} — a sibling is in front now: stop any transmission,
 *       give the unkey time to reach the rig, close the CAT link and the rig's audio,
 *       then confirm with RELEASED.</li>
 *   <li>{@link #onReleased} — a sibling confirmed it let go: connect now rather than
 *       waiting on a retry timer.</li>
 * </ul>
 *
 * <p>All entry points are expected on one thread (the main thread in the app).
 */
public final class RigHandoffController {

    /** What the controller needs from the app's radio layer. */
    public interface Rig {
        /** A transmission or tune carrier is on the air right now. */
        boolean isTransmitting();

        /** Stop any transmission and drop PTT. */
        void stopTransmit();

        /**
         * Close the CAT link (USB serial, Bluetooth serial or network) and give up the
         * rig's audio (direct USB audio, the Bluetooth hands-free link). The gate is
         * already set.
         */
        void release();

        /** (Re)open the CAT link and the rig's audio. The gate is already clear. */
        void reclaim();
    }

    /** Outgoing protocol messages. */
    public interface Transport {
        void sendTakeover();

        void sendReleased(String toPackage);
    }

    /** Delayed execution on the controller's thread. */
    public interface Scheduler {
        void postDelayed(Runnable task, long delayMs);

        void cancel(Runnable task);
    }

    /** Told when the handoff state changes, for the UI and the service notification. */
    public interface Listener {
        /** We let go of the rig for {@code toPackage}. */
        void onYielded(String toPackage);

        /** We let go of the rig on our own, after sitting in the background. */
        void onParked();

        /** We may use the rig again; {@code fromPackage} is who released it, or null. */
        void onRegained(String fromPackage);
    }

    /**
     * How long a cancelled transmission gets to send its PTT-off before the CAT port is
     * closed under it. Closing first would leave the rig keyed with nobody left to unkey.
     */
    public static final long UNKEY_GRACE_MS = 500;

    /**
     * How long after asking for the rig back we reconnect without waiting for a RELEASED
     * — the sibling may have exited, or be an older build that never answers.
     */
    public static final long RECLAIM_DELAY_MS = 750;

    /**
     * How long this app may sit in the background before it lets go of the rig unasked.
     *
     * <p>Not part of the wire protocol — it is this app's own policy. The siblings that
     * decode in the background run a foreground service, which keeps their process (and
     * the receiver a TAKEOVER arrives on) alive. This app has none: once it is out of
     * sight Android mutes its microphone, and some seconds later may freeze the process
     * outright, receiver and all — while the Bluetooth serial socket, the USB serial port
     * and the USB audio claim it left open stay open, shutting every sibling out of the
     * rig until the operator force-stops it. So it does not wait to be asked. Short enough
     * to always run before the process can be frozen (Android waits at least ten seconds),
     * long enough that a rotation, a permission prompt or a glance at another app does not
     * drop the link.
     */
    public static final long BACKGROUND_RELEASE_DELAY_MS = 5_000;

    /** How often a background release held up by a transmission looks again. */
    public static final long BACKGROUND_TX_RECHECK_MS = 1_000;

    private final String selfPackage;
    private final Rig rig;
    private final Transport transport;
    private final Scheduler scheduler;
    private final Listener listener;

    private long lastForegroundedAtMs;
    private Runnable pendingRelease;
    private Runnable pendingReclaim;
    private Runnable pendingPark;

    public RigHandoffController(String selfPackage, Rig rig, Transport transport,
                                Scheduler scheduler, Listener listener) {
        this.selfPackage = selfPackage;
        this.rig = rig;
        this.transport = transport;
        this.scheduler = scheduler;
        this.listener = listener;
    }

    /**
     * This app's UI just became visible to the operator.
     *
     * @param nowMs current wall clock; remembered so an older takeover delivered late
     *              cannot undo this claim
     */
    public void onForegrounded(long nowMs) {
        lastForegroundedAtMs = nowMs;
        boolean wasYielded = RigHandoffGate.isYielded();
        // A release still waiting out its unkey grace must not fire after we are back,
        // and neither must the background one.
        cancelPendingRelease();
        cancelPendingPark();
        RigHandoffGate.clear();
        transport.sendTakeover();
        if (wasYielded) {
            listener.onRegained(null);
            scheduleReclaim();
        }
    }

    /**
     * This app's UI is no longer visible to the operator. After
     * {@link #BACKGROUND_RELEASE_DELAY_MS} — unless it is back in front by then — it lets
     * go of the rig, exactly as it would for a sibling, but with nobody to confirm to.
     */
    public void onBackgrounded() {
        cancelPendingPark();
        // Already off the rig for a sibling (or about to be): nothing left to give up.
        if (RigHandoffGate.isYielded()) return;
        scheduleBackgroundRelease(BACKGROUND_RELEASE_DELAY_MS);
    }

    /**
     * A sibling asked for the rig.
     *
     * @param fromPackage    the package named in the message
     * @param verifiedSender the platform-attested sender, or null when unavailable
     * @param sentAtMs       when the message says it was sent
     * @param nowMs          current wall clock
     * @return whether the request was honoured
     */
    public boolean onTakeoverRequested(String fromPackage, String verifiedSender,
                                       long sentAtMs, long nowMs) {
        if (!RigHandoffProtocol.shouldHonor(
                selfPackage, fromPackage, verifiedSender, sentAtMs, nowMs)) {
            return false;
        }
        if (RigHandoffProtocol.predatesOwnClaim(sentAtMs, lastForegroundedAtMs)) {
            return false;
        }
        // We are not coming back for the rig after all, and the sibling's request
        // replaces our own background timer.
        cancelPendingReclaim();
        cancelPendingPark();
        if (RigHandoffGate.isParked()) {
            // Off the rig already, but nobody was told. Confirm this once, so a claimant
            // whose earlier connect attempts ran into our open link connects now instead
            // of waiting on a retry.
            RigHandoffGate.yieldTo(fromPackage);
            transport.sendReleased(fromPackage);
            listener.onYielded(fromPackage);
            return true;
        }
        if (RigHandoffGate.isYielded() && pendingRelease == null) {
            // Already off the rig: nothing to release and nothing to confirm. Answering
            // again would make the claimant rebuild its audio input on every one of its
            // own foreground transitions — a capture gap in the middle of a decode.
            RigHandoffGate.yieldTo(fromPackage);
            return true;
        }
        // Gate first: from here no retry path may reopen the rig.
        RigHandoffGate.yieldTo(fromPackage);
        cancelPendingRelease();
        if (rig.isTransmitting()) {
            rig.stopTransmit();
            pendingRelease = () -> {
                pendingRelease = null;
                finishRelease(fromPackage);
            };
            scheduler.postDelayed(pendingRelease, UNKEY_GRACE_MS);
        } else {
            finishRelease(fromPackage);
        }
        return true;
    }

    /** A sibling confirmed it released the rig to us. */
    public boolean onReleased(String fromPackage, String verifiedSender,
                              long sentAtMs, long nowMs) {
        if (!RigHandoffProtocol.shouldHonor(
                selfPackage, fromPackage, verifiedSender, sentAtMs, nowMs)) {
            return false;
        }
        // Stale: we have since handed the rig on to someone else.
        if (RigHandoffGate.isYielded()) return false;
        cancelPendingReclaim();
        listener.onRegained(fromPackage);
        rig.reclaim();
        return true;
    }

    private void finishRelease(String toPackage) {
        // Foregrounded again while the unkey grace ran — keep the rig.
        if (!RigHandoffGate.isYielded()) return;
        rig.release();
        transport.sendReleased(toPackage);
        listener.onYielded(toPackage);
    }

    private void scheduleBackgroundRelease(long delayMs) {
        pendingPark = this::releaseInBackground;
        scheduler.postDelayed(pendingPark, delayMs);
    }

    private void releaseInBackground() {
        pendingPark = null;
        // Lent to a sibling while we waited: that release has happened, or is under way.
        if (RigHandoffGate.isYielded()) return;
        if (rig.isTransmitting()) {
            // The operator's own over is still on the air. Let it finish — closing the
            // port now would leave the rig keyed with nothing left to unkey it — and look
            // again shortly.
            scheduleBackgroundRelease(BACKGROUND_TX_RECHECK_MS);
            return;
        }
        // Gate first, as for a sibling: no retry path may reopen the rig from here.
        RigHandoffGate.park();
        rig.release();
        listener.onParked();
    }

    private void scheduleReclaim() {
        cancelPendingReclaim();
        pendingReclaim = () -> {
            pendingReclaim = null;
            if (!RigHandoffGate.isYielded()) rig.reclaim();
        };
        scheduler.postDelayed(pendingReclaim, RECLAIM_DELAY_MS);
    }

    private void cancelPendingRelease() {
        if (pendingRelease != null) {
            scheduler.cancel(pendingRelease);
            pendingRelease = null;
        }
    }

    private void cancelPendingPark() {
        if (pendingPark != null) {
            scheduler.cancel(pendingPark);
            pendingPark = null;
        }
    }

    private void cancelPendingReclaim() {
        if (pendingReclaim != null) {
            scheduler.cancel(pendingReclaim);
            pendingReclaim = null;
        }
    }
}
