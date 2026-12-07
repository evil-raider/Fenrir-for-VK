package dev.ragnarok.fenrir.media.music

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import dev.ragnarok.fenrir.getParcelableExtraCompat
import dev.ragnarok.fenrir.util.AppPerms
import dev.ragnarok.fenrir.util.Logger

/**
 * FENRIR-CI: ловит подключение/отключение Bluetooth-гарнитуры (A2DP и LE Audio) даже когда
 * приложение выгружено из памяти, и передаёт событие в [BluetoothAutoPlayPrompt].
 */
class BluetoothHeadsetReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED &&
            action != ACTION_LE_AUDIO_CONNECTION_STATE_CHANGED
        ) {
            return
        }
        val state = intent.getIntExtra(
            BluetoothProfile.EXTRA_STATE,
            BluetoothProfile.STATE_DISCONNECTED
        )
        val prevState = intent.getIntExtra(
            BluetoothProfile.EXTRA_PREVIOUS_STATE,
            BluetoothProfile.STATE_DISCONNECTED
        )
        when (state) {
            BluetoothProfile.STATE_CONNECTED -> {
                if (prevState == BluetoothProfile.STATE_CONNECTED) {
                    return
                }
                val deviceName = extractDeviceName(context, intent)
                BluetoothAutoPlayPrompt.onBluetoothHeadsetConnected(
                    context,
                    deviceName,
                    source = if (action == BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) "a2dp_broadcast" else "le_audio_broadcast"
                )
            }

            BluetoothProfile.STATE_DISCONNECTED,
            BluetoothProfile.STATE_DISCONNECTING -> {
                BluetoothAutoPlayPrompt.onBluetoothHeadsetDisconnected(
                    context,
                    source = "bt_broadcast"
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun extractDeviceName(context: Context, intent: Intent): String? {
        if (!AppPerms.hasBluetoothConnectPermission(context)) {
            return null
        }
        return try {
            val device: BluetoothDevice? = intent.getParcelableExtraCompat(BluetoothDevice.EXTRA_DEVICE)
            device?.name?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: SecurityException) {
            null
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        const val ACTION_LE_AUDIO_CONNECTION_STATE_CHANGED =
            "android.bluetooth.action.LE_AUDIO_CONNECTION_STATE_CHANGED"
    }
}

/**
 * FENRIR-CI: дополнительный мониторинг Bluetooth-выходов через AudioManager.AudioDeviceCallback
 * пока процесс Fenrir жив. Не требует разрешения BLUETOOTH_CONNECT (полезно, если оно ещё не
 * выдано или для LE Audio / BLE-гарнитур); дубли с [BluetoothHeadsetReceiver] отфильтровываются
 * через [dev.ragnarok.fenrir.util.BluetoothAutoPlayPolicy.PromptGate].
 */
internal object BluetoothAudioDeviceMonitor {
    private const val TAG = "BluetoothAudioMonitor"

    @Volatile
    private var registered = false

    fun register(context: Context) {
        if (registered) {
            return
        }
        val appContext = context.applicationContext
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager? ?: return
        val connectedIds = HashSet<Int>()
        try {
            for (device in audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                if (isBluetoothMediaSink(device)) {
                    connectedIds.add(device.id)
                }
            }
            val callback = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                    val list = addedDevices ?: return
                    var newlyConnectedName: String? = null
                    var addedNew = false
                    for (device in list) {
                        if (isBluetoothMediaSink(device) && connectedIds.add(device.id)) {
                            addedNew = true
                            if (newlyConnectedName == null) {
                                newlyConnectedName = device.productName?.toString()?.trim()
                                    ?.takeIf { it.isNotEmpty() }
                            }
                        }
                    }
                    if (addedNew) {
                        BluetoothAutoPlayPrompt.onBluetoothHeadsetConnected(
                            appContext,
                            newlyConnectedName,
                            source = "audio_device_callback"
                        )
                    }
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    val list = removedDevices ?: return
                    var removedKnown = false
                    for (device in list) {
                        if (connectedIds.remove(device.id)) {
                            removedKnown = true
                        }
                    }
                    if (removedKnown && connectedIds.isEmpty()) {
                        BluetoothAutoPlayPrompt.onBluetoothHeadsetDisconnected(
                            appContext,
                            source = "audio_device_callback"
                        )
                    }
                }
            }
            audioManager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
            registered = true
        } catch (t: Throwable) {
            Logger.e(TAG, "registerAudioDeviceCallback failed: ${t.message}")
        }
    }

    private fun isBluetoothMediaSink(device: AudioDeviceInfo): Boolean {
        if (!device.isSink) {
            return false
        }
        return when (device.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> true
            AudioDeviceInfo.TYPE_HEARING_AID -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            else -> false
        }
    }
}
