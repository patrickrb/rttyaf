package com.k1af.rttyaf.handoff;

/**
 * Process-wide "this app is off the rig" flag: either it handed the rig to a sibling app,
 * or it let go on its own because it is in the background (see
 * {@link RigHandoffController#onBackgrounded}).
 *
 * <p>Separate from {@link RigHandoffController} because the code that must respect it —
 * the USB-audio open in {@code MicRecorder}, the serial and Bluetooth auto-connects, the
 * Bluetooth link's reconnect-on-send — runs on capture and retry threads that have no
 * reference to the controller and must not need one. While yielded, nothing in this app
 * may open the rig's CAT link or claim its audio: every automatic path (USB attach,
 * capture-failure retry, port re-enumeration, a rig poll timer writing to a closed
 * Bluetooth socket) would otherwise quietly take the rig straight back from the app the
 * operator is actually using.
 */
public final class RigHandoffGate {

    private RigHandoffGate() {}

    /**
     * Stands in for an owner while this app is off the rig only because it is in the
     * background, with no sibling asking for it. Never a real package: a real owner has
     * passed {@link RigHandoffProtocol#shouldHonor}, which admits family packages only.
     */
    public static final String BACKGROUND = "(background)";

    private static volatile String yieldedTo = null;

    /** True while this app must stay off the rig: lent to a sibling, or parked. */
    public static boolean isYielded() {
        return yieldedTo != null;
    }

    /**
     * The package the rig was handed to, {@link #BACKGROUND} while parked, or null when
     * this app may use the rig.
     */
    public static String yieldedTo() {
        return yieldedTo;
    }

    /** True while this app let go of the rig on its own because it is in the background. */
    public static boolean isParked() {
        return BACKGROUND.equals(yieldedTo);
    }

    static void yieldTo(String pkg) {
        yieldedTo = pkg;
    }

    static void park() {
        yieldedTo = BACKGROUND;
    }

    static void clear() {
        yieldedTo = null;
    }

    /**
     * Whether the direct-USB audio input may be opened right now: one must be configured
     * ({@code audioInputDeviceId == -1} with a vendor id) and the rig must not be on loan.
     */
    public static boolean mayOpenUsbAudioInput(int audioInputDeviceId, int usbVendorId) {
        return audioInputDeviceId == -1 && usbVendorId != 0 && !isYielded();
    }
}
