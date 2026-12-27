package com.k1af.rttyaf.handoff;

import static com.google.common.truth.Truth.assertThat;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-JVM tests for {@link RigHandoffController} and {@link RigHandoffGate}: the whole
 * handoff state machine, driven with a fake rig, transport and clock.
 */
public class RigHandoffControllerTest {

    private static final String SELF = "radio.ks3ckc.sstvaf";
    private static final String FT8AF = "radio.ks3ckc.ft8af";
    private static final String RTTYAF = "radio.ks3ckc.rttyaf";
    private static final long NOW = 5_000_000L;

    /** Everything the controller did, in order. */
    private final List<String> events = new ArrayList<>();
    private boolean transmitting;
    private final FakeScheduler scheduler = new FakeScheduler();
    private RigHandoffController controller;

    private static final class Pending {
        final Runnable task;
        final long delayMs;

        Pending(Runnable task, long delayMs) {
            this.task = task;
            this.delayMs = delayMs;
        }
    }

    private final class FakeScheduler implements RigHandoffController.Scheduler {
        final List<Pending> pending = new ArrayList<>();

        @Override
        public void postDelayed(Runnable task, long delayMs) {
            pending.add(new Pending(task, delayMs));
        }

        @Override
        public void cancel(Runnable task) {
            pending.removeIf(p -> p.task == task);
        }

        void runAll() {
            List<Pending> due = new ArrayList<>(pending);
            pending.clear();
            for (Pending p : due) p.task.run();
        }
    }

    @Before
    public void setUp() {
        RigHandoffGate.clear();
        controller = new RigHandoffController(SELF,
                new RigHandoffController.Rig() {
                    @Override
                    public boolean isTransmitting() {
                        return transmitting;
                    }

                    @Override
                    public void stopTransmit() {
                        events.add("stopTransmit");
                        transmitting = false;
                    }

                    @Override
                    public void release() {
                        events.add("release");
                    }

                    @Override
                    public void reclaim() {
                        events.add("reclaim");
                    }
                },
                new RigHandoffController.Transport() {
                    @Override
                    public void sendTakeover() {
                        events.add("sendTakeover");
                    }

                    @Override
                    public void sendReleased(String toPackage) {
                        events.add("sendReleased:" + toPackage);
                    }
                },
                scheduler,
                new RigHandoffController.Listener() {
                    @Override
                    public void onYielded(String toPackage) {
                        events.add("yielded:" + toPackage);
                    }

                    @Override
                    public void onParked() {
                        events.add("parked");
                    }

                    @Override
                    public void onRegained(String fromPackage) {
                        events.add("regained:" + fromPackage);
                    }
                });
    }

    @After
    public void tearDown() {
        RigHandoffGate.clear(); // the gate is process-wide; don't leak into other tests
    }

    // ---- being asked for the rig ------------------------------------------------

    @Test
    public void takeover_whileIdle_releasesAtOnceAndConfirms() {
        assertThat(controller.onTakeoverRequested(FT8AF, null, NOW, NOW)).isTrue();

        assertThat(events).containsExactly("release", "sendReleased:" + FT8AF,
                "yielded:" + FT8AF).inOrder();
        assertThat(RigHandoffGate.isYielded()).isTrue();
        assertThat(RigHandoffGate.yieldedTo()).isEqualTo(FT8AF);
        assertThat(scheduler.pending).isEmpty();
    }

    @Test
    public void takeover_whileTransmitting_unkeysFirstThenReleasesAfterGrace() {
        transmitting = true;

        controller.onTakeoverRequested(FT8AF, null, NOW, NOW);

        // TX is stopped and the gate is shut immediately, but the port stays open
        // until the PTT-off has had time to reach the rig.
        assertThat(events).containsExactly("stopTransmit");
        assertThat(RigHandoffGate.isYielded()).isTrue();
        assertThat(scheduler.pending).hasSize(1);
        assertThat(scheduler.pending.get(0).delayMs)
                .isEqualTo(RigHandoffController.UNKEY_GRACE_MS);

        scheduler.runAll();
        assertThat(events).containsExactly("stopTransmit", "release",
                "sendReleased:" + FT8AF, "yielded:" + FT8AF).inOrder();
    }

