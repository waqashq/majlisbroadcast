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

    /** Stored in place of a fixed rate to mean "match the mic" (Phase 11x). */
    const val AUTO_SAMPLE_RATE = 0

    /**
     * Opens a capture with this app's mic policy: UNPROCESSED first (no
     * AGC, which is what keeps a voice full rather than pumped), CAMCORDER
     * as the fallback, and the preferred input pinned per [preferredInput].
     *
     * Phase 12a: one place, because there were two. BroadcastEngine and
     * MicPreview each had their own copy of this loop, which is why the USB
     * lavalier fix had to be made twice -- and they still didn't match
     * afterwards. The live path and the idle meter now open the mic
     * identically by construction.
     *
     * [logSource] keeps the debug log to one line per session: the engine
     * records which source it got, the preview (which opens constantly)
     * stays quiet.
     */
    fun openCapture(
        sampleRate: Int,
        bufferSize: Int,
        audioManager: AudioManager?,
        logSource: Boolean
    ): android.media.AudioRecord? {
        val sources = intArrayOf(
            android.media.MediaRecorder.AudioSource.UNPROCESSED,
            android.media.MediaRecorder.AudioSource.CAMCORDER
        )
        for (source in sources) {
            try {
                val record = android.media.AudioRecord(
                    source, sampleRate, android.media.AudioFormat.CHANNEL_IN_MONO,
                    android.media.AudioFormat.ENCODING_PCM_16BIT, bufferSize
                )
                if (record.state == android.media.AudioRecord.STATE_INITIALIZED) {
                    if (logSource) {
                        // CAMCORDER brings the phone's own processing (its
                        // AGC can pump room noise up), so which one a
                        // session got is worth recording.
                        DebugLog.log(
                            "Mic source: " +
                                if (source == android.media.MediaRecorder.AudioSource.UNPROCESSED) {
                                    "UNPROCESSED"
                                } else {
                                    "CAMCORDER (fallback)"
                                }
                        )
                    }
                    try {
                        preferredInput(audioManager)?.let { record.preferredDevice = it }
                    } catch (_: Throwable) {
                        // Best effort; the engine re-checks the route after start().
                    }
                    return record
                }
                record.release()
            } catch (_: SecurityException) {
                // RECORD_AUDIO not granted -- every source fails the same way.
                return null
            } catch (_: Throwable) {
                // Try the next source.
            }
        }
        return null
    }

    /**
     * The rate capture should run at. With [configured] set to a real rate
     * the user's choice wins; on AUTO it follows the attached mic.
     *
     * Prefers 48kHz, which is the native rate of essentially all modern
     * phone and USB audio hardware. That matters: forcing 44.1kHz made the
     * phone resample a 48kHz USB lavalier continuously, and the result was
     * audibly choppy while the stock recorder (which uses 48kHz) was clean.
     * Anything the device advertises is only used to pick a different rate
     * when 48kHz genuinely isn't on offer.
     */
    fun resolveSampleRate(audioManager: AudioManager?, configured: Int): Int {
        if (configured != AUTO_SAMPLE_RATE) return configured
        val rates = try {
            preferredInput(audioManager)?.sampleRates
        } catch (_: Throwable) {
            null
        }
        if (rates == null || rates.isEmpty()) return 48_000
        if (rates.contains(48_000)) return 48_000
        return rates.filter { it in 8_000..48_000 }.maxOrNull() ?: 48_000
    }

    /**
     * The rates a device claims to support, as a log-friendly string.
     * Empty/unknown is common and simply means "whatever the HAL gives us".
     */
    fun sampleRatesOf(device: AudioDeviceInfo?): String {
        val rates = try {
            device?.sampleRates
        } catch (_: Throwable) {
            null
        }
        return if (rates == null || rates.isEmpty()) "unspecified" else rates.joinToString("/")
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
