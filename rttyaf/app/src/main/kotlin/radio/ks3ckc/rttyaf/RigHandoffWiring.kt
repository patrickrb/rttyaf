package radio.ks3ckc.rttyaf

import android.content.Context
import com.k1af.rttyaf.GeneralVariables
import com.k1af.rttyaf.MainViewModel
import com.k1af.rttyaf.R
import com.k1af.rttyaf.handoff.RigHandoff
import com.k1af.rttyaf.handoff.RigHandoffController
import com.k1af.rttyaf.handoff.RigHandoffGate
import com.k1af.rttyaf.handoff.RigHandoffProtocol
import com.k1af.rttyaf.ui.ToastMessage

/*
 * One rig, several ks3ckc radio apps (FT8AF, SSTVAF, CWAF and the rest): whichever is
 * in front of the operator owns it. This file wires that handoff (see
 * [RigHandoffProtocol]) to RTTYAF's radio layer and lifecycle, so the Activity needs only
 * one-line calls.
 */

/**
 * Register the handoff receiver and build its controller. Call once the view model
 * exists and before anything connects, so a sibling's request is never missed. The
 * controller is process-lifetime and installing twice is harmless; the callbacks resolve
 * the view model lazily so a recreated activity never leaves them pointing at a dead one.
 */
internal fun installRigHandoff(context: Context): RigHandoffController {
    val app = context.applicationContext
    return RigHandoff.install(app, ViewModelRig, HandoffListener(app))
}

/** The app's UI came in front of the operator: claim the rig, and take it back if it was let go. */
internal fun rigHandoffForegrounded(nowMs: Long = System.currentTimeMillis()) {
    RigHandoff.get()?.onForegrounded(nowMs)
}

/**
 * The app's UI is out of sight. RTTYAF keeps nothing running in the background, so the
 * controller lets go of the rig shortly afterwards unless the operator comes back.
 */
internal fun rigHandoffBackgrounded() {
    RigHandoff.get()?.onBackgrounded()
}

/**
 * Who the rig is on loan to — a sibling's package, or [RigHandoffGate.BACKGROUND] — or
 * null when this app may connect. The auto-connect paths consult it so a USB port or a
 * Bluetooth permission turning up cannot quietly take the rig back.
 */
internal fun rigOnLoanTo(): String? = RigHandoffGate.yieldedTo()

/** The handoff's view of the radio layer, resolved through the live view model. */
private object ViewModelRig : RigHandoffController.Rig {
    override fun isTransmitting(): Boolean =
        MainViewModel.peekInstance()?.isTransmittingForHandoff() == true

    override fun stopTransmit() {
        MainViewModel.peekInstance()?.stopTransmitForHandoff()
    }

    override fun release() {
        MainViewModel.peekInstance()?.releaseRigForHandoff()
    }

    override fun reclaim() {
        MainViewModel.peekInstance()?.reclaimRigAfterHandoff()
    }
}

/**
 * RTTYAF has no notification to update while it is off the rig, so letting go is only
 * logged; taking the rig over from a sibling that confirmed is announced.
 */
private class HandoffListener(private val app: Context) : RigHandoffController.Listener {
    override fun onYielded(toPackage: String) {
        GeneralVariables.fileLog("RigHandoff: rig handed to $toPackage")
        MainViewModel.peekInstance()?.noteSiblingHadRig()
    }

    override fun onParked() {
        GeneralVariables.fileLog("RigHandoff: in the background, rig let go")
    }

    override fun onRegained(fromPackage: String?) {
        GeneralVariables.fileLog("RigHandoff: rig regained (from=$fromPackage)")
        // A sibling that answers was holding the rig, whether or not we heard it ask.
        if (fromPackage != null) MainViewModel.peekInstance()?.noteSiblingHadRig()
        rigTakeoverMessage(app.getString(R.string.rig_handoff_took_over), fromPackage)
            ?.let { ToastMessage.show(it) }
    }
}

/**
 * The "took the radio over from FT8AF" toast text, or null when there is nobody to name
 * (we simply came back for a rig no sibling confirmed releasing). Top-level + [internal]
 * so it is unit-testable without the Activity.
 */
internal fun rigTakeoverMessage(template: String, fromPackage: String?): String? =
    fromPackage?.let { String.format(template, RigHandoffProtocol.displayName(it)) }
