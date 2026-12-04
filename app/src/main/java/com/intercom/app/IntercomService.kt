
package com.intercom.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.AudioDeviceInfo
import android.media.MediaRecorder
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

class IntercomService : Service() {

    companion object {
        const val DISCOVERY_PORT = 45454
        const val AUDIO_PORT = 45455
        const val SAMPLE_RATE = 16000
        const val CHUNK = 1280 // 40 мс, моно 16 бит
        const val MAX_HOPS = 3 // максимум ретрансляций через мост

        @Volatile var instance: IntercomService? = null
        var onEvent: ((String, String) -> Unit)? = null
    }

    class Peer(val ip: String) {
        var socket: Socket? = null
        var output: OutputStream? = null
        var input: InputStream? = null
        @Volatile var name: String = ip
        @Volatile var lastAudioTime = 0L
        @Volatile var alive = true
    }

    class DeviceInfo(val ip: String, var name: String) {
        @Volatile var lastSeen = 0L
    }

    private var audioRecord: AudioRecord? = null
    private var headsetType = -1
    private var headsetPlug: BroadcastReceiver? = null
    private var audioTrack: AudioTrack? = null
    private var focusRequest: AudioFocusRequest? = null
    private var audioManager: AudioManager? = null
    private var serverSocket: ServerSocket? = null
    private var discoverySocket: DatagramSocket? = null
    private var mcLock: WifiManager.MulticastLock? = null
    private var callListener: PhoneStateListener? = null
    private val sendLock = Any()
    @Volatile private var running = false
    @Volatile private var voiceActive = false
    @Volatile private var silenceSince = 0L
    @Volatile private var sleeping = false      // эфир спит, пока идёт телефонный звонок
    private val peers = ConcurrentHashMap<String, Peer>()
    private val devices = ConcurrentHashMap<String, DeviceInfo>()
    private val signal = ConcurrentHashMap<String, Long>()   // ip -> последний пинг, мс
    private val pingSent = ConcurrentHashMap<String, Long>() // ip -> время отправки пинга
    private var lastPing = 0L
    private var myIp: String? = null
    private val myId: Int = java.util.Random().nextInt()
    private var lastLvl = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var boostUntil = 0L
    private var lastBroadcast = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        myIp = detectIp()
        try {
            val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            mcLock = wifi.createMulticastLock("intercom").apply {
                setReferenceCounted(false); acquire()
            }
        } catch (_: Exception) {}
        showNotification()
        startServer()
        startDiscovery()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "com.intercom.app.STOP_SERVICE") {
            stopSelf()
            return START_NOT_STICKY
        }
        startAir()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        instance = null
        stopAir()
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        try { discoverySocket?.close() } catch (_: Exception) {}
        try { mcLock?.release() } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun showNotification() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel("intercom_air", "Интерком", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notif: Notification = NotificationCompat.Builder(this, "intercom_air")
            .setContentTitle("Интерком — эфир включён")
            .setContentText("Микрофон активен. Музыка под контролем.")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(1, notif)
        }
    }

    /* ---------------- ЭФИР: микрофон, детектор речи, аудиофокус ---------------- */

    fun startAir() {
        if (running) return
        running = true
        setupMic()
        registerCallListener()
        registerHeadsetListener()
        Thread { micLoop() }.start()
        emit("airOn", "")
    }

    private fun setupMic() {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION, SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 4
        )
        routeToHeadset()
        try { audioRecord?.startRecording() } catch (_: Exception) {}
        /* Bluetooth-SCO поднимается 1-2 секунды: перепроверяем маршрут, когда гарнитура готова */
        mainHandler.postDelayed({ if (running) routeToHeadset() }, 800)
        mainHandler.postDelayed({ if (running) routeToHeadset() }, 2000)
    }

    /* голос берём с микрофона наушников: Bluetooth-гарнитура -> проводные -> телефон */
    private fun routeToHeadset() {
        try {
            val rec = audioRecord ?: return
            val am = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
            val devs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            var picked: AudioDeviceInfo? = null
            for (d in devs) { if (d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) { picked = d; break } }
            if (picked == null) {
                for (d in devs) { if (d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET) { picked = d; break } }
            }
            if (picked != null) {
                if (picked.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) startSco()
                /* современный API надёжно переводит на гарнитуру и микрофон, и вывод */
                if (Build.VERSION.SDK_INT >= 31) {
                    try { am.setCommunicationDevice(picked) } catch (_: Exception) {}
                }
                try { rec.preferredDevice = picked } catch (_: Exception) {}
                headsetType = picked.type
            } else {
                headsetType = -1
                stopSco()
                if (Build.VERSION.SDK_INT >= 31) {
                    try { am.clearCommunicationDevice() } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {}
    }

    private fun startSco() {
        try {
            val am = getSystemService(AUDIO_SERVICE) as AudioManager
            if (!am.isBluetoothScoOn) { am.startBluetoothSco(); am.isBluetoothScoOn = true }
        } catch (_: Exception) {}
    }

    private fun stopSco() {
        try {
            val am = getSystemService(AUDIO_SERVICE) as AudioManager
            if (am.isBluetoothScoOn) { am.stopBluetoothSco(); am.isBluetoothScoOn = false }
        } catch (_: Exception) {}
    }

    /* при подключении/отключении наушников маршрут перестраивается на ходу */
    private fun registerHeadsetListener() {
        if (headsetPlug != null) return
        headsetPlug = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                if (running) {
                    try { audioRecord?.stop() } catch (_: Exception) {}
                    try { audioRecord?.release() } catch (_: Exception) {}
                    setupMic()
                }
            }
        }
        registerReceiver(headsetPlug, IntentFilter(Intent.ACTION_HEADSET_PLUG))
    }

    private fun unregisterHeadsetListener() {
        try { headsetPlug?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        headsetPlug = null
    }

    fun stopAir() {
        running = false
        unregisterCallListener()
        unregisterHeadsetListener()
        stopSco()
        releaseVoiceFocus()
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        stopSelf()
        emit("airOff", "")
    }

    /* чувствительность 1..10 -> порог срабатывания */
    private fun threshold(): Int = 3200 - AirConfig.sensitivity * 270

    private fun micLoop() {
        val buf = ShortArray(CHUNK / 2)
        while (running) {
            if (sleeping) { try { Thread.sleep(50) } catch (_: Exception) {}; continue }
            val n = try { audioRecord?.read(buf, 0, buf.size) ?: break } catch (_: Exception) { break }
            if (n <= 0) continue
            if (sleeping) continue
            val now = System.currentTimeMillis()
            var sum = 0.0
            for (i in 0 until n) { val s = buf[i].toDouble(); sum += s * s }
            val rms = sqrt(sum / n)
            val loud = rms > threshold()

            if (loud) {
                silenceSince = 0
                if (!voiceActive) {
                    voiceActive = true
                    requestVoiceFocus()
                    emit("voiceStart", "self")
                }
                /* отдаём голос абонентам (полудуплекс: пока чужой голос — не шлём, чтобы не было эха) */
                if (!peerSpeaking(now)) {
                    val bytes = shortsToBytes(buf, n)
                    for (p in peers.values) sendFrame(p, bytes, myId, 0)
                }
                if (now - lastLvl > 120) { lastLvl = now; emit("level", rms.toInt().toString()) }
            } else if (voiceActive) {
                if (silenceSince == 0L) silenceSince = now
                val delayMs = AirConfig.delaySec * 1000L
                if (now - silenceSince > delayMs && !peerSpeaking(now)) {
                    voiceActive = false
                    releaseVoiceFocus()
                    emit("voiceEnd", "")
                }
            }
        }
    }

    private fun peerSpeaking(now: Long): Boolean {
        for (p in peers.values) if (now - p.lastAudioTime < 600) return true
        return false
    }

    private fun requestVoiceFocus() {
        val am = audioManager ?: return
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { }
            .build()
        am.requestAudioFocus(focusRequest!!)
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        am.isSpeakerphoneOn = false
    }

    private fun releaseVoiceFocus() {
        try { focusRequest?.let { audioManager?.abandonAudioFocusRequest(it) } } catch (_: Exception) {}
        focusRequest = null
        try { audioManager?.mode = AudioManager.MODE_NORMAL } catch (_: Exception) {}
    }

    /* ---------------- МОСТ СВЯЗИ: ретрансляция голоса через соседние устройства ----------------
       Каждый голосовой кадр несёт 7-байтовую шапку: длина, идентификатор источника,
       счётчик пересылок. Если у двух устройств нет прямой связи или сигнал слабый,
       промежуточные устройства пересылают кадр дальше (до MAX_HOPS раз).
       Свой голос по своему идентификатору гасится на месте — зацикливание исключено. */

    private fun sendFrame(p: Peer, pcm: ByteArray, srcId: Int, hops: Int) {
        if (pcm.isEmpty()) return
        val len = pcm.size
        val frame = ByteArray(len + 7)
        frame[0] = ((len shr 8) and 0xFF).toByte()
        frame[1] = (len and 0xFF).toByte()
        frame[2] = ((srcId shr 24) and 0xFF).toByte()
        frame[3] = ((srcId shr 16) and 0xFF).toByte()
        frame[4] = ((srcId shr 8) and 0xFF).toByte()
        frame[5] = (srcId and 0xFF).toByte()
        frame[6] = hops.toByte()
        System.arraycopy(pcm, 0, frame, 7, pcm.size)
        try {
            synchronized(sendLock) { p.output?.write(frame); p.output?.flush() }
        } catch (_: Exception) { dropPeer(p.ip) }
    }

    /* ---------------- ПРИЁМ ГОЛОСА ОТ АБОНЕНТОВ ---------------- */

    private fun ensureTrack() {
        if (audioTrack == null) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            val bufSize = AudioTrack.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(fmt)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(bufSize * 2)
                .build()
            audioTrack?.play()
        }
    }

    private fun playChunk(b: ByteArray, len: Int) {
        ensureTrack()
        try { audioTrack?.setVolume(AirConfig.speechVolume / 100f) } catch (_: Exception) {}
        audioTrack?.write(b, 0, len)
    }

    private fun startServer() {
        Thread {
            try {
                serverSocket = ServerSocket(AUDIO_PORT)
                while (true) {
                    val s = serverSocket!!.accept()
                    val ip = s.inetAddress.hostAddress ?: continue
                    /* защита от дублей: если канал с этим устройством уже есть — лишний закрываем */
                    val existing = peers[ip]
                    if (existing != null && existing.alive) {
                        try { s.close() } catch (_: Exception) {}
                        continue
                    }
                    val p = Peer(ip)
                    p.socket = s; p.output = s.getOutputStream(); p.input = s.getInputStream()
                    /* представляемся и читаем имя собеседника */
                    try {
                        val nb = ByteArray(64)
                        val me = displayName().toByteArray()
                        System.arraycopy(me, 0, nb, 0, minOf(64, me.size))
                        p.output!!.write(nb); p.output!!.flush()
                        val rb = ByteArray(64)
                        readFully(p.input!!, rb)
                        p.name = String(rb).trim('\u0000').trim()
                    } catch (_: Exception) {}
                    peers[ip] = p
                    emit("connected", peerJson(p))
                    Thread { readPeer(p) }.start()
                }
            } catch (_: Exception) {}
        }.apply { isDaemon = true }.start()
    }

    fun connectTo(ip: String) {
        /* защита от дублей: канал между этой парой уже есть — второй не создаём */
        val ex = peers[ip]
        if (ex != null && ex.alive && ex.socket?.isClosed == false) return
        Thread {
            try {
                val s = Socket()
                s.connect(InetSocketAddress(ip, AUDIO_PORT), 5000)
                val p = Peer(ip)
                p.socket = s; p.output = s.getOutputStream(); p.input = s.getInputStream()
                val nb = ByteArray(64)
                val me = displayName().toByteArray()
                System.arraycopy(me, 0, nb, 0, minOf(64, me.size))
                p.output!!.write(nb); p.output!!.flush()
                val rb = ByteArray(64)
                readFully(p.input!!, rb)
                p.name = String(rb).trim('\u0000').trim()
                peers[ip] = p
                emit("connected", peerJson(p))
                Thread { readPeer(p) }.start()
            } catch (e: Exception) {
                emit("connectFailed", ip)
            }
        }.start()
    }

    fun disconnectPeer(ip: String) {
        peers.remove(ip)?.let { p ->
            p.alive = false
            try { p.socket?.close() } catch (_: Exception) {}
        }
        emit("disconnected", JSONObject().put("ip", ip).put("by", "you").toString())
    }

    private fun dropPeer(ip: String) {
        peers.remove(ip)?.let { p ->
            p.alive = false
            try { p.socket?.close() } catch (_: Exception) {}
        }
        emit("disconnected", JSONObject().put("ip", ip).put("by", "lost").toString())
    }

    private fun readPeer(p: Peer) {
        val hdr = ByteArray(7)
        val buf = ByteArray(CHUNK * 4)
        try {
            while (p.alive && running) {
                readFully(p.input!!, hdr)
                val len = ((hdr[0].toInt() and 0xFF) shl 8) or (hdr[1].toInt() and 0xFF)
                if (len <= 0 || len > CHUNK * 4) break
                val srcId = ((hdr[2].toInt() and 0xFF) shl 24) or ((hdr[3].toInt() and 0xFF) shl 16) or
                            ((hdr[4].toInt() and 0xFF) shl 8) or (hdr[5].toInt() and 0xFF)
                val hops = hdr[6].toInt() and 0xFF
                readFully(p.input!!, buf, len)
                if (srcId == myId) continue // собственный голос вернулся через мост — гасим
                val now = System.currentTimeMillis()
                p.lastAudioTime = now
                if (sleeping) continue     // во время звонка чужой голос не играет и не ретранслируется
                /* мост: передаём голос дальше соседям (кроме того, от кого пришёл) */
                if (AirConfig.bridge && hops < MAX_HOPS) {
                    for (q in peers.values) if (q.ip != p.ip) sendFrame(q, buf, srcId, hops + 1)
                }
                if (!voiceActive) {
                    voiceActive = true
                    silenceSince = 0
                    requestVoiceFocus()
                    emit("peerTalk", peerJson(p))
                }
                playChunk(buf, len)
            }
        } catch (_: Exception) {}
        dropPeer(p.ip)
    }

    private fun peerJson(p: Peer): String =
        JSONObject().put("ip", p.ip).put("name", p.name).toString()

    fun devicesJson(): String {
        val arr = JSONArray()
        val now = System.currentTimeMillis()
        for (d in devices.values) {
            if (now - d.lastSeen > 15000) continue
            val o = JSONObject().put("ip", d.ip).put("name", d.name)
            signal[d.ip]?.let { o.put("rtt", it) }
            arr.put(o)
        }
        return arr.toString()
    }

    /* ---------------- СОН ПРИ ТЕЛЕФОННЫХ ЗВОНКАХ ----------------
       Пока идёт звонок (входящий или исходящий) — эфир спит: микрофон выключен,
       аудиофокус отпущен (музыка играет), голос не ретранслируется.
       Звонок закончился — эфир просыпается сам. */

    private fun registerCallListener() {
        if (!AirConfig.sleepOnCall) return
        val tm = getSystemService(TELEPHONY_SERVICE) as? TelephonyManager ?: return
        try {
            @Suppress("DEPRECATION")
            val l = object : PhoneStateListener() {
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    when (state) {
                        TelephonyManager.CALL_STATE_IDLE -> wakeUp()
                        else -> sleepNow()
                    }
                }
            }
            tm.listen(l, PhoneStateListener.LISTEN_CALL_STATE)
            callListener = l
        } catch (_: Exception) {}
    }

    private fun unregisterCallListener() {
        try {
            val tm = getSystemService(TELEPHONY_SERVICE) as? TelephonyManager
            @Suppress("DEPRECATION")
            tm?.listen(callListener, PhoneStateListener.LISTEN_NONE)
        } catch (_: Exception) {}
        callListener = null
    }

    fun sleepNow() {
        if (!AirConfig.sleepOnCall || sleeping || !running) return
        sleeping = true
        releaseVoiceFocus()
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        emit("sleep", "")
    }

    fun wakeUp() {
        if (!sleeping || !running) return
        sleeping = false
        voiceActive = false
        silenceSince = 0
        setupMic()
        emit("wake", "")
    }

    /* ---------------- ПОИСК УСТРОЙСТВ (UDP-широковещательный) ---------------- */

    private fun startDiscovery() {
        Thread {
            try {
                discoverySocket = DatagramSocket(DISCOVERY_PORT).apply {
                    broadcast = true; soTimeout = 1000
                }
                val buf = ByteArray(256)
                while (true) {
                    /* кнопка «Найти устройства» включает усиленный поиск на 15 секунд */
                    if (AirConfig.wantDiscovery) {
                        boostUntil = System.currentTimeMillis() + 15000
                        AirConfig.wantDiscovery = false
                    }
                    val nowB = System.currentTimeMillis()
                    /* автообнаружение: всегда, пока включён эфир; после кнопки — раз в секунду */
                    if (running && nowB - lastBroadcast > (if (nowB < boostUntil) 1000L else 10000L)) {
                        lastBroadcast = nowB
                        try {
                            val msg = "INTERCOM_DISCOVERY".toByteArray()
                            discoverySocket!!.send(
                                DatagramPacket(msg, msg.size,
                                    InetAddress.getByName("255.255.255.255"), DISCOVERY_PORT)
                            )
                        } catch (_: Exception) {}
                    }
                    /* замер качества связи: пингуем известные устройства каждые 3 секунды */
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastPing > 3000) {
                        lastPing = nowMs
                        for (d in devices.values) {
                            if (nowMs - d.lastSeen > 20000) continue
                            try {
                                val pm = "INTERCOM_PING".toByteArray()
                                pingSent[d.ip] = System.nanoTime()
                                discoverySocket!!.send(
                                    DatagramPacket(pm, pm.size, InetAddress.getByName(d.ip), DISCOVERY_PORT)
                                )
                            } catch (_: Exception) {}
                        }
                    }
                    try {
                        val pkt = DatagramPacket(buf, buf.size)
                        discoverySocket!!.receive(pkt)
                        val text = String(pkt.data, 0, pkt.length)
                        val from = pkt.address.hostAddress ?: continue
                        if (text == "INTERCOM_DISCOVERY" && from != myIp) {
                            /* симметрия: сосед находит нас — и мы заносим его в свой список */
                            devices.getOrPut(from) { DeviceInfo(from, from) }
                                .lastSeen = System.currentTimeMillis()
                            val reply = "INTERCOM_HERE:${displayName()}".toByteArray()
                            discoverySocket!!.send(
                                DatagramPacket(reply, reply.size, pkt.address, DISCOVERY_PORT)
                            )
                        } else if (text.startsWith("INTERCOM_HERE:")) {
                            val name = text.substringAfter("INTERCOM_HERE:")
                            val d = devices.getOrPut(from) { DeviceInfo(from, name) }
                            d.lastSeen = System.currentTimeMillis()
                            emit("deviceFound",
                                JSONObject().put("ip", from).put("name", name).toString())
                        } else if (text == "INTERCOM_PING" && from != myIp) {
                            /* соседи пингуют нас — отвечаем своим именем */
                            val reply = "INTERCOM_PONG:${displayName()}".toByteArray()
                            discoverySocket!!.send(
                                DatagramPacket(reply, reply.size, pkt.address, DISCOVERY_PORT)
                            )
                        } else if (text.startsWith("INTERCOM_PONG:") && from != myIp) {
                            /* пришёл ответ на наш пинг: считаем задержку — это и есть качество связи */
                            val t0 = pingSent.remove(from)
                            if (t0 != null) {
                                val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1)
                                signal[from] = ms
                                val name = text.substringAfter("INTERCOM_PONG:")
                                devices.getOrPut(from) { DeviceInfo(from, name) }.also {
                                    it.lastSeen = System.currentTimeMillis()
                                    if (name.isNotEmpty()) it.name = name
                                }
                                emit("signal",
                                    JSONObject().put("ip", from).put("ms", ms).put("name", name).toString())
                            }
                        }
                    } catch (_: Exception) {}
                }
            } catch (_: Exception) {}
        }.apply { isDaemon = true }.start()
    }

    private fun detectIp(): String? {
        return try {
            val en = NetworkInterface.getNetworkInterfaces()
            while (en.hasMoreElements()) {
                val n = en.nextElement()
                for (a in n.inetAddresses) {
                    if (!a.isLoopbackAddress && a is Inet4Address) return a.hostAddress
                }
            }
            null
        } catch (_: Exception) { null }
    }

    /* имя этого устройства: пользовательское, если задано, иначе модель телефона */
    private fun displayName(): String {
        val n = AirConfig.deviceName.trim()
        return if (n.isNotEmpty()) n.take(60) else (android.os.Build.MODEL ?: "Устройство")
    }

    private fun shortsToBytes(buf: ShortArray, n: Int): ByteArray {
        val out = ByteArray(n * 2)
        for (i in 0 until n) {
            val v = buf[i].toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun readFully(input: InputStream, b: ByteArray, count: Int) {
        var off = 0
        while (off < count) {
            val r = input.read(b, off, count - off)
            if (r <= 0) break
            off += r
        }
    }

    private fun readFully(input: InputStream, b: ByteArray) = readFully(input, b, b.size)

    private fun emit(type: String, data: String) {
        onEvent?.invoke(type, data)
    }
}
