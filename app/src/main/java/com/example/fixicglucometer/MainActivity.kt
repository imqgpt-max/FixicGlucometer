package com.example.fixicglucometer

import android.Manifest
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.pm.PackageManager
import android.os.*
import android.util.Log
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.util.*

class MainActivity : AppCompatActivity() {

    private lateinit var bluetoothAdapter: BluetoothAdapter
    private var bluetoothGatt: BluetoothGatt? = null
    private lateinit var bluetoothLeScanner: BluetoothLeScanner
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var statusText: TextView
    private lateinit var connectButton: Button
    private lateinit var disconnectButton: Button
    private lateinit var readHistoryButton: Button
    private lateinit var syncTimeButton: Button
    private lateinit var registerButton: Button
    private lateinit var logTextView: TextView
    private lateinit var logScrollView: ScrollView

    private val DEVICE_NAME_PREFIX = "TeleBGM"
    private val SCAN_PERIOD = 10000L

    private val SERVICE_UUID = UUID.fromString("0003cdd0-0000-1000-8000-00805f9b0131")
    private val NOTIFY_UUID  = UUID.fromString("0003cdd1-0000-1000-8000-00805f9b0131")
    private val WRITE_UUID   = UUID.fromString("0003cdd2-0000-1000-8000-00805f9b0131")

    private var pendingCommand: ByteArray? = null
    private var notificationEnabled = false
    private val historyBuffer = mutableListOf<ByteArray>()
    private var historyInProgress = false
    private var historyTimeoutRunnable: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        statusText = TextView(this)
        connectButton = Button(this).apply {
            text = "Connect"
            setOnClickListener {
                it.visibility = Button.GONE
                disconnectButton.visibility = Button.VISIBLE
                checkPermissionsAndScan()
            }
        }
        disconnectButton = Button(this).apply {
            text = "Disconnect"
            visibility = Button.GONE
            setOnClickListener {
                it.visibility = Button.GONE
                connectButton.visibility = Button.VISIBLE
                disconnectDevice()
            }
        }
        readHistoryButton = Button(this).apply {
            text = "Read History"
            setOnClickListener {
                pendingCommand = byteArrayOf(0x01, 0x07, 0x00, 0x00, 0x00, 0x00, 0x00, 0x07)
                historyBuffer.clear()
                historyInProgress = true
                statusText.text = "Queued Read History"
                if (notificationEnabled) {
                    handler.postDelayed({
                        writeCommandNow(pendingCommand!!)
                        pendingCommand = null
                    }, 300)
                }
            }
        }
        syncTimeButton = Button(this).apply {
            text = "Sync Time"
            setOnClickListener {
                val calendar = Calendar.getInstance()
                val year = (calendar.get(Calendar.YEAR) % 100).toByte()
                val month = (calendar.get(Calendar.MONTH) + 1).toByte()
                val day = calendar.get(Calendar.DAY_OF_MONTH).toByte()
                val hour = calendar.get(Calendar.HOUR_OF_DAY).toByte()
                val minute = calendar.get(Calendar.MINUTE).toByte()
                val second = calendar.get(Calendar.SECOND).toByte()
                val checksum = (3 + year + month + day + hour + minute + second).toByte()
                val cmd = byteArrayOf(0x01, 0x03, year, month, day, hour, minute, second, checksum)
                pendingCommand = cmd
                statusText.text = "Queued Sync Time"
                if (notificationEnabled) {
                    handler.postDelayed({
                        writeCommandNow(pendingCommand!!)
                        pendingCommand = null
                    }, 300)
                }
            }
        }
        registerButton = Button(this).apply {
            text = "Register Device"
            setOnClickListener {
                pendingCommand = byteArrayOf(0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01)
                statusText.text = "Queued Registration"
                if (notificationEnabled) {
                    handler.postDelayed({
                        writeCommandNow(pendingCommand!!)
                        pendingCommand = null
                    }, 300)
                }
            }
        }

