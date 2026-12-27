package radio.ks3ckc.rttyaf

import com.google.common.truth.Truth.assertThat
import com.k1af.rttyaf.handoff.RigHandoffController
import com.k1af.rttyaf.handoff.RigHandoffGate
import org.junit.After
import org.junit.Before
import org.junit.Test

/** The Activity-facing helpers of the rig handoff ([installRigHandoff] and friends). */
class RigHandoffWiringTest {

    /** A controller with nothing behind it, just to move the process-wide gate. */
    private val controller = RigHandoffController(
        "radio.ks3ckc.rttyaf",
        object : RigHandoffController.Rig {
            override fun isTransmitting() = false
            override fun stopTransmit() {}
            override fun release() {}
            override fun reclaim() {}
        },
        object : RigHandoffController.Transport {
            override fun sendTakeover() {}
            override fun sendReleased(toPackage: String) {}
        },
        object : RigHandoffController.Scheduler {
            override fun postDelayed(task: Runnable, delayMs: Long) = task.run()
            override fun cancel(task: Runnable) {}
        },
        object : RigHandoffController.Listener {
            override fun onYielded(toPackage: String) {}
            override fun onParked() {}
            override fun onRegained(fromPackage: String?) {}
        },
    )

    @Before
    @After
    fun openGate() {
        // The gate is process-wide; coming to the foreground is what clears it.
        controller.onForegrounded(NOW)
    }

    @Test
    fun takeoverMessage_namesTheSiblingThatLetGo() {
        assertThat(rigTakeoverMessage("Took the radio over from %1\$s", "radio.ks3ckc.ft8af"))
            .isEqualTo("Took the radio over from FT8AF")
        assertThat(rigTakeoverMessage("Took the radio over from %1\$s", "radio.ks3ckc.sstvaf"))
            .isEqualTo("Took the radio over from SSTVAF")
    }

    @Test
    fun takeoverMessage_isNullWhenNobodyConfirmed() {
        // Coming back for a rig nobody confirmed releasing: nothing to announce.
        assertThat(rigTakeoverMessage("Took the radio over from %1\$s", null)).isNull()
    }

    @Test
    fun rigOnLoanTo_isNullWhileThisAppMayConnect() {
        assertThat(rigOnLoanTo()).isNull()
    }

    @Test
    fun rigOnLoanTo_namesTheSiblingTheRigWasHandedTo() {
        controller.onTakeoverRequested("radio.ks3ckc.ft8af", null, NOW + 1, NOW + 1)

        // This is what stops a USB port or a Bluetooth permission turning up from
        // auto-connecting and taking the rig back.
        assertThat(rigOnLoanTo()).isEqualTo("radio.ks3ckc.ft8af")
    }

    @Test
    fun rigOnLoanTo_alsoBlocksAutoConnectWhileParkedInTheBackground() {
        controller.onBackgrounded() // the fake scheduler runs the delayed release at once

        assertThat(rigOnLoanTo()).isEqualTo(RigHandoffGate.BACKGROUND)
    }

    @Test
    fun lifecycleHooks_areSafeBeforeTheHandoffIsInstalled() {
        // onStart/onStop can run in tests and previews that never install the handoff.
        rigHandoffForegrounded(NOW)
        rigHandoffBackgrounded()

        assertThat(rigOnLoanTo()).isNull()
    }

    private companion object {
        const val NOW = 9_000_000L
    }
}
