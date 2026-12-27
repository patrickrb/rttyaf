package com.k1af.rttyaf.handoff;

import static com.google.common.truth.Truth.assertThat;

import com.k1af.rttyaf.connector.ConnectMode;

import org.junit.Test;

/** Pure-JVM tests for {@link RigHandoffPlan}: what a release closes and a reclaim reopens. */
public class RigHandoffPlanTest {

    private static final int USB_VENDOR = 0x0D8C;

    // ---- on the air --------------------------------------------------------------

    @Test
    public void isOnAir_forAnRttyOverOrATuneCarrier() {
        assertThat(RigHandoffPlan.isOnAir(false, false)).isFalse();
        assertThat(RigHandoffPlan.isOnAir(true, false)).isTrue();
        assertThat(RigHandoffPlan.isOnAir(false, true)).isTrue();
    }

    // ---- Bluetooth audio ---------------------------------------------------------

    @Test
    public void releasesBluetoothAudio_onlyForABluetoothRig() {
        assertThat(RigHandoffPlan.releasesBluetoothAudio(ConnectMode.BLUE_TOOTH)).isTrue();
        // A USB or network rig's audio does not flow over the hands-free link; it may be
        // a car or a headset the operator plays music through.
        assertThat(RigHandoffPlan.releasesBluetoothAudio(ConnectMode.USB_CABLE)).isFalse();
        assertThat(RigHandoffPlan.releasesBluetoothAudio(ConnectMode.NETWORK)).isFalse();
    }

    @Test
    public void restoresBluetoothAudio_whenTheReleaseDroppedIt_andHeadsetModeApplies() {
        assertThat(RigHandoffPlan.restoresBluetoothAudio(
                true, ConnectMode.BLUE_TOOTH, true)).isTrue();
    }

    @Test
    public void restoresBluetoothAudio_notWhenNothingWasDropped() {
        // A sibling confirming on a fresh start, or a redundant reclaim: the launch code
        // owns the hands-free link, and bouncing it would glitch the audio being copied.
        assertThat(RigHandoffPlan.restoresBluetoothAudio(
                false, ConnectMode.BLUE_TOOTH, true)).isFalse();
    }

    @Test
    public void restoresBluetoothAudio_notWithoutABluetoothAudioDevice_orInAnotherMode() {
        // The rig's audio profile is gone (rig switched off while we were away).
        assertThat(RigHandoffPlan.restoresBluetoothAudio(
                true, ConnectMode.BLUE_TOOTH, false)).isFalse();
        // The operator changed connect mode while the rig was on loan.
        assertThat(RigHandoffPlan.restoresBluetoothAudio(
                true, ConnectMode.USB_CABLE, true)).isFalse();
    }

    // ---- direct-USB audio --------------------------------------------------------

    @Test
    public void rebuildsAudioOnRelease_onlyForADirectUsbInput() {
        // -1 = "direct USB" input selection; the vendor id identifies the sound card.
        assertThat(RigHandoffPlan.rebuildsAudioOnRelease(-1, USB_VENDOR)).isTrue();
        // The phone's own input or an Android-routed device holds no claim on the rig.
        assertThat(RigHandoffPlan.rebuildsAudioOnRelease(0, USB_VENDOR)).isFalse();
        assertThat(RigHandoffPlan.rebuildsAudioOnRelease(7, USB_VENDOR)).isFalse();
        assertThat(RigHandoffPlan.rebuildsAudioOnRelease(-1, 0)).isFalse();
    }

    @Test
    public void rebuildsAudioOnReclaim_onlyWhenUsbIsWantedAndNotAlreadyLive() {
        assertThat(RigHandoffPlan.rebuildsAudioOnReclaim(true, false)).isTrue();
        // A live USB stream is left alone: no capture gap for a redundant reclaim.
        assertThat(RigHandoffPlan.rebuildsAudioOnReclaim(true, true)).isFalse();
        assertThat(RigHandoffPlan.rebuildsAudioOnReclaim(false, false)).isFalse();
        assertThat(RigHandoffPlan.rebuildsAudioOnReclaim(false, true)).isFalse();
    }

    // ---- the CAT link ------------------------------------------------------------

    @Test
    public void planReclaim_leavesAHealthyLinkAlone() {
        for (boolean hasConnector : new boolean[] {true, false}) {
            for (boolean usbCable : new boolean[] {true, false}) {
                assertThat(RigHandoffPlan.planReclaim(true, hasConnector, usbCable))
                        .isEqualTo(RigHandoffPlan.Reconnect.NONE);
            }
        }
    }

    @Test
    public void planReclaim_reopensABluetoothOrNetworkConnector() {
        // These close without retiring the rig object behind them.
        assertThat(RigHandoffPlan.planReclaim(false, true, false))
                .isEqualTo(RigHandoffPlan.Reconnect.RECONNECT_EXISTING);
    }

    @Test
    public void planReclaim_neverReusesAUsbCableConnector() {
        // Closing it stopped the rig driver's polling for good: a rescan builds a new
        // rig object, as at launch, instead of reopening one that no longer polls.
        assertThat(RigHandoffPlan.planReclaim(false, true, true))
                .isEqualTo(RigHandoffPlan.Reconnect.SCAN_USB);
        assertThat(RigHandoffPlan.planReclaim(false, false, true))
                .isEqualTo(RigHandoffPlan.Reconnect.SCAN_USB);
    }

    @Test
    public void planReclaim_scansUsbWhenNothingWasEverConnected() {
        assertThat(RigHandoffPlan.planReclaim(false, false, false))
                .isEqualTo(RigHandoffPlan.Reconnect.SCAN_USB);
    }
}