        logTextView = TextView(this).apply {
            isVerticalScrollBarEnabled = true
        }
        logScrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            addView(logTextView)
        }

        layout.addView(statusText)
        layout.addView(connectButton)
        layout.addView(disconnectButton)
        layout.addView(readHistoryButton)
        layout.addView(syncTimeButton)
        layout.addView(registerButton)
        layout.addView(logScrollView)

        setContentView(layout)

        val bluetoothManager = getSystemService(BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = bluetoothManager.adapter

        if (!bluetoothAdapter.isEnabled) {
            statusText.text = "Bluetooth is not enabled"
            return
        }

        bluetoothLeScanner = bluetoothAdapter.bluetoothLeScanner
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
            val granted = permissions.entries.all { it.value }
            if (granted) startScan()
            else Toast.makeText(this, "Permissions denied", Toast.LENGTH_SHORT).show()
        }

    private fun checkPermissionsAndScan() {
        val permissions = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions += listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        }
        permissionLauncher.launch(permissions.toTypedArray())
    }

    private fun startScan() {
        val filter = ScanFilter.Builder().build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                result?.device?.let { device ->
                    Log.d("BLE_SCAN", "Found device: ${device.name} [${device.address}]")
                    if (device.name?.startsWith(DEVICE_NAME_PREFIX) == true) {
                        stopScan(this)
                        connectToDevice(device)
                    }
                }
            }
        }

        handler.postDelayed({ stopScan(callback) }, SCAN_PERIOD)
        bluetoothLeScanner.startScan(listOf(filter), settings, callback)
        statusText.text = "Scanning for $DEVICE_NAME_PREFIX..."
    }

    private fun stopScan(callback: ScanCallback) {
        bluetoothLeScanner.stopScan(callback)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.d("BLE_LOG", "Connected to ${gatt.device.address}")
                statusText.post { statusText.text = "Connected, discovering services..." }
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.d("BLE_LOG", "Disconnected from device")
                statusText.post { statusText.text = "Disconnected" }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            Log.d("BLE_LOG", "Services discovered:")
            val sb = StringBuilder()
            gatt.services.forEach { service ->
                Log.d("BLE_LOG", "  Service: ${service.uuid}")
                sb.append("Service: ${service.uuid}\n")
                service.characteristics.forEach { characteristic ->
                    val props = characteristic.properties
                    val readableProps = mutableListOf<String>()
                    if ((props and BluetoothGattCharacteristic.PROPERTY_READ) != 0) readableProps += "READ"
                    if ((props and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) readableProps += "WRITE"
                    if ((props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) readableProps += "WRITE_NO_RESP"
                    if ((props and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) readableProps += "NOTIFY"
                    if ((props and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) readableProps += "INDICATE"
                    val line = "  Characteristic: ${characteristic.uuid} [${readableProps.joinToString()}]"
                    Log.d("BLE_LOG", line)
                    sb.append("$line\n")
                }
            }
            runOnUiThread {
                logTextView.append(sb.toString())
                logScrollView.post { logScrollView.fullScroll(ScrollView.FOCUS_DOWN) }
                statusText.text = "Services discovered"
            }
        }
    }

    private fun connectToDevice(device: BluetoothDevice) {
        statusText.text = "Connecting to ${device.name}..."
        bluetoothGatt = device.connectGatt(this, false, gattCallback)
    }

    private fun disconnectDevice() {
        bluetoothGatt?.apply {
            disconnect()
            close()
        }
        bluetoothGatt = null
        statusText.text = "Disconnected manually"
    }

    private fun writeCommandNow(data: ByteArray) {
        val service = bluetoothGatt?.getService(SERVICE_UUID)
        val writeChar = service?.getCharacteristic(WRITE_UUID)
        if (writeChar != null) {
            writeChar.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            writeChar.value = data
            val success = bluetoothGatt?.writeCharacteristic(writeChar) ?: false
            statusText.text = "Sent command: ${data.joinToString { String.format("%02X", it) }}"
            Log.d("BLE_LOG", "Write result: $success")
        } else {
            statusText.text = "Write characteristic not available"
        }
    }
}
