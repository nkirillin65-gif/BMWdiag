package com.bmwdiag.app
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

class MainActivity : ComponentActivity() {

    private val permissions: Array<String>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        else
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    fun requestPermissions() { permissionLauncher.launch(permissions) }

    fun hasPermissions(): Boolean = permissions.all {
        checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { BmwDiagApp(this) }
    }
}

class ElmConnection(private val device: BluetoothDevice) {

    private var socket: BluetoothSocket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null

    fun connect(): Boolean = try {
        val s = try {
            device.createRfcommSocketToServiceRecord(SPP_UUID).also { it.connect() }
        } catch (e: Exception) {
            val m = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
            (m.invoke(device, 1) as BluetoothSocket).also { it.connect() }
        }
        socket = s
        input = s.inputStream
        output = s.outputStream
        send("ATZ"); send("ATE0"); send("ATSP0")
        true
    } catch (e: Exception) {
        close()
        false
    }

    fun close() { try { socket?.close() } catch (_: Exception) {} }

    private fun send(cmd: String): String {
        val out = output ?: return ""
        val inp = input ?: return ""
        out.write((cmd + "\r").toByteArray())
        out.flush()
        val sb = StringBuilder()
        while (true) {
            val c = inp.read()
            if (c == -1 || c.toChar() == '>') break
            sb.append(c.toChar())
        }
        var text = sb.toString().replace('\r', ' ').replace('\n', ' ')
            .replace("SEARCHING...", "").trim()
        if (text.startsWith(cmd, ignoreCase = true)) text = text.substring(cmd.length).trim()
        return text
    }

    private fun dataBytes(pid: String, resp: String, count: Int): List<Int>? {
        val key = "41" + pid.substring(2)
        val hex = resp.uppercase().filter { it.isDigit() || it in 'A'..'F' }
        val idx = hex.indexOf(key)
        if (idx < 0 || hex.length < idx + key.length + 2 * count) return null
        return (0 until count).map {
            hex.substring(idx + key.length + 2 * it, idx + key.length + 2 * (it + 1)).toInt(16)
        }
    }

    fun rpm(): Int? = dataBytes("010C", send("010C"), 2)?.let { (it[0] * 256 + it[1]) / 4 }
    fun speed(): Int? = dataBytes("010D", send("010D"), 1)?.get(0)
    fun coolant(): Int? = dataBytes("0105", send("0105"), 1)?.let { it[0] - 40 }
    fun dtcs(): String = send("03")
}

@SuppressLint("MissingPermission")
@Composable
fun BmwDiagApp(activity: MainActivity) {
    val adapter = remember {
        (activity.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    }
    val scope = rememberCoroutineScope()

    var screen by remember { mutableStateOf("list") }
    var status by remember { mutableStateOf("Выберите адаптер") }
    var conn by remember { mutableStateOf<ElmConnection?>(null) }
    var deviceName by remember { mutableStateOf("") }

    var rpm by remember { mutableStateOf<Int?>(null) }
    var speed by remember { mutableStateOf<Int?>(null) }
    var coolant by remember { mutableStateOf<Int?>(null) }
    var dtcText by remember { mutableStateOf("—") }

    LaunchedEffect(Unit) {
        while (true) {
            val c = conn
            if (c != null) withContext(Dispatchers.IO) {
                rpm = c.rpm(); speed = c.speed(); coolant = c.coolant()
            }
            delay(500)
        }
    }

    if (screen == "list") {
        Column(
            Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState())
        ) {
            Text("BMW Diag", fontSize = 28.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Button(onClick = { activity.requestPermissions() }, modifier = Modifier.fillMaxWidth()) {
                Text("Выдать разрешения")
            }
            Spacer(Modifier.height(8.dp))
            Text(status, fontSize = 14.sp)
            Spacer(Modifier.height(16.dp))
            if (adapter != null && activity.hasPermissions()) {
                val devices = adapter.bondedDevices.toList()
                if (devices.isEmpty()) {
                    Text("Нет сопряжённых устройств. Сопрягите ELM327 в настройках Bluetooth.")
                }
                devices.forEach { d ->
                    OutlinedButton(
                        onClick = {
                            deviceName = d.name ?: d.address
                            status = "Подключение к $deviceName..."
                            scope.launch(Dispatchers.IO) {
                                val c = ElmConnection(d)
                                if (c.connect()) {
                                    conn = c
                                    status = "Подключено: $deviceName"
                                    screen = "dash"
                                } else status = "Не удалось подключиться к $deviceName"
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("${d.name ?: "Без имени"} (${d.address})") }
                    Spacer(Modifier.height(6.dp))
                }
            } else {
                Text("Разрешения не выданы или Bluetooth выключен.")
            }
        }
    } else {
        Column(
            Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState())
        ) {
            Text(deviceName, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(16.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(rpm?.toString() ?: "—", fontSize = 48.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(8.dp))
                Text("об/мин")
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(speed?.toString() ?: "—", fontSize = 48.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(8.dp))
                Text("км/ч")
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(coolant?.toString() ?: "—", fontSize = 48.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(8.dp))
                Text("°C антифриз")
            }
            Spacer(Modifier.height(16.dp))
            Button(onClick = {
                scope.launch(Dispatchers.IO) { dtcText = conn?.dtcs() ?: "Нет соединения" }
            }, modifier = Modifier.fillMaxWidth()) { Text("Прочитать ошибки") }
            Spacer(Modifier.height(8.dp))
            Text("Ответ модуля 03: $dtcText", fontSize = 14.sp)
            Spacer(Modifier.height(16.dp))
            OutlinedButton(onClick = {
                pollingStopped()
                scope.launch(Dispatchers.IO) { conn?.close() }
                conn = null
                screen = "list"
                status = "Отключено"
            }, modifier = Modifier.fillMaxWidth()) { Text("Отключиться") }
        }
    }
}

private fun pollingStopped() {}