    @Test
    public void takeover_setsGateBeforeReleasing() {
        // release() rebuilds the audio input; if the gate were still open at that
        // point the rebuild would re-open the rig's USB audio it is meant to drop.
        final boolean[] gateAtRelease = new boolean[1];
        RigHandoffController c = new RigHandoffController(SELF,
                new RigHandoffController.Rig() {
                    @Override
                    public boolean isTransmitting() {
                        return false;
                    }

                    @Override
                    public void stopTransmit() {}

                    @Override
                    public void release() {
                        gateAtRelease[0] = RigHandoffGate.isYielded();
                    }

                    @Override
                    public void reclaim() {}
                },
                new RigHandoffController.Transport() {
                    @Override
                    public void sendTakeover() {}

                    @Override
                    public void sendReleased(String toPackage) {}
                },
                scheduler,
                new RigHandoffController.Listener() {
                    @Override
                    public void onYielded(String toPackage) {}

                    @Override
                    public void onParked() {}

                    @Override
                    public void onRegained(String fromPackage) {}
                });

        c.onTakeoverRequested(FT8AF, null, NOW, NOW);

        assertThat(gateAtRelease[0]).isTrue();
    }

    @Test
    public void takeover_whenAlreadyYielded_doesNotReleaseOrConfirmAgain() {
        controller.onTakeoverRequested(FT8AF, null, NOW, NOW);
        events.clear();

        // The claimant foregrounds again (it sends TAKEOVER on every onStart).
        assertThat(controller.onTakeoverRequested(FT8AF, null, NOW, NOW)).isTrue();
        assertThat(events).isEmpty();

        // A different sibling now in front: remember who has it, still nothing to do.
        assertThat(controller.onTakeoverRequested(RTTYAF, null, NOW, NOW)).isTrue();
        assertThat(events).isEmpty();
        assertThat(RigHandoffGate.yieldedTo()).isEqualTo(RTTYAF);
    }

    @Test
    public void takeover_ignoredFromSelfStrangerForgedOrStale() {
        long stale = NOW - RigHandoffProtocol.MAX_MESSAGE_AGE_MS - 1;

        assertThat(controller.onTakeoverRequested(SELF, null, NOW, NOW)).isFalse();
        assertThat(controller.onTakeoverRequested("com.evil.app", null, NOW, NOW)).isFalse();
        assertThat(controller.onTakeoverRequested(FT8AF, "com.evil.app", NOW, NOW)).isFalse();
        assertThat(controller.onTakeoverRequested(FT8AF, null, stale, NOW)).isFalse();

        assertThat(events).isEmpty();
        assertThat(RigHandoffGate.isYielded()).isFalse();
    }

    // ---- coming to the foreground ----------------------------------------------

    @Test
    public void foregrounded_neverYielded_asksSiblingsButDoesNotReconnect() {
        controller.onForegrounded(NOW - 1);

        // Nothing was lent out, so the app's normal connect paths are left alone.
        assertThat(events).containsExactly("sendTakeover");
        assertThat(scheduler.pending).isEmpty();
    }

    @Test
    public void foregrounded_afterYield_opensGateAndReclaimsAfterDelay() {
        controller.onTakeoverRequested(FT8AF, null, NOW, NOW);
        events.clear();

        controller.onForegrounded(NOW - 1);

        assertThat(RigHandoffGate.isYielded()).isFalse();
        assertThat(events).containsExactly("sendTakeover", "regained:null").inOrder();
        assertThat(scheduler.pending).hasSize(1);
        assertThat(scheduler.pending.get(0).delayMs)
                .isEqualTo(RigHandoffController.RECLAIM_DELAY_MS);

        scheduler.runAll();
        assertThat(events).containsExactly("sendTakeover", "regained:null", "reclaim")
                .inOrder();
    }

    @Test
    public void released_reclaimsImmediatelyAndCancelsTheDelayedReclaim() {
        controller.onTakeoverRequested(FT8AF, null, NOW, NOW);
        controller.onForegrounded(NOW - 1);
        events.clear();

        assertThat(controller.onReleased(FT8AF, null, NOW, NOW)).isTrue();

        assertThat(events).containsExactly("regained:" + FT8AF, "reclaim").inOrder();
        // The timed fallback must not reconnect a second time.
        assertThat(scheduler.pending).isEmpty();
    }

    @Test
    public void released_withoutPriorYield_stillReclaims() {
        // Fresh start while a sibling held the rig: its RELEASED is our cue to connect.
        controller.onForegrounded(NOW - 1);
        events.clear();

        controller.onReleased(FT8AF, null, NOW, NOW);

        assertThat(events).containsExactly("regained:" + FT8AF, "reclaim").inOrder();
    }

