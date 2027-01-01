package ru.papajon.meshcentralmobile.input

import android.view.InputDevice
import android.view.KeyEvent

/** Device numbers vary by emulator. A touchscreen also accepts synthetic KeyEvents, but has no letters. */
internal fun testKeyboardId(): Int {
    val devices = InputDevice.getDeviceIds().asIterable().mapNotNull { InputDevice.getDevice(it) }
    return devices.firstOrNull { device ->
        device.id >= 0 && device.supportsSource(InputDevice.SOURCE_KEYBOARD) &&
            device.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC &&
            "abceqxz".all { letter ->
                device.keyCharacterMap.get(KeyEvent.KEYCODE_A + (letter - 'a'), 0) == letter.code
            }
    }?.id ?: error("No alphabetic keyboard with the required layout (abceqxz). " +
        "Input devices (id/type/sources): " + devices.joinToString { "${it.id}/${it.keyboardType}/${it.sources}" })
}
