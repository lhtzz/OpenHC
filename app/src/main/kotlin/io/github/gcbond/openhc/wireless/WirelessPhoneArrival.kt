package io.github.gcbond.openhc.wireless

import java.util.concurrent.atomic.AtomicReference

/** The protocol thread and the controller must agree who got the waiting session first. */
internal class WirelessPhoneArrival {
    private enum class State { WAITING, PHONE_CONNECTED, YIELDED }

    private val state = AtomicReference(State.WAITING)

    val phoneConnected: Boolean get() = state.get() == State.PHONE_CONNECTED

    fun onConnected() {
        state.compareAndSet(State.WAITING, State.PHONE_CONNECTED)
    }

    fun tryYield(): Boolean = state.compareAndSet(State.WAITING, State.YIELDED)
}