    @Test
    public void released_ignoredWhileWeAreYielded() {
        // A late RELEASED must not reconnect a rig we have since handed on.
        controller.onTakeoverRequested(RTTYAF, null, NOW, NOW);
        events.clear();

        assertThat(controller.onReleased(FT8AF, null, NOW, NOW)).isFalse();
        assertThat(events).isEmpty();
    }

    @Test
    public void released_ignoredFromStrangerOrStale() {
        long stale = NOW - RigHandoffProtocol.MAX_MESSAGE_AGE_MS - 1;

        assertThat(controller.onReleased("com.evil.app", null, NOW, NOW)).isFalse();
        assertThat(controller.onReleased(FT8AF, null, stale, NOW)).isFalse();
        assertThat(events).isEmpty();
    }

    // ---- races -----------------------------------------------------------------

    @Test
    public void foregroundedDuringUnkeyGrace_keepsTheRig() {
        transmitting = true;
        controller.onTakeoverRequested(FT8AF, null, NOW, NOW);
        events.clear();

        // Operator flips straight back before the grace timer fires.
        controller.onForegrounded(NOW - 1);
        scheduler.runAll();

        // The pending release was cancelled: no release, no RELEASED sent.
        assertThat(events).doesNotContain("release");
        assertThat(events).doesNotContain("sendReleased:" + FT8AF);
        assertThat(RigHandoffGate.isYielded()).isFalse();
    }

    @Test
    public void takeoverDuringReclaimDelay_cancelsTheReclaim() {
        controller.onTakeoverRequested(FT8AF, null, NOW, NOW);
        controller.onForegrounded(NOW - 1); // reclaim now pending
        events.clear();

        // The sibling comes back in front before our delayed reclaim ran.
        controller.onTakeoverRequested(FT8AF, null, NOW, NOW);
        scheduler.runAll();

        assertThat(events).doesNotContain("reclaim");
        assertThat(RigHandoffGate.isYielded()).isTrue();
    }

    @Test
    public void takeoverSentBeforeOurOwnForegrounding_isIgnored() {
        // Sibling claimed at T, then the operator opened us at T+10. Its request,
        // delivered late (frozen process, busy main thread), has been superseded.
        controller.onForegrounded(NOW + 10);
        events.clear();

        assertThat(controller.onTakeoverRequested(FT8AF, null, NOW, NOW + 20)).isFalse();

        assertThat(events).isEmpty();
        assertThat(RigHandoffGate.isYielded()).isFalse();
    }

    @Test
    public void takeoverSentAfterOurForegrounding_isHonoured() {
        controller.onForegrounded(NOW);
        events.clear();

        assertThat(controller.onTakeoverRequested(FT8AF, null, NOW + 10, NOW + 20)).isTrue();
        assertThat(RigHandoffGate.isYielded()).isTrue();
    }

    // ---- going to the background ------------------------------------------------
    // This app runs no foreground service, so it does not wait to be asked: a few
    // seconds out of sight and it lets go of the rig by itself.

    @Test
    public void backgrounded_letsGoAfterTheDelay_withNobodyToConfirmTo() {
        controller.onBackgrounded();

        // Nothing happens yet: a rotation or a glance at another app keeps the link.
        assertThat(events).isEmpty();
        assertThat(RigHandoffGate.isYielded()).isFalse();
        assertThat(scheduler.pending).hasSize(1);
        assertThat(scheduler.pending.get(0).delayMs)
                .isEqualTo(RigHandoffController.BACKGROUND_RELEASE_DELAY_MS);

        scheduler.runAll();

        assertThat(events).containsExactly("release", "parked").inOrder();
        assertThat(RigHandoffGate.isYielded()).isTrue();
        assertThat(RigHandoffGate.isParked()).isTrue();
        assertThat(RigHandoffGate.yieldedTo()).isEqualTo(RigHandoffGate.BACKGROUND);
        assertThat(scheduler.pending).isEmpty();
    }

    @Test
    public void backgroundDelay_runsBeforeAndroidCanFreezeTheProcess() {
        // Android freezes a cached process no sooner than ten seconds after it leaves
        // the foreground. A timer that is still pending then never fires, and the rig
        // stays held by an app nobody can reach.
        assertThat(RigHandoffController.BACKGROUND_RELEASE_DELAY_MS).isLessThan(10_000L);
        // ...but not so short that a rotation or a permission prompt drops the link.
        assertThat(RigHandoffController.BACKGROUND_RELEASE_DELAY_MS).isAtLeast(2_000L);
    }

