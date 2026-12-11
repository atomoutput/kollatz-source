package com.atomoutput.kollatz.midi

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log

/**
 * Finds Bluetooth MIDI gear through the system's own device picker (companion device pairing).
 *
 * Android only lists a Bluetooth MIDI device to apps once some app has opened it with
 * [android.media.midi.MidiManager.openBluetoothDevice]; pairing it in Bluetooth settings is not
 * enough on most phones. Opening it needs a [BluetoothDevice], and the usual way to get one is a
 * scan, which needs the scan permission and, below Android 12, location. The companion picker
 * does the scan in the system instead and hands back only the device the user chose, so the app
 * asks for no permission at all. The choice is also remembered as an association, which is how
 * [associatedDevices] can open the same gear again at the next launch without asking.
 */
object BluetoothMidiPicker {

    /** The service every Bluetooth LE MIDI device advertises (BLE-MIDI 1.0). */
    private val MIDI_SERVICE: ParcelUuid = ParcelUuid.fromString("03B80E5A-EDE8-4B33-A751-6CE34EC4C700")

    /** Whether this device has the system picker and Bluetooth LE. Without both, no button. */
    fun isSupported(context: Context): Boolean {
        val pm = context.packageManager
        return pm.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP) &&
            pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
    }

    /**
     * Ask the system for its picker, filtered to MIDI gear. [onReady] gets the picker to launch
     * for a result (read it with [deviceFrom]); [onFailure] gets the reason it gave up, in words
     * (see [pickerFailureWords]), and is not called when the person backed out of it.
     */
    fun request(context: Context, onReady: (IntentSender) -> Unit, onFailure: (String) -> Unit) {
        val cdm = context.getSystemService(CompanionDeviceManager::class.java)
        if (cdm == null) {
            onFailure("no device picker"); return
        }
        val filter = BluetoothLeDeviceFilter.Builder()
            .setScanFilter(ScanFilter.Builder().setServiceUuid(MIDI_SERVICE).build())
            .build()
        val request = AssociationRequest.Builder()
            .addDeviceFilter(filter)
            .setSingleDevice(false)
            .build()
        try {
            @Suppress("DEPRECATION")
            cdm.associate(request, object : CompanionDeviceManager.Callback() {
                // Also what onAssociationPending calls on Android 13 and later.
                @Deprecated("Deprecated in Java")
                override fun onDeviceFound(chooserLauncher: IntentSender) = onReady(chooserLauncher)
                override fun onFailure(error: CharSequence?) {
                    pickerFailureWords(error?.toString())?.let(onFailure)
                }
            }, Handler(Looper.getMainLooper()))
        } catch (e: RuntimeException) {
            // Bluetooth off on some versions, or a picker already showing.
            Log.w("BluetoothMidiPicker", "associate refused", e)
            onFailure(e.message ?: "refused")
        }
    }

    /** The device the user chose, from the picker's result; null if they backed out. */
    fun deviceFrom(context: Context, data: Intent?): BluetoothDevice? {
        data ?: return null
        @Suppress("DEPRECATION")
        when (val chosen = data.getParcelableExtra<android.os.Parcelable>(CompanionDeviceManager.EXTRA_DEVICE)) {
            is ScanResult -> return chosen.device
            is BluetoothDevice -> return chosen
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            @Suppress("DEPRECATION")
            val association = data.getParcelableExtra<AssociationInfo>(CompanionDeviceManager.EXTRA_ASSOCIATION)
            association?.deviceMacAddress?.let { return remote(context, it.toString()) }
        }
        return null
    }

    /**
     * The Bluetooth MIDI gear chosen in the picker before, which the app may open again without
     * asking. Opening one that is off or out of range simply comes to nothing.
     */
    fun associatedDevices(context: Context): List<BluetoothDevice> {
        if (!isSupported(context)) return emptyList()
        val cdm = context.getSystemService(CompanionDeviceManager::class.java) ?: return emptyList()
        val addresses = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cdm.myAssociations.mapNotNull { it.deviceMacAddress?.toString() }
            } else {
                @Suppress("DEPRECATION")
                cdm.associations
            }
        } catch (e: RuntimeException) {
            Log.w("BluetoothMidiPicker", "associations unreadable", e)
            emptyList()
        }
        return addresses.mapNotNull { remote(context, it) }
    }

    private fun remote(context: Context, address: String): BluetoothDevice? {
        val adapter: BluetoothAdapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return null
        return try {
            adapter.getRemoteDevice(address.uppercase())
        } catch (e: IllegalArgumentException) {
            null
        }
    }
}

/**
 * The picker's reason for giving up, in the readout's words, or null when the person backed out
 * of it: a cancel is not a failure and needs no message. The system gives codes, and on Android 13
 * and later calls a cancel a failure too, so shown as they came a cancel read
 * "bluetooth failed · user_rejected" and stayed on screen until tapped.
 *
 * Outside [BluetoothMidiPicker] so a test can reach it without the object's Android statics.
 */
internal fun pickerFailureWords(reason: String?): String? {
    val code = reason?.trim().orEmpty()
    return when (code.lowercase()) {
        "user_rejected", "canceled", "cancelled" -> null
        "discovery_timeout" -> "no MIDI gear found nearby"
        "internal_error" -> "the system picker hit an error"
        "" -> "nothing found"
        else -> code
    }
}
