package app.resound.audio

import android.media.AudioDeviceInfo as D
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class BluetoothInputsTest {
    private val port = InputPort(7, D.TYPE_BLUETOOTH_SCO, "耳机")
    private val named = port.copy(address = "AA:BB:CC:DD:EE:01")

    @Test fun addressAppearsOnSamePortThenProfileAndNameChange() {
        val catalog = InputCatalog()
        val first = catalog.update(listOf(port))
        val key = first.single().device.key
        val auto = InputChoice.Auto().learnBluetooth(emptyList(), first).toggle(key, true).moveUp(key)
        val next = catalog.update(listOf(named))
        val saved = auto.learnBluetooth(first, next)
        assertEquals(next.single().device.key, saved.order[2].key)
        assertEquals(4, saved.order.size)
        assertTrue(saved.order[2].enabled)
        assertEquals(next, catalog.update(listOf(port)))
        catalog.update(emptyList())
        val renamed = catalog.update(listOf(named, named.copy(id = 8, name = "左:耳机", type = D.TYPE_BLE_HEADSET)))
        val final = saved.learnBluetooth(emptyList(), renamed)
        assertEquals(4, final.order.size)
        assertEquals("左:耳机", final.order[2].name)
        assertEquals(renamed.single(), InputSnapshot(final, renamed).selected())
    }

    @Test fun sameNameAfterDisconnectDoesNotInheritEnabledAndOnlyOldRecordCanBeRemoved() {
        val catalog = InputCatalog()
        val first = catalog.update(listOf(named))
        val key = first.single().device.key
        val auto = InputChoice.Auto().learnBluetooth(emptyList(), first).toggle(key, true)
        catalog.update(emptyList())
        val other = catalog.update(listOf(named.copy(address = "AA:BB:CC:DD:EE:02")))
        val learned = auto.learnBluetooth(emptyList(), other)
        assertEquals(5, learned.order.size)
        assertEquals(InputDevices.PHONE, InputSnapshot(learned, other).selected().device)
        val inputs = object : InputDevices {
            override val choice = MutableStateFlow<InputChoice>(learned)
            override val devices = MutableStateFlow(other.map { it.device })
            override val status = MutableStateFlow(InputStatus(InputDevices.PHONE, null))
            override fun choose(choice: InputChoice) { this.choice.value = choice }
        }
        inputs.forgetBluetooth(other.single().device.key)
        inputs.forgetBluetooth(learned.order.first().key)
        inputs.devices.value += first.single().device
        inputs.forgetBluetooth(key)
        assertEquals(learned, inputs.choice.value)
        inputs.devices.value = other.map { it.device }
        inputs.forgetBluetooth(key)
        assertEquals(learned.order.filterNot { it.key == key }, (inputs.choice.value as InputChoice.Auto).order)
    }

    @Test fun cardFallbackKeepsRecordingUntilLiveFramesReturn() = runBlocking {
        val card = InputDevice("CardDevice:A", "录音卡", InputKind.CardDevice, true)
        val choice = InputChoice.Device(card.key, card.name)
        val live = InputSnapshot(choice, listOf(InputRoute(card)))
        val waiting = InputSnapshot(choice, listOf(InputRoute(card.copy(connected = false))))
        val states = MutableStateFlow(live)
        val switches = Channel<Pair<String, String?>>(Channel.UNLIMITED)
        val job = launch {
            InputSwitchLoop(states, { 0L }, cooldownMillis = 0).run { route, note ->
                switches.send(route.device.key to note)
                awaitCancellation()
            }
        }
        try {
            withTimeout(2_000) {
                assertEquals(card.key, switches.receive().first)
                states.value = waiting
                val fallback = switches.receive()
                assertEquals("mic", fallback.first)
                assertTrue(fallback.second.orEmpty().contains("先用手机麦克风"))
                states.value = live
                assertEquals(card.key, switches.receive().first)
            }
        } finally { job.cancelAndJoin() }
    }
}