    @Test
    public void backgrounded_setsGateBeforeReleasing() {
        final boolean[] gateAtRelease = new boolean[1];
        RigHandoffController c = new RigHandoffController(SELF,
                new RigHandoffController.Rig() {
                    @Override
                    public boolean isTransmitting() {
                        return false;
                    }

                    @Override
                    public void stopTransmit() {}

                    @Override
                    public void release() {
                        gateAtRelease[0] = RigHandoffGate.isYielded();
                    }

                    @Override
                    public void reclaim() {}
                },
                new RigHandoffController.Transport() {
                    @Override
                    public void sendTakeover() {}

                    @Override
                    public void sendReleased(String toPackage) {}
                },
                scheduler,
                new RigHandoffController.Listener() {
                    @Override
                    public void onYielded(String toPackage) {}

                    @Override
                    public void onParked() {}

                    @Override
                    public void onRegained(String fromPackage) {}
                });

        c.onBackgrounded();
        scheduler.runAll();

        assertThat(gateAtRelease[0]).isTrue();
    }

    @Test
    public void backgrounded_thenBackInFrontBeforeTheDelay_keepsTheRig() {
        controller.onBackgrounded();

        controller.onForegrounded(NOW);
        scheduler.runAll();

        // The timer was cancelled: no release, and nothing to reconnect either.
        assertThat(events).containsExactly("sendTakeover");
        assertThat(RigHandoffGate.isYielded()).isFalse();
    }

    @Test
    public void backgrounded_whileTransmitting_letsTheOverFinishFirst() {
        transmitting = true;
        controller.onBackgrounded();

        scheduler.runAll();

        // The operator's own over is never cut short, and the port is never closed
        // under a keyed rig: it just looks again shortly.
        assertThat(events).isEmpty();
        assertThat(RigHandoffGate.isYielded()).isFalse();
        assertThat(scheduler.pending).hasSize(1);
        assertThat(scheduler.pending.get(0).delayMs)
                .isEqualTo(RigHandoffController.BACKGROUND_TX_RECHECK_MS);

        scheduler.runAll(); // still on the air
        assertThat(events).isEmpty();
        assertThat(scheduler.pending).hasSize(1);

        transmitting = false; // the over ended and unkeyed by itself
        scheduler.runAll();
        assertThat(events).containsExactly("release", "parked").inOrder();
        assertThat(events).doesNotContain("stopTransmit");
    }

    @Test
    public void backgrounded_twice_keepsOneTimer() {
        controller.onBackgrounded();
        controller.onBackgrounded();

        assertThat(scheduler.pending).hasSize(1);
        scheduler.runAll();
        assertThat(events).containsExactly("release", "parked").inOrder();
    }

    @Test
    public void backgrounded_whileLentToASibling_hasNothingLeftToGiveUp() {
        controller.onTakeoverRequested(FT8AF, null, NOW, NOW);
        events.clear();

        controller.onBackgrounded();

        assertThat(scheduler.pending).isEmpty();
        assertThat(events).isEmpty();
        assertThat(RigHandoffGate.yieldedTo()).isEqualTo(FT8AF);
    }

    @Test
    public void parked_thenBackInFront_reclaimsLikeAfterALoan() {
        controller.onBackgrounded();
        scheduler.runAll();
        events.clear();

        controller.onForegrounded(NOW);

        assertThat(RigHandoffGate.isYielded()).isFalse();
        assertThat(events).containsExactly("sendTakeover", "regained:null").inOrder();
        assertThat(scheduler.pending).hasSize(1);
        assertThat(scheduler.pending.get(0).delayMs)
                .isEqualTo(RigHandoffController.RECLAIM_DELAY_MS);

        scheduler.runAll();
        assertThat(events).containsExactly("sendTakeover", "regained:null", "reclaim")
                .inOrder();
    }

    @Test
    public void parked_takeover_confirmsOnceWithoutReleasingAgain() {
        controller.onBackgrounded();
        scheduler.runAll();
        events.clear();

        // The rig is free already, but the claimant has not been told: its earlier
        // connect attempts may have run into our open link.
        assertThat(controller.onTakeoverRequested(FT8AF, null, NOW, NOW)).isTrue();

        assertThat(events).containsExactly("sendReleased:" + FT8AF, "yielded:" + FT8AF)
                .inOrder();
        assertThat(RigHandoffGate.yieldedTo()).isEqualTo(FT8AF);
        assertThat(RigHandoffGate.isParked()).isFalse();

        // Its next foreground transition is the ordinary "already yielded" case: silent.
        events.clear();
        assertThat(controller.onTakeoverRequested(FT8AF, null, NOW, NOW)).isTrue();
        assertThat(events).isEmpty();
    }

