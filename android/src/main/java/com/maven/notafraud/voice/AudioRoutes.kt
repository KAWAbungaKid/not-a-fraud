package com.maven.notafraud.voice

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import com.maven.notafraud.core.model.Settings
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Which Bluetooth device listens and which one talks back.
 *
 * Mic: the glasses' (or any headset's) call mic. Android only hands an app a headset mic through the
 * "communication device" (the same link a call uses), so while listening the phone switches into
 * communication mode with the chosen headset, then back.
 *
 * Speaker: when the chosen earbuds are connected, spoken replies are pointed at them; otherwise they play wherever
 * media plays. Whether two Bluetooth headsets can be connected at once (one as mic, one for sound) depends on the
 * phone; the Voice page lists what Android actually offers right now.
 */
object AudioRoutes {
    private val HEADSET_IN = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET)
    private val BT_OUT = setOf(
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_HEARING_AID, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_USB_HEADSET,
    )

    private fun am(ctx: Context) = ctx.getSystemService(AudioManager::class.java)

    fun name(d: AudioDeviceInfo): String = d.productName?.toString()?.trim()?.ifBlank { null } ?: when (d.type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth headset"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth audio"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "LE Audio headset"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone speaker"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Phone earpiece"
        else -> "Device ${d.type}"
    }

    fun kind(d: AudioDeviceInfo): String = when (d.type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "call link"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "media"
        AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> "LE Audio"
        else -> "wired/other"
    }

    /** Headsets Android will let us listen through right now. */
    fun micChoices(ctx: Context): List<AudioDeviceInfo> =
        am(ctx).availableCommunicationDevices.filter { it.type in HEADSET_IN }.distinctBy { name(it) }

    /** Headphones/earbuds that sound can be pointed at right now. */
    fun speakerChoices(ctx: Context): List<AudioDeviceInfo> =
        am(ctx).getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.type in BT_OUT }.distinctBy { name(it) }

    fun pickMic(ctx: Context, s: Settings): AudioDeviceInfo? {
        val c = micChoices(ctx)
        if (s.voiceMicName.isNotBlank()) c.firstOrNull { name(it).contains(s.voiceMicName, ignoreCase = true) }?.let { return it }
        val notSpeaker = c.filter { s.voiceSpeakerName.isBlank() || !name(it).contains(s.voiceSpeakerName, ignoreCase = true) }
        return notSpeaker.firstOrNull() ?: c.firstOrNull()
    }

    fun pickSpeaker(ctx: Context, s: Settings): AudioDeviceInfo? =
        if (s.voiceSpeakerName.isBlank()) null
        else speakerChoices(ctx).firstOrNull { name(it).contains(s.voiceSpeakerName, ignoreCase = true) }

    @Volatile private var active = false

    /**
     * Switches the mic to the chosen headset. Returns it, or null when listening with the phone's own mic
     * (no headset, or Android refused). Waits up to 2 s for the headset link to come up.
     */
    suspend fun startMic(ctx: Context, s: Settings, force: AudioDeviceInfo? = null): AudioDeviceInfo? {
        val dev = force ?: pickMic(ctx, s) ?: return null
        val a = am(ctx)
        runCatching { a.mode = AudioManager.MODE_IN_COMMUNICATION }
        active = true
        if (!runCatching { a.setCommunicationDevice(dev) }.getOrDefault(false)) {
            stopMic(ctx)
            return null
        }
        withTimeoutOrNull(2000) { while (a.communicationDevice?.id != dev.id) delay(100) }
        // The headset link reports ready a moment before audio actually flows.
        delay(350)
        return dev
    }

    fun stopMic(ctx: Context) {
        if (!active) return
        active = false
        val a = am(ctx)
        runCatching { a.clearCommunicationDevice() }
        runCatching { a.mode = AudioManager.MODE_NORMAL }
    }
}
