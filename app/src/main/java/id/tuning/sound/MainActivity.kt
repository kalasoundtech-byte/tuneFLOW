package id.tuning.sound

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.media.*
import android.media.audiofx.*
import android.os.*
import android.view.View
import android.view.WindowManager
import android.widget.*
import kotlin.math.*

const val SR = 48000
const val N = 16384
const val B = 28
val FC = DoubleArray(B) { 1000.0 * 2.0.pow((it - 15) / 3.0) } // 31 Hz - 16 kHz, 1/3 oktaf

val NAMA = arrayOf("31.5","40","50","63","80","100","125","160","200","250","315","400","500","630","800","1k","1.25k","1.6k","2k","2.5k","3.15k","4k","5k","6.3k","8k","10k","12.5k","16k")
val OUTS = arrayOf("ST (main)", "AUX mono", "AUX stereo")

class MainActivity : Activity() {
    private var mixer = 0
    private var out = 0
    private var geq = false
    private val points = mutableListOf<DoubleArray>()
    private val pointOk = BooleanArray(B) { true }
    private lateinit var eqBtn: Button
    private lateinit var pointBtn: Button
    @Volatile private var recording = false
    @Volatile private var noiseOn = false
    @Volatile private var reset = false
    private var hold = false
    private var live = true
    private val power = DoubleArray(B)
    private var noise: DoubleArray? = null
    private var cal = DoubleArray(B)
    private var frames = 0
    private lateinit var graph: Graph
    private lateinit var info: TextView
    private val prefs by lazy { getSharedPreferences("cal", Context.MODE_PRIVATE) }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs.getString(Build.MODEL, null)?.split(",")?.let { l -> cal = DoubleArray(B) { l[it].toDouble() } }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24) }
        root.addView(TextView(this).apply {
            text = "tuneFLOW\nHP: ${Build.MANUFACTURER} ${Build.MODEL}" + if (prefs.contains(Build.MODEL)) " (terkalibrasi)" else " (belum kalibrasi)"
        })
        fun button(t: String, f: (Button) -> Unit) = root.addView(Button(this).apply { text = t; setOnClickListener { f(this) } })
        button("Pink noise: MATI") { noiseOn = !noiseOn; it.text = "Pink noise: " + if (noiseOn) "NYALA" else "MATI"; if (noiseOn) playPink() }
        button("1. Ukur suara ruangan (noise mati)") { if (frames > 10) { noise = power.copyOf(); toast("Noise ruangan tersimpan"); reset = true } }
        button("2. Tahan / lanjut") { hold = !hold; if (!hold) reset = true }
        button("Target: LIVE") { live = !live; it.text = if (live) "Target: LIVE" else "Target: FLAT"; refresh() }
        button("Kalibrasi (pakai speaker acuan flat)") {
            if (frames > 30) {
                val raw = relative(db(power))
                cal = raw
                prefs.edit().putString(Build.MODEL, raw.joinToString(",")).apply()
                toast("Kalibrasi tersimpan"); refresh()
            } else toast("Tunggu beberapa detik")
        }
        button("Hapus kalibrasi") { cal = DoubleArray(B); prefs.edit().remove(Build.MODEL).apply(); refresh() }
        button("Mixer: Yamaha TF5") { mixer = 1 - mixer; it.text = "Mixer: " + if (mixer == 0) "Yamaha TF5" else "Umum"; fixEq() }
        button("Output: ST (main)") { out = (out + 1) % 3; it.text = "Output: " + OUTS[out]; fixEq() }
        button("EQ: PEQ 4 band") { geq = !geq; fixEq() }
        eqBtn = root.getChildAt(root.childCount - 1) as Button
        button("Simpan titik ukur (0)") {
            if (frames > 30) {
                points.add(relative(db(power)))
                for (i in 0 until B) pointOk[i] = pointOk[i] && clear(i)
                it.text = "Simpan titik ukur (${points.size})"
                hold = false; reset = true
                toast("Tersimpan. Pindahkan HP ke titik lain"); refresh()
            } else toast("Tunggu beberapa detik")
        }
        pointBtn = root.getChildAt(root.childCount - 1) as Button
        button("Reset titik ukur") { points.clear(); pointOk.fill(true); pointBtn.text = "Simpan titik ukur (0)"; reset = true; hold = false }
        button("Impor file kalibrasi mic (.txt)") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 2)
        }
        graph = Graph(this)
        root.addView(graph, LinearLayout.LayoutParams(-1, 650))
        info = TextView(this).apply { textSize = 16f }
        root.addView(info)
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    override fun onStart() {
        super.onStart()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) record()
        else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
    }
    override fun onRequestPermissionsResult(c: Int, p: Array<String>, r: IntArray) {
        if (r.firstOrNull() == PackageManager.PERMISSION_GRANTED) record() else toast("Izin mic diperlukan")
    }
    override fun onStop() { recording = false; noiseOn = false; super.onStop() }

    private fun record() {
        if (recording) return
        recording = true
        Thread {
            val am = getSystemService(AUDIO_SERVICE) as AudioManager
            val src = if (am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true")
                MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.VOICE_RECOGNITION
            val rec = AudioRecord(src, SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT, N * 8)
            am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                ?.let { rec.preferredDevice = it }
            AutomaticGainControl.create(rec.audioSessionId)?.enabled = false
            NoiseSuppressor.create(rec.audioSessionId)?.enabled = false
            AcousticEchoCanceler.create(rec.audioSessionId)?.enabled = false
            val buf = FloatArray(N)
            rec.startRecording()
            while (recording) {
                if (rec.read(buf, 0, N, AudioRecord.READ_BLOCKING) < N) break
                val re = DoubleArray(N) { buf[it] * (0.5 - 0.5 * cos(2 * PI * it / (N - 1))) }
                val im = DoubleArray(N)
                fft(re, im)
                val now = bands(re, im)
                runOnUiThread {
                    if (reset) { frames = 0; reset = false }
                    if (!hold) {
                        frames++
                        val a = max(1.0 / frames, 0.05)
                        for (i in 0 until B) power[i] += a * (now[i] - power[i])
                        refresh()
                    }
                }
            }
            rec.stop(); rec.release()
        }.start()
    }

    private fun bands(re: DoubleArray, im: DoubleArray): DoubleArray {
        val w = SR.toDouble() / N
        return DoubleArray(B) { b ->
            val lo = FC[b] * 2.0.pow(-1.0 / 6); val hi = FC[b] * 2.0.pow(1.0 / 6)
            var sum = 0.0
            for (k in (lo / w).toInt()..(hi / w).toInt() + 1) {
                val part = (min(hi, (k + .5) * w) - max(lo, (k - .5) * w)) / w
                if (part > 0) sum += part * (re[k] * re[k] + im[k] * im[k])
            }
            sum + 1e-12
        }
    }

    private fun fft(re: DoubleArray, im: DoubleArray) {
        var j = 0
        for (i in 1 until N) {
            var bit = N shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j or bit
            if (i < j) { re[i] = re[j].also { re[j] = re[i] } }
        }
        var len = 2
        while (len <= N) {
            val ang = -2 * PI / len
            for (k in 0 until len / 2) {
                val c = cos(ang * k); val s = sin(ang * k)
                var i = k
                while (i < N) {
                    val m = i + len / 2
                    val r = re[m] * c - im[m] * s; val q = re[m] * s + im[m] * c
                    re[m] = re[i] - r; im[m] = im[i] - q
                    re[i] += r; im[i] += q
                    i += len
                }
            }
            len *= 2
        }
    }

    private fun db(p: DoubleArray) = DoubleArray(B) { 10 * log10(p[it]) }
    // 0 dB = rata-rata 200 Hz - 4 kHz
    private fun relative(d: DoubleArray): DoubleArray { val m = (8..21).sumOf { d[it] } / 14; return DoubleArray(B) { d[it] - m } }
    private fun target(f: Double) = if (!live) 0.0 else when {
        f < 80 -> 6.0
        f < 200 -> 6.0 * ln(200 / f) / ln(2.5)
        f > 2000 -> -1.0 * ln(f / 2000) / ln(2.0)
        else -> 0.0
    }

    private fun clear(i: Int) = noise?.let { 10 * log10(power[i] / it[i]) > 10 } ?: true

    private fun fixEq() {
        if (mixer == 0 && out == 2 && geq) { geq = false; toast("AUX stereo TF5 tidak punya GEQ") }
        eqBtn.text = if (geq) "EQ: GEQ (slider)" else "EQ: PEQ 4 band"
        refresh()
    }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (req != 2 || res != RESULT_OK) return
        val rows = try {
            contentResolver.openInputStream(uri)!!.bufferedReader().readLines().mapNotNull { line ->
                val v = line.trim().split(Regex("[\\s,;]+"))
                val f = v.getOrNull(0)?.toDoubleOrNull(); val d = v.getOrNull(1)?.toDoubleOrNull()
                if (f != null && d != null && f > 0) f to d else null
            }
        } catch (e: Exception) { emptyList<Pair<Double, Double>>() }
        if (rows.size < 10) { toast("File tidak terbaca (format: frekuensi dB)"); return }
        cal = relative(DoubleArray(B) { i -> rows.minByOrNull { abs(ln(it.first / FC[i])) }!!.second })
        prefs.edit().putString(Build.MODEL, cal.joinToString(",")).apply()
        toast("Kalibrasi diimpor"); refresh()
    }

    private fun refresh() {
        if (frames == 0 && points.isEmpty()) return
        val x = if (points.isEmpty()) relative(db(power)) else DoubleArray(B) { i -> points.sumOf { it[i] } / points.size }
        val diff = relative(DoubleArray(B) { x[it] - cal[it] - target(FC[it]) })
        val ok = BooleanArray(B) { if (points.isEmpty()) clear(it) else pointOk[it] }
        graph.diff = diff; graph.ok = ok; graph.invalidate()
        // lubang sempit: jauh di bawah kedua tetangganya
        val hole = BooleanArray(B) { it in 1 until B - 1 && diff[it] < -3 && diff[it - 1] - diff[it] > 5 && diff[it + 1] - diff[it] > 5 }
        fun sign(i: Int) = if (!ok[i] || hole[i] || abs(diff[i]) <= 3) 0 else if (diff[i] > 0) 1 else -1
        fun gain(d: Double) = (-d).coerceIn(-6.0, 3.0)
        info.text = buildString {
            append("SARAN ${if (geq) "GEQ" else "PEQ"} - ${OUTS[out]}\n")
            append(if (points.isEmpty()) "(1 titik, sementara)\n" else "(rata-rata ${points.size} titik)\n")
            if (geq) {
                val list = (1..26).filter { sign(it) != 0 }.sortedByDescending { abs(diff[it]) }.take(15).sorted()
                for (i in list) append("Slider %s Hz: %+.0f dB\n".format(NAMA[i], gain(diff[i])))
                if (list.isEmpty()) append("Tidak perlu diubah.\n")
            } else {
                val areas = mutableListOf<IntRange>()
                var i = 1
                while (i <= 26) {
                    var j = i
                    if (sign(i) != 0) { while (j < 26 && sign(j + 1) == sign(i)) j++; areas.add(i..j) }
                    i = j + 1
                }
                val top = areas.sortedByDescending { r -> r.sumOf { abs(diff[it]) } }.take(4).sortedBy { it.first }
                for ((n, r) in top.withIndex()) {
                    val f = sqrt(FC[r.first] * FC[r.last])
                    val width = FC[r.last] * 2.0.pow(1.0 / 6) - FC[r.first] * 2.0.pow(-1.0 / 6)
                    val q = (f / width).coerceIn(0.5, 8.0)
                    append("Band %d: %.0f Hz, %+.0f dB, Q %.1f\n".format(n + 1, f, gain(r.sumOf { diff[it] } / r.count()), q))
                }
                if (top.isEmpty()) append("Tidak perlu diubah.\n")
            }
            for (i in 1..26) if (hole[i]) append("${NAMA[i]} Hz: lubang sempit, jangan di-boost.\n")
            if (abs(diff[0]) > 6 || abs(diff[27]) > 6) append("31.5 Hz / 16 kHz meragukan untuk mic HP, diabaikan.\n")
            append("Ubah bertahap, lalu ukur ulang.")
        }
    }

    private fun playPink() = Thread {
        val t = AudioTrack.Builder()
            .setAudioFormat(AudioFormat.Builder().setSampleRate(SR).setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(32768).build()
        val rnd = java.util.Random()
        val x = FloatArray(2048)
        var a = 0.0; var b = 0.0; var c = 0.0
        t.play()
        while (noiseOn) {
            for (i in x.indices) {
                val w = rnd.nextDouble() * 2 - 1
                a = 0.99765 * a + w * 0.0990460
                b = 0.96300 * b + w * 0.2965164
                c = 0.57000 * c + w * 1.0526913
                x[i] = ((a + b + c + w * 0.1848) * 0.06).toFloat().coerceIn(-1f, 1f)
            }
            t.write(x, 0, x.size, AudioTrack.WRITE_BLOCKING)
        }
        t.stop(); t.release()
    }.start()
}

class Graph(c: Context) : View(c) {
    var diff = DoubleArray(B)
    var ok = BooleanArray(B) { true }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 24f }
    override fun onDraw(cv: Canvas) {
        val w = width / B.toFloat(); val mid = height / 2f; val s = (height / 2f - 40) / 18
        for (d in -12..12 step 6) {
            p.color = if (d == 0) Color.WHITE else Color.DKGRAY
            cv.drawLine(0f, mid - d * s, width.toFloat(), mid - d * s, p)
            cv.drawText("$d dB", 0f, mid - d * s - 4, p)
        }
        for (i in 0 until B) {
            val d = diff[i].coerceIn(-18.0, 18.0).toFloat()
            p.color = when { !ok[i] -> Color.GRAY; d > 3 -> Color.RED; d < -3 -> Color.CYAN; else -> Color.GREEN }
            cv.drawRect(i * w + 2, min(mid, mid - d * s), (i + 1) * w - 2, max(mid, mid - d * s) + 3, p)
        }
        p.color = Color.WHITE
        for ((i, t) in listOf(0 to "31", 6 to "125", 12 to "500", 18 to "2k", 24 to "8k")) cv.drawText(t, i * w, height - 6f, p)
    }
}
