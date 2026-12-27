package com.k1af.rttyaf.handoff;

import com.k1af.rttyaf.bluetooth.ScoPolicy;
import com.k1af.rttyaf.connector.ConnectMode;

/**
 * The decisions behind letting go of the rig and taking it back — which links to close,
 * which to reopen. Pure and Android-free so they are unit-tested on the JVM;
 * {@code MainViewModel.releaseRigForHandoff()} and {@code reclaimRigAfterHandoff()} do the
 * actual work.
 *
 * <p>A rig is held through up to three things, and a handoff has to cover each of them:
 * the CAT link (a USB serial port, a Bluetooth serial socket or a network session), a
 * direct-USB audio claim, and — for a Bluetooth rig — the phone's hands-free (SCO) audio
 * link.
 */
public final class RigHandoffPlan {

    private RigHandoffPlan() {}

    /**
     * Whether anything is on the air: an RTTY over or a tune carrier.
     */
    public static boolean isOnAir(boolean rttyOver, boolean tuning) {
        return rttyOver || tuning;
    }

    /**
     * Whether letting go of the rig must also drop the phone's Bluetooth hands-free link.
     * Only a Bluetooth rig's audio flows over it; in every other connect mode the link is
     * not ours to touch (it may be a car or a headset the operator plays music through).
     */
    public static boolean releasesBluetoothAudio(int connectMode) {
        return connectMode == ConnectMode.BLUE_TOOTH;
    }

    /**
     * Whether taking the rig back must bring the hands-free link up again: only when the
     * release dropped it, and only when the launch-time rule would enter headset mode now.
     *
     * @param droppedByRelease        the last release gave the hands-free link up
     * @param connectMode             the operator's connect mode
     * @param btAudioProfileConnected a Bluetooth audio profile is connected right now
     */
    public static boolean restoresBluetoothAudio(boolean droppedByRelease, int connectMode,
                                                 boolean btAudioProfileConnected) {
        return droppedByRelease
                && ScoPolicy.shouldEnterHeadsetMode(connectMode, btAudioProfileConnected);
    }

    /**
     * Whether a release must rebuild the audio input. Only a direct-USB input holds a
     * claim on the rig; rebuilt with the gate set, it comes back up on the phone's own
     * input. Any other input is left running — tearing it down would gain nothing.
     */
    public static boolean rebuildsAudioOnRelease(int audioInputDeviceId, int usbVendorId) {
        return audioInputDeviceId == -1 && usbVendorId != 0;
    }

    /**
     * Whether a reclaim must rebuild the audio input: a direct-USB input is wanted and is
     * not the one running. A live USB stream is left alone, so a redundant reclaim never
     * punches a gap into what is being copied.
     */
    public static boolean rebuildsAudioOnReclaim(boolean usbAudioWanted, boolean usbAudioLive) {
        return usbAudioWanted && !usbAudioLive;
    }

    /** How a reclaim brings the CAT link back. */
    public enum Reconnect {
        /** The link is up: leave it alone. */
        NONE,
        /** Re-run the connector this process already has (Bluetooth, network). */
        RECONNECT_EXISTING,
        /** Re-enumerate USB serial ports and let the port observer auto-connect, building
         *  a new rig object. Also the fallback when nothing was ever connected; a
         *  Bluetooth rig is then opened by the launch-time auto-connect. */
        SCAN_USB
    }

    /**
     * A USB-cable link is never reopened through its old connector. Closing that
     * connector retires the rig object behind it — the rig driver stops its frequency and
     * meter polling for good, and some tell the rig that CAT control is over — so reusing
     * it would leave a link that connects but no longer follows the dial or watches the
     * meters. A rescan builds a fresh one, exactly as at launch. Bluetooth and network
     * connectors close without retiring the rig object and are simply reopened.
     *
     * @param connected    the rig's CAT link is up
     * @param hasConnector a rig connector exists in this process
     * @param usbCableMode the operator's connection mode is USB cable
     */
    public static Reconnect planReclaim(boolean connected, boolean hasConnector,
                                        boolean usbCableMode) {
        if (connected) return Reconnect.NONE;
        if (usbCableMode) return Reconnect.SCAN_USB;
        return hasConnector ? Reconnect.RECONNECT_EXISTING : Reconnect.SCAN_USB;
    }
}
