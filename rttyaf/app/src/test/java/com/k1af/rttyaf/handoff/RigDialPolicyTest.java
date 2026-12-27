package com.k1af.rttyaf.handoff;

import static com.google.common.truth.Truth.assertThat;

import org.junit.Test;

/** Tests for {@link RigDialPolicy}: when a reconnect retunes the rig and when it does not. */
public class RigDialPolicyTest {

    private final RigDialPolicy dial = new RigDialPolicy();

    @Test
    public void anOrdinaryConnect_pushesTheBand() {
        // No handoff involved: the chassis' behaviour on every connect is unchanged.
        assertThat(dial.pushesBand()).isTrue();
        assertThat(dial.consumePushDecision()).isTrue();
        assertThat(dial.consumePushDecision()).isTrue();
    }

    @Test
    public void backFromAPauseInTheBackground_leavesTheDialAlone_forThatOneConnection() {
        dial.onReleased(true);

        // Nobody else had the rig: if the dial moved, the operator moved it. Both pushes
        // a connection makes are held back: the early one, then the one that settles it.
        assertThat(dial.pushesBand()).isFalse();
        assertThat(dial.pushesBand()).isFalse();
        assertThat(dial.consumePushDecision()).isFalse();
        // The connection after that behaves as always.
        assertThat(dial.pushesBand()).isTrue();
        assertThat(dial.consumePushDecision()).isTrue();
    }

    @Test
    public void backFromASibling_pushesTheBand() {
        // The sibling left the dial on its own frequency.
        dial.onReleased(false);

        assertThat(dial.pushesBand()).isTrue();
        assertThat(dial.consumePushDecision()).isTrue();
    }

    @Test
    public void aSiblingShowingItselfAfterTheBackgroundRelease_pushesTheBand() {
        // It asked for the rig we had already let go of, or it answered our own claim
        // with RELEASED after the reconnect had started.
        dial.onReleased(true);
        dial.forceBandPush();

        assertThat(dial.pushesBand()).isTrue();
        assertThat(dial.consumePushDecision()).isTrue();
    }

    @Test
    public void everyReleaseStartsOver() {
        // A reconnect that never completed must not leak into the next handoff.
        dial.onReleased(true);
        dial.onReleased(false);

        assertThat(dial.consumePushDecision()).isTrue();
    }

    @Test
    public void aReconnectThatOnlySucceedsLater_stillLeavesTheDialAlone() {
        dial.onReleased(true);
        // The early push of a failed attempt asks, and changes nothing.
        assertThat(dial.pushesBand()).isFalse();

        assertThat(dial.consumePushDecision()).isFalse();
    }

    @Test
    public void aRepeatedBackgroundPause_leavesTheDialAloneEachTime() {
        for (int i = 0; i < 3; i++) {
            dial.onReleased(true);
            assertThat(dial.consumePushDecision()).isFalse();
        }
    }
}