    @Test
    public void takeoverDuringTheBackgroundDelay_releasesOnceAndConfirms() {
        controller.onBackgrounded();

        // The operator went straight from this app into a sibling.
        assertThat(controller.onTakeoverRequested(FT8AF, null, NOW, NOW)).isTrue();
        assertThat(events).containsExactly("release", "sendReleased:" + FT8AF,
                "yielded:" + FT8AF).inOrder();

        // The background timer was cancelled: it must not release a second time.
        scheduler.runAll();
        assertThat(events).containsExactly("release", "sendReleased:" + FT8AF,
                "yielded:" + FT8AF).inOrder();
        assertThat(RigHandoffGate.yieldedTo()).isEqualTo(FT8AF);
    }

    @Test
    public void takeoverDuringTheBackgroundDelay_whileTransmitting_stillUnkeysFirst() {
        transmitting = true;
        controller.onBackgrounded();

        controller.onTakeoverRequested(FT8AF, null, NOW, NOW);

        // A sibling asking is different from sitting in the background: the over stops.
        assertThat(events).containsExactly("stopTransmit");
        assertThat(scheduler.pending).hasSize(1);
        assertThat(scheduler.pending.get(0).delayMs)
                .isEqualTo(RigHandoffController.UNKEY_GRACE_MS);

        scheduler.runAll();
        assertThat(events).containsExactly("stopTransmit", "release",
                "sendReleased:" + FT8AF, "yielded:" + FT8AF).inOrder();
    }

    @Test
    public void released_ignoredWhileParked() {
        // We asked for the rig, then left: a late RELEASED must not reconnect it in the
        // background.
        controller.onForegrounded(NOW - 1);
        controller.onBackgrounded();
        scheduler.runAll();
        events.clear();

        assertThat(controller.onReleased(FT8AF, null, NOW, NOW)).isFalse();
        assertThat(events).isEmpty();
        assertThat(RigHandoffGate.isParked()).isTrue();
    }

    // ---- the gate --------------------------------------------------------------

    @Test
    public void gate_parkedBlocksTheRigJustLikeALoan() {
        assertThat(RigHandoffGate.isParked()).isFalse();

        RigHandoffGate.park();
        assertThat(RigHandoffGate.isYielded()).isTrue();
        assertThat(RigHandoffGate.isParked()).isTrue();
        assertThat(RigHandoffGate.mayOpenUsbAudioInput(-1, 0x0D8C)).isFalse();

        // Lent on to a sibling: still off the rig, no longer merely parked.
        RigHandoffGate.yieldTo(FT8AF);
        assertThat(RigHandoffGate.isYielded()).isTrue();
        assertThat(RigHandoffGate.isParked()).isFalse();

        RigHandoffGate.clear();
        assertThat(RigHandoffGate.isYielded()).isFalse();
        assertThat(RigHandoffGate.isParked()).isFalse();
    }

    @Test
    public void gate_backgroundMarkerCanNeverBeAFamilyPackage() {
        // shouldHonor admits family packages only, so the marker cannot be forged in.
        assertThat(RigHandoffProtocol.FAMILY_PACKAGES)
                .doesNotContain(RigHandoffGate.BACKGROUND);
        assertThat(RigHandoffProtocol.shouldHonor(
                SELF, RigHandoffGate.BACKGROUND, null, NOW, NOW)).isFalse();
    }

    @Test
    public void gate_usbAudioOpenNeedsConfiguredDeviceAndNoLoan() {
        // -1 = "direct USB" input selection; vendor id identifies the adapter.
        assertThat(RigHandoffGate.mayOpenUsbAudioInput(-1, 0x0D8C)).isTrue();
        assertThat(RigHandoffGate.mayOpenUsbAudioInput(0, 0x0D8C)).isFalse();
        assertThat(RigHandoffGate.mayOpenUsbAudioInput(-1, 0)).isFalse();

        RigHandoffGate.yieldTo(FT8AF);
        assertThat(RigHandoffGate.mayOpenUsbAudioInput(-1, 0x0D8C)).isFalse();

        RigHandoffGate.clear();
        assertThat(RigHandoffGate.mayOpenUsbAudioInput(-1, 0x0D8C)).isTrue();
    }
}
