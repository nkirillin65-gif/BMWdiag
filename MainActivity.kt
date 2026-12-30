package com.bmwdiag.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

private fun neededPerms(): List<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
    else
        listOf(Manifest.permission.ACCESS_FINE_LOCATION)

// ---------- Транспорт: ELM327 по Bluetooth ----------

class Elm327(private val socket: BluetoothSocket) : Closeable {
    private val input: InputStream = socket.inputStream
    private val output: OutputStream = socket.outputStream

    fun send(cmd: String) {
        output.write((cmd + "\r").toByteArray())
        output.flush()
    }

    fun readResponse(): String {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) throw IllegalStateException("Адаптер отключился")
            val c = b.toChar()
            if (c == '>') break
            sb.append(c)
        }
        return sb.toString()
    }

    fun query(cmd: String): String {
        send(cmd)
        return readResponse()
    }

    fun init() {
        query("ATZ"); Thread.sleep(400)
        query("ATE0")   // без эха
        query("ATL0")   // без переводов строк
        query("ATS1")   // пробелы между байтами
        query("ATSP0")  // автоопределение протокола
    }

    override fun close() {
        socket.close()
    }
}

// ---------- Парсер OBD-II ----------

object Obd {

    private fun hexBytes(response: String): List<Int> =
        response.split(Regex("[\\s>,\\r\\n]+"))
            .filter { it.length == 2 }
            .mapNotNull { it.toIntOrNull(16) }

    private fun dataBytes(response: String): List<Int>? {
        val bytes = hexBytes(response)
        val idx = bytes.indexOf(0x41)          // маркер ответа на режим 01
        if (idx == -1 || idx == bytes.size - 1) return null
        return bytes.subList(idx + 1, bytes.size)
    }

    fun rpm(response: String): Int? =
        dataBytes(response)?.takeIf { it.size >= 2 }?.let { (it[0] * 256 + it[1]) / 4 }

    fun speed(response: String): Int? = dataBytes(response)?.firstOrNull()

    fun coolant(response: String): Int? = dataBytes(response)?.firstOrNull()?.minus(40)

    fun dtcs(response: String): List<String> {
        val bytes = hexBytes(response)
        val start = bytes.indexOfFirst { it == 0x43 || it == 0x44 }
        if (start == -1) return emptyList()
        val data = bytes.subList(start + 1, bytes.size)
        val out = mutableListOf<String>()
        var i = 0
        while (i + 1 < data.size) {
            val a = data[i]
            val b = data[i + 1]
            i += 2
            if (a == 0 && b == 0) continue
            val letter = "PCBU"[(a shr 6) and 0x3]
            out.add("%c%d%X%02X".format(letter, (a shr 4) and 0x3, a and 0xF, b))
        }
        return out
    }
}

// ---------- Activity ----------

class MainActivity : ComponentActivity() {

    private val adapter: BluetoothAdapter? by lazy {
        (getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                BmwApp(
                    adapter = adapter,
                    onRequestPerms = { permLauncher.launch(neededPerms().toTypedArray()) }
                )
            }
        }
    }
}

@Composable
fun BmwApp(adapter: BluetoothAdapter?, onRequestPerms: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var permsOk by remember {
        mutableStateOf(
            neededPerms().all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
        )
    }
    LaunchedEffect(Unit) {
        if (!permsOk) onRequestPerms()
    }

    var devices by remember { mutableStateOf(emptyList<BluetoothDevice>()) }
    var elm by remember { mutableStateOf<Elm327?>(null) }
    var status by remember { mutableStateOf("Нет подключения") }
    var rpm by remember { mutableIntStateOf(-1) }
    var speed by remember { mutableIntStateOf(-1) }
    var coolant by remember { mutableIntStateOf(-99) }
    var dtcs by remember { mutableStateOf(emptyList<String>()) }

    @SuppressLint("MissingPermission")
    fun refreshDevices() {
        if (!permsOk) { onRequestPerms(); return }
        devices = try {
            (adapter?.bondedDevices ?: emptySet()).sortedBy { it.name ?: it.address }
        } catch (e: SecurityException) { emptyList() }
    }

    fun disconnect() {
        try { elm?.close() } catch (_: Exception) {}
        elm = null
        status = "Отключено"
    }

    fun readDtcs() {
        val e = elm ?: return
        scope.launch {
            try {
                val resp = withContext(Dispatchers.IO) { e.query("03") }
                val codes = Obd.dtcs(resp)
                dtcs = codes
                status = if (codes.isEmpty()) "Ошибок не найдено" else "Найдено ошибок: ${codes.size}"
            } catch (t: Throwable) {
                status = "Ошибка чтения: ${t.message}"
            }
        }
    }

    fun connect(device: BluetoothDevice) {
        scope.launch {
            status = "Подключение к ${device.name ?: device.address}…"
            try {
                val socket = withContext(Dispatchers.IO) {
                    val primary = device.createRfcommSocketToServiceRecord(SPP_UUID)
                    try {
                        primary.connect()
                        primary
                    } catch (e: Exception) {
                        primary.close()
                        // запасной канал для дешёвых адаптеров
                        val fallback = device.javaClass
                            .getMethod("createRfcommSocket", Int::class.java)
                            .invoke(device, 1) as BluetoothSocket
                        fallback.connect()
                        fallback
                    }
                }
                val e = Elm327(socket)
                withContext(Dispatchers.IO) { e.init() }
                elm = e
                status = "Подключено: ${device.name ?: device.address}"

                while (isActive) {
                    val cur = elm ?: break
                    try {
                        withContext(Dispatchers.IO) {
                            rpm = Obd.rpm(cur.query("010C")) ?: -1
                            speed = Obd.speed(cur.query("010D")) ?: -1
                            coolant = Obd.coolant(cur.query("0105")) ?: -99
                        }
                    } catch (t: Throwable) {
                        status = "Связь потеряна"
                        elm = null
                        break
                    }
                    delay(500)
                }
            } catch (t: Throwable) {
                status = "Ошибка подключения: ${t.message}"
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("BMW Diag", style = MaterialTheme.typography.headlineMedium)
        Text(status, style = MaterialTheme.typography.bodyMedium)

        if (elm == null) {
            Button(onClick = { refreshDevices() }) {
                Text(if (permsOk) "Показать сопряжённые устройства" else "Выдать разрешения")
            }
            LazyColumn(Modifier.fillMaxWidth()) {
                items(devices) { d ->
                    ListItem(
                        headlineContent = { Text(d.name ?: "(без имени)") },
                        supportingContent = { Text(d.address) },
                        modifier = Modifier.fillMaxWidth().clickable { connect(d) }
                    )
                }
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                Gauge("Обороты", if (rpm < 0) "—" else "$rpm", "об/мин")
                Gauge("Скорость", if (speed < 0) "—" else "$speed", "км/ч")
                Gauge("ОЖ", if (coolant < -40) "—" else "$coolant", "°C")
            }
            Button(onClick = { readDtcs() }) { Text("Прочитать ошибки") }
            if (dtcs.isNotEmpty()) {
                LazyColumn {
                    items(dtcs) { code ->
                        Text(code, modifier = Modifier.padding(4.dp))
                    }
                }
            }
            OutlinedButton(onClick = { disconnect() }) { Text("Отключиться") }
        }
    }
}

@Composable
fun Gauge(label: String, value: String, unit: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Text(value, fontSize = 40.sp, fontWeight = FontWeight.Bold)
        Text(unit, style = MaterialTheme.typography.labelSmall)
    }
}
