package app.resound.audio

internal val hiddenAddresses = setOf("", "02:00:00:00:00:00", "00:00:00:00:00:00")
private val mac = Regex("[0-9A-F]{2}(:[0-9A-F]{2}){5}")

/** 老设置把名字也写进 key，名字本身可能含冒号。只有真实地址可以跨连接认作同一台。 */
internal fun bluetoothAddress(key: String, name: String): String? {
    val prefix = "Bluetooth:$name:"
    if (!key.startsWith(prefix)) return null
    return key.substring(prefix.length).uppercase().takeIf { it !in hiddenAddresses && mac.matches(it) }
}

private val InputKind.bluetooth get() = this == InputKind.BluetoothCall || this == InputKind.BluetoothLe

internal fun InputChoice.Auto.learnBluetooth(previous: List<InputRoute>, routes: List<InputRoute>): InputChoice.Auto {
    val bluetooth = routes.filter { it.device.kind.bluetooth }
    val connected = bluetooth.map { it.device }
    val byAddress = connected.mapNotNull { d -> bluetoothAddress(d.key, d.name)?.let { it to d } }.toMap()
    // 仅在同一系统端口连续出现、名字也没变时，把无地址的临时记录升级成有地址的记录。
    // 旧记录若早已断开，即使同名也不能把开关转交给另一台耳机。
    val upgraded = bluetooth.mapNotNull { route ->
        val d = route.device
        if (route.portId == null || bluetoothAddress(d.key, d.name) == null ||
            connected.count { it.name == d.name } != 1) return@mapNotNull null
        val old = previous.singleOrNull { it.device.kind.bluetooth && it.device.name == d.name }
            ?: return@mapNotNull null
        if (old.portId == route.portId && old.device.key == "Bluetooth:${d.name}") old.device.key to d else null
    }.toMap()
    val normalized = order.mapNotNull { entry ->
        if (!entry.kind.bluetooth) return@mapNotNull entry
        val address = bluetoothAddress(entry.key, entry.name)
        val current = byAddress[address] ?: upgraded[entry.key] ?: return@mapNotNull entry
        // 两个条目都有设置时，沿用已经带地址的条目。
        if (address == null && order.any { bluetoothAddress(it.key, it.name) == bluetoothAddress(current.key, current.name) })
            return@mapNotNull null
        entry.copy(key = current.key, name = current.name, kind = current.kind)
    }.distinctBy { bluetoothAddress(it.key, it.name) ?: it.key }
    return copy(order = normalized).learn(connected)
}

internal fun AutoInput.canForget(devices: List<InputDevice>, using: InputDevice): Boolean =
    kind.bluetooth && !key.startsWith(InputChoice.Auto.TYPE) && key != using.key &&
        devices.none { it.connected && it.key == key }

/** 确认时重新读取，防止弹窗期间耳机已连回或列表刚发生变化。 */
internal fun InputDevices.forgetBluetooth(key: String) = synchronized(this) {
    val auto = choice.value as? InputChoice.Auto ?: return@synchronized
    val entry = auto.order.firstOrNull { it.key == key } ?: return@synchronized
    if (entry.canForget(devices.value, status.value.using)) choose(auto.copy(order = auto.order - entry))
}
