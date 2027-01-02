package io.github.ruediste.p2psync.ui

import com.github.ruediste.p2psync.status.OtherDevices
import com.github.ruediste.p2psync.status.OtherDevices.OtherDevice
import com.github.ruediste.p2psync.status.OtherDevices.State
import com.github.ruediste.p2psync.status.SyncRequest
import io.github.ruediste.p2psync.R

private fun Ui.quantity(id: Int, count: Int): String = app.resources.getQuantityString(id, count, count)

private fun Ui.name(other: OtherDevice): String {
    val owner = other.owner() ?: return text(R.string.device_name, other.device().name())
    return text(R.string.device_name_of, other.device().name(), describe(owner))
}

/** The names, or how many there are. */
private fun Ui.names(devices: List<OtherDevice>, count: Int = devices.size): String =
    if (OtherDevices.canBeNamed(devices)) devices.joinToString { name(it) } else quantity(R.plurals.count_other_devices, count)

private fun Ui.notReachable(devices: List<OtherDevice>): String = when {
    devices.size == 1 -> text(R.string.others_unreachable_one, name(devices.first()))
    OtherDevices.canBeNamed(devices) -> text(R.string.others_unreachable_named, names(devices))
    else -> text(R.string.others_unreachable_many, devices.size)
}

/**
 * Whether there are other devices with a unit, and whether they can be reached.
 *
 * @param type the name of the type of the unit, such as "profile"
 */
fun Ui.otherDevicesText(others: OtherDevices, type: String): String {
    val failing = others.failingDevices()
    val problem = if (failing.isEmpty()) text(R.string.others_failing_unknown)
        else text(R.string.others_failing, names(failing))
    return when (others.state()!!) {
        State.SINGLE_DEVICE -> text(R.string.others_none, type)
        State.ONLY_HERE -> text(R.string.others_only_here)
        State.UNKNOWN -> text(R.string.others_unknown, type)
        State.NO_NETWORK -> text(R.string.no_network)
        State.NOT_REACHABLE -> notReachable(others.devices())
        State.FAILING -> problem
        State.CONNECTED -> text(R.string.connected_to, names(others.connectedDevices(), others.connected())) +
                if (failing.isEmpty()) "" else " $problem"
    }
}

/** The result of "Sync now". */
fun Ui.syncNowText(request: SyncRequest): String {
    val own = request.own()
    val others = if (request.others() == 0) "" else quantity(R.plurals.syncing_with_people, request.others())
    if (request.requested().isNotEmpty())
        return text(R.string.syncing_with, names(request.requested()))
    return when (own.state()!!) {
        State.SINGLE_DEVICE, State.ONLY_HERE -> others.ifEmpty { text(R.string.no_other_device) }
        State.NO_NETWORK -> text(R.string.no_network)
        State.UNKNOWN -> text(R.string.others_unknown, text(R.string.unit_profile))
        State.NOT_REACHABLE -> "${notReachable(own.devices())} $others".trim()
        State.FAILING, State.CONNECTED -> text(R.string.syncing_with, names(emptyList(), own.connected().coerceAtLeast(1)))
    }
}

/** Synchronizes in the background, and tells with whom. */
fun Ui.syncNow() = run(R.string.action_failed) {
    currentProfile()?.let { message(syncNowText(device.status.syncNow(it))) }
}
