package org.waqashq.majlisbroadcast

import android.media.AudioDeviceInfo
import android.media.AudioManager

/**
 * Phase 11v: picks which microphone a capture should use, shared by the
 * live/recording engine and the idle mic preview so both hear the same
 * thing.
 *
 * Background: since Phase 6 the engine pinned the BUILT-IN mic outright.
 * That was aimed at Bluetooth -- an SCO route forces 8/16kHz and would
 * pitch-shift a 44.1kHz encoder -- but it also overrode a USB microphone
 * plugged into the phone, which is why a Remax K27 lavalier receiver
 * worked in the stock Sound Recorder and not here.
 *
 * The rule now: a wired external mic wins (the user plugged it in on
 * purpose), then the built-in mic; Bluetooth is still never chosen, and
 * [BroadcastEngine] keeps re-pinning if the system routes to SCO anyway.
 */
object AudioRouting {

    /**
     * Preferred input in order: USB mic, then a 3.5mm headset mic, then the
     * phone's own. Null if the device list can't be read, in which case the
     * caller simply leaves routing to the system.
     */
    fun preferredInput(audioManager: AudioManager?): AudioDeviceInfo? {
        val devices = try {
            audioManager?.getDevices(AudioManager.GET_DEVICES_INPUTS)
        } catch (_: Throwable) {
            null
        } ?: return null

        val ranked = listOf(
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_ACCESSORY,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_BUILTIN_MIC
        )
        for (type in ranked) {
            devices.firstOrNull { it.type == type }?.let { return it }
        }
        return null
    }

    /** True when this is the phone's own mic -- i.e. nothing external is plugged in. */
    fun isBuiltIn(device: AudioDeviceInfo?): Boolean =
        device == null || device.type == AudioDeviceInfo.TYPE_BUILTIN_MIC

    /**
     * Short label for the Broadcast screen's meter row (Phase 11w), so the
     * mic in use is visible without opening the debug log.
     */
    fun labelRes(device: AudioDeviceInfo?): Int = when (device?.type) {
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> R.string.mic_source_usb
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> R.string.mic_source_headset
        else -> R.string.mic_source_phone
    }

    /** "USB mic (K27)" / "Built-in mic" -- for the debug log. */
    fun describe(device: AudioDeviceInfo?): String {
        device ?: return "system default"
        val kind = when (device.type) {
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB mic"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired headset mic"
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "built-in mic"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth (refused)"
            else -> "input type ${device.type}"
        }
        val name = try {
            device.productName?.toString()?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
        return if (name != null) "$kind ($name)" else kind
    }
}
