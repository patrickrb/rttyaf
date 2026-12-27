package com.k1af.rttyaf.handoff;

import static com.google.common.truth.Truth.assertThat;

import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.Intent;
import android.os.Looper;

import androidx.test.core.app.ApplicationProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.ArrayList;
import java.util.List;

/**
 * {@link RigHandoff} against a real (Robolectric) Android: the broadcasts it sends, the
 * receiver it registers, and what that receiver lets through to the controller. The
 * policy itself is covered by {@link RigHandoffControllerTest}.
 */
@RunWith(RobolectricTestRunner.class)
public class RigHandoffTransportTest {

    private static final String FT8AF = "radio.ks3ckc.ft8af";

    private Application app;
    private final List<String> events = new ArrayList<>();
    private RigHandoffController controller;

    private final RigHandoffController.Rig rig = new RigHandoffController.Rig() {
        @Override
        public boolean isTransmitting() {
            return false;
        }

        @Override
        public void stopTransmit() {
            events.add("stopTransmit");
        }

        @Override
        public void release() {
            events.add("release");
        }

        @Override
        public void reclaim() {
            events.add("reclaim");
        }
    };

    private final RigHandoffController.Listener listener = new RigHandoffController.Listener() {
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
    };

    @Before
    public void setUp() {
        app = ApplicationProvider.getApplicationContext();
        RigHandoff.uninstallForTest(app);
        controller = RigHandoff.install(app, rig, listener);
        shadowOf(app).clearBroadcastIntents();
    }

    @After
    public void tearDown() {
        RigHandoff.uninstallForTest(app);
    }

    private List<Intent> sent(String action) {
        List<Intent> out = new ArrayList<>();
        for (Intent i : shadowOf(app).getBroadcastIntents()) {
            if (action.equals(i.getAction())) out.add(i);
        }
        return out;
    }

    /** A handoff message as a sibling app would send it to us. */
    private void receive(String action, String fromPackage, long sentAtMs) {
        app.sendBroadcast(new Intent(action)
                .setPackage(app.getPackageName())
                .putExtra(RigHandoffProtocol.EXTRA_FROM_PACKAGE, fromPackage)
                .putExtra(RigHandoffProtocol.EXTRA_SENT_AT_MS, sentAtMs));
        shadowOf(Looper.getMainLooper()).idle();
    }

    @Test
    public void thisAppIsTheFamilyMemberTheProtocolExpects() {
        // The handoff addresses apps by package name: the build's applicationId has to be
        // the one the siblings carry on their family list.
        assertThat(app.getPackageName()).isEqualTo("radio.ks3ckc.rttyaf");
    }

    @Test
    public void install_isIdempotent() {
        assertThat(RigHandoff.install(app, rig, listener)).isSameInstanceAs(controller);
        assertThat(RigHandoff.get()).isSameInstanceAs(controller);
    }

    @Test
    public void foregrounding_sendsATakeoverToEverySibling_andOnlyToRunningOnes() {
        long before = System.currentTimeMillis();

        controller.onForegrounded(before);

        List<Intent> takeovers = sent(RigHandoffProtocol.ACTION_TAKEOVER);
        List<String> addressed = new ArrayList<>();
        for (Intent i : takeovers) {
            addressed.add(i.getPackage());
            assertThat(i.getStringExtra(RigHandoffProtocol.EXTRA_FROM_PACKAGE))
                    .isEqualTo(app.getPackageName());
            assertThat(i.getLongExtra(RigHandoffProtocol.EXTRA_SENT_AT_MS, 0L))
                    .isAtLeast(before);
            // A takeover must never start a sibling that is not running: it holds no rig.
            assertThat(i.getFlags() & Intent.FLAG_RECEIVER_REGISTERED_ONLY)
                    .isEqualTo(Intent.FLAG_RECEIVER_REGISTERED_ONLY);
        }
        assertThat(addressed).containsExactlyElementsIn(
                RigHandoffProtocol.siblingsOf(app.getPackageName()));
        assertThat(addressed).contains(FT8AF);
        assertThat(addressed).doesNotContain(app.getPackageName());
    }

    @Test
    public void aSiblingsTakeover_releasesTheRig_andIsAnsweredToThatSiblingOnly() {
        receive(RigHandoffProtocol.ACTION_TAKEOVER, FT8AF, System.currentTimeMillis());

        assertThat(events).containsExactly("release", "yielded:" + FT8AF).inOrder();
        assertThat(RigHandoffGate.yieldedTo()).isEqualTo(FT8AF);
        List<Intent> released = sent(RigHandoffProtocol.ACTION_RELEASED);
        assertThat(released).hasSize(1);
        assertThat(released.get(0).getPackage()).isEqualTo(FT8AF);
        assertThat(released.get(0).getStringExtra(RigHandoffProtocol.EXTRA_FROM_PACKAGE))
                .isEqualTo(app.getPackageName());
    }

    @Test
    public void aStrangersOrAStaleTakeover_isIgnored() {
        long now = System.currentTimeMillis();

        // The receiver is exported, so anything can reach it; only the family is obeyed.
        receive(RigHandoffProtocol.ACTION_TAKEOVER, "com.example.other", now);
        receive(RigHandoffProtocol.ACTION_TAKEOVER, app.getPackageName(), now);
        receive(RigHandoffProtocol.ACTION_TAKEOVER, null, now);
        // Held back for a frozen process and delivered long after it was sent.
        receive(RigHandoffProtocol.ACTION_TAKEOVER, FT8AF,
                now - RigHandoffProtocol.MAX_MESSAGE_AGE_MS - 1_000);

        assertThat(events).isEmpty();
        assertThat(RigHandoffGate.isYielded()).isFalse();
        assertThat(sent(RigHandoffProtocol.ACTION_RELEASED)).isEmpty();
    }

    @Test
    public void aSiblingsReleased_reconnectsAtOnce() {
        controller.onForegrounded(System.currentTimeMillis());

        receive(RigHandoffProtocol.ACTION_RELEASED, FT8AF, System.currentTimeMillis());

        assertThat(events).containsExactly("regained:" + FT8AF, "reclaim").inOrder();
    }

    @Test
    public void backgrounded_letsGoOfTheRigOnTheMainLooperAfterTheDelay() {
        controller.onBackgrounded();
        shadowOf(Looper.getMainLooper()).idle();
        assertThat(events).isEmpty(); // not yet

        shadowOf(Looper.getMainLooper()).idleFor(
                RigHandoffController.BACKGROUND_RELEASE_DELAY_MS,
                java.util.concurrent.TimeUnit.MILLISECONDS);

        assertThat(events).containsExactly("release", "parked").inOrder();
        assertThat(RigHandoffGate.isParked()).isTrue();
        // Nobody asked, so nobody is told.
        assertThat(sent(RigHandoffProtocol.ACTION_RELEASED)).isEmpty();
    }
}
