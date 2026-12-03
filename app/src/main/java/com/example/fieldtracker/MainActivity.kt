package com.example.fieldtracker

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.media.AudioManager
import android.media.ToneGenerator
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan

const val FIELD = 800          // طول و عرض زمین به متر
const val HALF = FIELD / 2     // نقطه شروع (جای تو) وسط زمین است

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MaterialTheme {
                    Surface(Modifier.fillMaxSize()) { FieldScreen() }
                }
            }
        }
    }
}

class LatLon(val lat: Double, val lon: Double)

/** تبدیل مختصات GPS به متر نسبت به نقطه شروع: (شرق, شمال) */
fun toLocal(o: LatLon, p: LatLon): Pair<Double, Double> {
    val r = 6371000.0
    val dLat = Math.toRadians(p.lat - o.lat)
    val dLon = Math.toRadians(p.lon - o.lon)
    return Pair(dLon * r * cos(Math.toRadians(o.lat)), dLat * r)
}

fun metersBetween(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val dN = (lat2 - lat1) * 111194.93
    val dE = (lon2 - lon1) * 111194.93 * cos(Math.toRadians(lat1))
    return hypot(dE, dN)
}

/** سه بوق پشت سر هم */
suspend fun playThreeBeeps() {
    val tg = try { ToneGenerator(AudioManager.STREAM_ALARM, 100) } catch (e: RuntimeException) { return }
    try {
        repeat(3) {
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 350)
            delay(600)
        }
    } finally {
        tg.release()
    }
}

/** عدد برای نوشتن توی کادر (همیشه با رقم انگلیسی، مثل 12.5 یا 40) */
fun fmtMeters(x: Double): String =
    String.format(Locale.US, "%.1f", x).removeSuffix(".0")

/** رقم‌های فارسی/عربی و ممیز فارسی رو به عدد معمولی تبدیل می‌کنه */
fun normalizeNumber(t: String): String {
    val sb = StringBuilder()
    for (ch in t.trim()) {
        sb.append(
            when (ch) {
                in '۰'..'۹' -> '0' + (ch - '۰')
                in '٠'..'٩' -> '0' + (ch - '٠')
                '٫', '،', ',' -> '.'
                else -> ch
            }
        )
    }
    return sb.toString()
}

/** ---------- نقشه‌ی واقعی (کاشی‌های OpenStreetMap) ---------- */
object TileStore {
    val cache = android.util.LruCache<String, ImageBitmap>(160)
    val inFlight = HashSet<String>()
    val failedAt = HashMap<String, Long>()
    val sem = Semaphore(4)
}

fun tileKey(z: Int, x: Int, y: Int) = "$z/$x/$y"
fun lonToTileX(lon: Double, z: Int): Double = (lon + 180.0) / 360.0 * 2.0.pow(z)
fun latToTileY(lat: Double, z: Int): Double {
    val r = Math.toRadians(lat)
    return (1.0 - ln(tan(r) + 1.0 / cos(r)) / Math.PI) / 2.0 * 2.0.pow(z)
}
fun tileXToLon(x: Int, z: Int): Double = x / 2.0.pow(z) * 360.0 - 180.0
fun tileYToLat(y: Int, z: Int): Double {
    val n = Math.PI - 2.0 * Math.PI * y / 2.0.pow(z)
    return Math.toDegrees(atan(sinh(n)))
}

suspend fun downloadTile(z: Int, x: Int, y: Int): ImageBitmap? = withContext(Dispatchers.IO) {
    var conn: HttpURLConnection? = null
    try {
        conn = URL("https://tile.openstreetmap.org/$z/$x/$y.png").openConnection() as HttpURLConnection
        conn.setRequestProperty("User-Agent", "RadyabSH-FieldTracker/1.0 (Android; personal use)")
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        if (conn.responseCode != 200) null
        else conn.inputStream.use { BitmapFactory.decodeStream(it)?.asImageBitmap() }
    } catch (e: Exception) {
        null
    } finally {
        conn?.disconnect()
    }
}

fun directionName(deg: Float): String {
    val names = listOf("شمال", "شمال‌شرق", "شرق", "جنوب‌شرق", "جنوب", "جنوب‌غرب", "غرب", "شمال‌غرب")
    return names[(((deg + 22.5f) % 360f) / 45f).toInt() % 8]
}

/** میانگین‌گیری زاویه (با در نظر گرفتن دور زدن ۳۶۰ درجه) */
fun smoothAngle(old: Float, new: Float, alpha: Float): Float {
    val diff = ((new - old + 540f) % 360f) - 180f
    return (old + alpha * diff + 360f) % 360f
}

const val M_PER_DEG = 111194.93   // متر در هر درجه (۶۳۷۱۰۰۰ × π / ۱۸۰)

/** فیلتر کالمن یک‌بعدی با دو حالت: مکان و سرعت */
class Axis {
    var p = 0.0
    var v = 0.0
    var p11 = 0.0
    var p12 = 0.0
    var p22 = 0.0

    fun reset(pos: Double, posVar: Double) {
        p = pos; v = 0.0
        p11 = posVar; p12 = 0.0; p22 = 4.0
    }

    fun predict(dt: Double, sigmaA: Double) {
        p += v * dt
        val q = sigmaA * sigmaA
        val dt2 = dt * dt
        p11 += 2 * dt * p12 + dt2 * p22 + q * dt2 * dt2 / 4
        p12 += dt * p22 + q * dt2 * dt / 2
        p22 += q * dt2
    }

    fun updatePos(z: Double, r: Double) {
        val s = p11 + r
        val k1 = p11 / s
        val k2 = p12 / s
        val y = z - p
        p += k1 * y
        v += k2 * y
        val np22 = p22 - k2 * p12
        p11 = (1 - k1) * p11
        p12 = (1 - k1) * p12
        p22 = np22
    }

    fun updateVel(z: Double, r: Double) {
        val s = p22 + r
        val k1 = p12 / s
        val k2 = p22 / s
        val y = z - v
        p += k1 * y
        v += k2 * y
        val np11 = p11 - k1 * p12
        val np12 = (1 - k2) * p12
        p11 = np11
        p12 = np12
        p22 = (1 - k2) * p22
    }
}

/**
 * فیلتر موقعیت GPS (کالمن با مدل سرعت ثابت):
 *  - هم موقعیت و هم سرعت/جهت حرکت GPS رو استفاده می‌کنه، پس موقع راه رفتن عقب نمی‌مونه
 *  - وقتی ایستاده‌ای، سرعت صفر در نظر گرفته می‌شه و نقطه ثابت می‌مونه
 *  - نقطه‌های خیلی ضعیف (دقت بدتر از ۴۰ متر) و پرش‌های غیرواقعی رد می‌شن
 *  - اگه چند نقطه‌ی پشت‌سر‌هم غیرمنتظره بود، فیلتر دوباره از نقطه‌ی جدید شروع می‌کنه
 *    تا هیچ‌وقت گیر نکنه
 */
class PositionFilter {
    private val east = Axis()
    private val north = Axis()
    private var lat0 = 0.0
    private var lon0 = 0.0
    private var cosLat = 1.0
    private var initialized = false
    private var lastNs = 0L
    private var rejects = 0
    private var shownE = 0.0
    private var shownN = 0.0

    /** از شتاب‌سنج گوشی: true یعنی گوشی چند ثانیه‌ست تقریباً بی‌حرکته */
    var stationaryHint = false

    private fun out(): LatLon =
        LatLon(lat0 + shownN / M_PER_DEG, lon0 + shownE / (M_PER_DEG * cosLat))

    fun update(loc: Location): LatLon? {
        val acc = max(loc.accuracy.toDouble(), 3.0)
        if (acc > 40.0) return null
        val tNs = loc.elapsedRealtimeNanos

        if (!initialized) {
            lat0 = loc.latitude
            lon0 = loc.longitude
            cosLat = cos(Math.toRadians(lat0))
            east.reset(0.0, acc * acc)
            north.reset(0.0, acc * acc)
            shownE = 0.0; shownN = 0.0
            lastNs = tNs
            initialized = true
            return out()
        }

        val dt = (tNs - lastNs) / 1e9
        if (dt <= 0.0) return null
        lastNs = tNs

        val zE = (loc.longitude - lon0) * M_PER_DEG * cosLat
        val zN = (loc.latitude - lat0) * M_PER_DEG
        val hasSp = loc.hasSpeed()
        val speed = if (hasSp) loc.speed.toDouble() else 0.0
        // قفل نقطه: وقتی گوشی واقعاً بی‌حرکته و GPS هم سرعت زیادی نشون نمی‌ده
        val holding = stationaryHint && (!hasSp || speed < 0.8)
        val moving = hasSp && speed >= 0.4 && !holding

        val sigmaA = if (holding) 0.05 else if (hasSp && !moving) 0.15 else 0.6
        east.predict(dt, sigmaA)
        north.predict(dt, sigmaA)

        // بررسی پرش غیرواقعی
        val innov = hypot(zE - east.p, zN - north.p)
        if (innov > max(30.0, 5.0 * acc)) {
            rejects++
            if (rejects <= 2) return out()
            // چند بار پشت‌سر‌هم: از نقطه‌ی جدید دوباره شروع کن
            east.reset(zE, acc * acc)
            north.reset(zN, acc * acc)
            shownE = zE; shownN = zN
            rejects = 0
            return out()
        }
        rejects = 0

        val r = acc * acc
        east.updatePos(zE, r)
        north.updatePos(zN, r)

        if (moving && loc.hasBearing()) {
            val b = Math.toRadians(loc.bearing.toDouble())
            val rv = 0.6 * 0.6
            east.updateVel(speed * sin(b), rv)
            north.updateVel(speed * cos(b), rv)
        } else if (holding) {
            east.updateVel(0.0, 0.01)
            north.updateVel(0.0, 0.01)
        } else if (hasSp && !moving) {
            east.updateVel(0.0, 0.09)
            north.updateVel(0.0, 0.09)
        }

        val drift = hypot(east.p - shownE, north.p - shownN)
        if (holding) {
            // نقطه قفله؛ فقط اگه واقعاً بیشتر از ۲٫۵ متر اصلاح لازم بشه جابه‌جا می‌شه
            if (drift > 2.5) { shownE = east.p; shownN = north.p }
        } else if (moving || drift > 0.6) {
            shownE = east.p
            shownN = north.p
        }
        return out()
    }
}

@SuppressLint("MissingPermission")
@Composable
fun FieldScreen() {
    val context = LocalContext.current

    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        )
    }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { res -> hasPermission = res[Manifest.permission.ACCESS_FINE_LOCATION] == true }

    LaunchedEffect(Unit) {
        if (!hasPermission) launcher.launch(
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        )
    }

    val filter = remember { PositionFilter() }
    var fix by remember { mutableStateOf<LatLon?>(null) }          // موقعیت پایدارشده
    var accuracy by remember { mutableStateOf<Float?>(null) }
    var gpsHeading by remember { mutableStateOf<Float?>(null) }    // جهت حرکت از GPS
    var heading by remember { mutableStateOf(0f) }                 // جهت قطب‌نما
    var showCompass by remember { mutableStateOf(true) }
    var showGuide by remember { mutableStateOf(true) }   // فلش قرمز و خط‌چین قرمز
    var realMap by remember { mutableStateOf(false) }   // false = خانه‌چین سبز، true = نقشه‌ی واقعی
    var quick by remember { mutableStateOf<Location?>(null) }   // موقعیت سریع (دکمه‌ی GPS)
    val clipboard = LocalClipboardManager.current
    var resetCount by remember { mutableStateOf(0) }   // هر بار «فیکس» زده بشه یکی زیاد می‌شه
    var origin by remember { mutableStateOf<LatLon?>(null) }
    var target by remember { mutableStateOf<Pair<Double, Double>?>(null) }

    var eastText by remember { mutableStateOf("") }
    var northText by remember { mutableStateOf("") }
    var isEast by remember { mutableStateOf(true) }
    var isNorth by remember { mutableStateOf(true) }
    var msg by remember { mutableStateOf("") }

    // GPS و قطب‌نما
    DisposableEffect(hasPermission) {
        if (!hasPermission) return@DisposableEffect onDispose { }

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val locListener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                accuracy = location.accuracy
                val sp = if (location.hasSpeed()) location.speed else 0f
                val old = gpsHeading
                // با سرعت بالای ۱٫۲ متر بر ثانیه جهت از GPS گرفته می‌شه و تا زیر ۰٫۶ همون می‌مونه (بدون پرش)
                if (location.hasBearing() && (sp >= 1.2f || (old != null && sp >= 0.6f))) {
                    gpsHeading = if (old == null) location.bearing else smoothAngle(old, location.bearing, 0.4f)
                } else {
                    gpsHeading = null
                }
                filter.update(location)?.let { fix = it }
            }
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        }
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locListener)
        } catch (e: SecurityException) { }

        val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val rot = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        val sensorListener = object : SensorEventListener {
            val r = FloatArray(9)
            val r2 = FloatArray(9)
            val o = FloatArray(3)
            var decl = 0f
            var declTime = 0L
            override fun onSensorChanged(e: SensorEvent) {
                SensorManager.getRotationMatrixFromVector(r, e.values)
                SensorManager.getOrientation(r, o)
                val pitch = Math.toDegrees(o[1].toDouble())
                var az: Float
                if (abs(pitch) > 50.0) {
                    // گوشی تقریباً سرپاست: جهتی که پشت گوشی بهش اشاره می‌کنه
                    SensorManager.remapCoordinateSystem(r, SensorManager.AXIS_X, SensorManager.AXIS_Z, r2)
                    SensorManager.getOrientation(r2, o)
                    az = Math.toDegrees(o[0].toDouble()).toFloat()
                } else {
                    // گوشی افقیه: جهتی که بالای گوشی بهش اشاره می‌کنه
                    az = Math.toDegrees(o[0].toDouble()).toFloat()
                }
                val f = fix
                val now = SystemClock.elapsedRealtime()
                if (f != null && now - declTime > 10000L) {
                    decl = GeomagneticField(
                        f.lat.toFloat(), f.lon.toFloat(), 0f, System.currentTimeMillis()
                    ).declination
                    declTime = now
                }
                az += decl
                heading = smoothAngle(heading, (az + 360f) % 360f, 0.12f)
            }
            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }
        if (rot != null) sm.registerListener(sensorListener, rot, SensorManager.SENSOR_DELAY_UI)

        // تشخیص بی‌حرکت بودن گوشی با شتاب‌سنج
        val accSensor = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val accListener = object : SensorEventListener {
            var mean = 9.8f
            var variance = 0f
            var lastMotion = SystemClock.elapsedRealtime()
            override fun onSensorChanged(e: SensorEvent) {
                val m = sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2])
                mean += 0.05f * (m - mean)
                val dev = m - mean
                variance += 0.1f * (dev * dev - variance)
                val now = SystemClock.elapsedRealtime()
                if (variance > 0.3f) lastMotion = now
                filter.stationaryHint = now - lastMotion > 2000L
            }
            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }
        if (accSensor != null) sm.registerListener(accListener, accSensor, SensorManager.SENSOR_DELAY_UI)

        onDispose {
            lm.removeUpdates(locListener)
            sm.unregisterListener(sensorListener)
            sm.unregisterListener(accListener)
        }
    }

    // محاسبات
    val cur = fix
    val org = origin
    val me: Pair<Double, Double>? = if (cur != null && org != null) toLocal(org, cur) else null
    val usedHeading: Float = gpsHeading ?: heading
    val tgt = target
    val dist: Double? = if (me != null && tgt != null) hypot(tgt.first - me.first, tgt.second - me.second) else null
    val bearing: Double? = if (me != null && tgt != null)
        (Math.toDegrees(atan2(tgt.first - me.first, tgt.second - me.second)) + 360) % 360 else null

    // اعلان رسیدن به ۵ متری هدف: ۳ بوق، فقط یک بار برای هر هدف
    val scope = rememberCoroutineScope()
    var alerted by remember { mutableStateOf(false) }
    val near = dist != null && dist <= 5.0
    LaunchedEffect(tgt) { alerted = false }
    LaunchedEffect(near, tgt) {
        if (near) {
            if (!alerted) {
                alerted = true
                scope.launch { playThreeBeeps() }
            }
        } else if (dist == null || dist > 7.0) {
            alerted = false   // اگر دوباره از هدف دور شدی، دفعه‌ی بعد دوباره اعلام می‌شه
        }
    }

    fun applyTarget() {
        val e = normalizeNumber(eastText).toDoubleOrNull()
        val n = normalizeNumber(northText).toDoubleOrNull()
        if (e == null || n == null) { msg = "هر دو فاصله را به عدد وارد کن"; return }
        val ee = if (isEast) e else -e
        val nn = if (isNorth) n else -n
        if (abs(ee) > HALF || abs(nn) > HALF) { msg = "فاصله باید حداکثر $HALF متر باشد"; return }
        target = Pair(ee, nn)
        msg = ""
    }

    // مختصاتی که نمایش داده می‌شه: موقعیت پایدارشده، یا موقعیت سریع اگه GPS هنوز آماده نیست
    val coord: LatLon? = cur ?: quick?.let { LatLon(it.latitude, it.longitude) }
    val coordFromQuick = cur == null && quick != null
    val coordText = if (coord != null)
        String.format(Locale.US, "%.6f, %.6f", coord.lat, coord.lon)
    else "هنوز موقعیتی پیدا نشده"

    /** دکمه‌ی GPS: سریع‌ترین موقعیت ممکن رو پیدا می‌کنه */
    fun findMe() {
        if (!hasPermission) {
            launcher.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            )
            return
        }
        msg = ""
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        // ۱) آخرین موقعیت شناخته‌شده (فوری)
        var best: Location? = null
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
            try {
                val l = lm.getLastKnownLocation(p)
                if (l != null && (best == null || l.elapsedRealtimeNanos > best.elapsedRealtimeNanos)) best = l
            } catch (e: Exception) { }
        }
        if (best != null) quick = best
        // ۲) درخواست موقعیت تازه از GPS و شبکه (هرکدام زودتر رسید)
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                if (lm.isProviderEnabled(p)) {
                    LocationManagerCompat.getCurrentLocation(
                        lm, p, null, ContextCompat.getMainExecutor(context)
                    ) { loc ->
                        if (loc != null) {
                            val q = quick
                            if (q == null || loc.accuracy <= q.accuracy ||
                                loc.elapsedRealtimeNanos > q.elapsedRealtimeNanos + 30_000_000_000L
                            ) quick = loc
                        }
                    }
                }
            } catch (e: Exception) { }
        }
        Toast.makeText(context, "در حال یافتن موقعیت...", Toast.LENGTH_SHORT).show()
    }

    /** باز کردن مختصات توی برنامه‌های نقشه‌ی گوشی */
    fun openInMaps() {
        val c = coord
        if (c == null) {
            Toast.makeText(context, "هنوز موقعیتی پیدا نشده. اول دکمه‌ی GPS رو بزن", Toast.LENGTH_SHORT).show()
            return
        }
        val xy = String.format(Locale.US, "%.6f,%.6f", c.lat, c.lon)
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("geo:$xy?q=$xy"))
        try {
            context.startActivity(Intent.createChooser(intent, "باز کردن با برنامه‌ی نقشه"))
        } catch (e: Exception) {
            Toast.makeText(context, "برنامه‌ی نقشه پیدا نشد", Toast.LENGTH_SHORT).show()
        }
    }

    Column(Modifier.fillMaxSize().padding(8.dp)) {
        // وضعیت
        val status = when {
            !hasPermission -> "اجازه‌ی مکان داده نشده است"
            cur == null -> "در انتظار سیگنال GPS... (بیرون از ساختمان باش)"
            else -> "دقت GPS: حدود ${"%.1f".format(accuracy ?: 0f)} متر"
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(status, style = MaterialTheme.typography.bodyMedium)
                if (showCompass) {
                    Text(
                        "جهت گوشی: ${"%.0f".format(heading)}° (${directionName(heading)})",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
            Button(
                onClick = { findMe() },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp)
            ) { Text("📍 GPS") }
            Spacer(Modifier.width(6.dp))
            OutlinedButton(
                onClick = { openInMaps() },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp)
            ) { Text("🗺 نقشه") }
        }

        // کادر مختصات (قابل کپی)
        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp)
                .border(1.dp, Color(0xFF9E9E9E), RoundedCornerShape(8.dp))
                .padding(start = 10.dp, top = 2.dp, bottom = 2.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                SelectionContainer {
                    Text(
                        coordText,
                        style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr)
                    )
                }
                if (coordFromQuick) {
                    Text(
                        "موقعیت تقریبی (دقت ±${"%.0f".format(quick?.accuracy ?: 0f)} متر)",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
            TextButton(
                onClick = {
                    if (coord != null) {
                        clipboard.setText(AnnotatedString(coordText))
                        Toast.makeText(context, "مختصات کپی شد", Toast.LENGTH_SHORT).show()
                    }
                },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp)
            ) { Text("کپی") }
        }
        if (org == null) {
            Text("اول جایی که ایستاده‌ای «ثبت نقطه شروع» را بزن.", color = Color(0xFFB00020))
        }

        Box(Modifier.weight(1f).fillMaxWidth().padding(vertical = 6.dp)) {
            FieldMap(
                me = me,
                target = tgt,
                showCompass = showCompass,
                heading = heading,
                resetKey = resetCount,
                realMap = realMap,
                origin = org,
                showGuide = showGuide,
                modifier = Modifier.fillMaxSize(),
                onPick = { e, n ->
                    // با ضربه روی نقشه، کادرهای متراژ و جهت خودکار پر می‌شن
                    target = Pair(e, n)
                    isEast = e >= 0
                    isNorth = n >= 0
                    eastText = fmtMeters(abs(e))
                    northText = fmtMeters(abs(n))
                    msg = ""
                }
            )
            // دکمه‌ی شناور قطب‌نما: روی نقشه می‌مونه، حتی وقتی زوم کرده‌ای
            Column(
                Modifier.align(Alignment.TopEnd).padding(8.dp),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Button(
                    onClick = { showCompass = !showCompass },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) { Text(if (showCompass) "🧭 برداشتن" else "🧭 گذاشتن") }

                // نمایش/مخفی کردن فلش قرمز و خط‌چین قرمز
                Button(
                    onClick = { showGuide = !showGuide },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F)),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) { Text(if (showGuide) "مخفی کردن فلش" else "نمایش فلش") }
            }

            // دکمه‌ی شناور: خانه‌چین سبز ⇄ نقشه‌ی واقعی منطقه
            Button(
                onClick = {
                    if (realMap) {
                        realMap = false
                    } else if (org == null) {
                        Toast.makeText(
                            context,
                            "اول «ثبت نقطه شروع» را بزن تا نقشه‌ی همان منطقه بارگذاری شود",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        realMap = true
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E7D32)),
                modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
            ) { Text(if (realMap) "▦ خانه‌چین سبز" else "🌍 نقشه منطقه") }

            // فاصله‌ی باقی‌مانده تا هدف، گوشه‌ی پایین نقشه
            if (dist != null) {
                Text(
                    if (dist <= 1.0) "رسیدی ✅" else "مانده: ${"%.1f".format(dist)} متر",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (dist <= 20.0) Color(0xFFD32F2F) else Color(0xFF1B5E20),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(8.dp)
                        .background(Color(0xE6FFFFFF), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }

            if (realMap) {
                Text(
                    "© OpenStreetMap",
                    fontSize = 10.sp,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .background(Color(0xCCFFFFFF))
                        .padding(horizontal = 4.dp, vertical = 1.dp)
                )
            }
        }

        // راهنما
        if (dist != null && bearing != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Arrow(angle = (bearing - usedHeading).toFloat(), modifier = Modifier.size(80.dp))
                Spacer(Modifier.width(12.dp))
                Column {
                    if (dist <= 1.0) {
                        Text("به نقطه رسیدی ✅", style = MaterialTheme.typography.titleLarge)
                    } else {
                        // هرچه نزدیک‌تر بشی، عدد فاصله بزرگ‌تر می‌شه؛ از ۲۰ متر به پایین قرمز و پررنگ
                        val closeness = (1.0 - dist / 30.0).coerceIn(0.0, 1.0)
                        val isClose = dist <= 20.0
                        Text(
                            "فاصله تا هدف: ${"%.1f".format(dist)} متر",
                            fontSize = (20.0 + 18.0 * closeness).sp,
                            fontWeight = if (isClose) FontWeight.Bold else FontWeight.Normal,
                            color = if (isClose) Color(0xFFD32F2F) else Color.Unspecified
                        )
                        if (dist <= 5.0) {
                            Text("به ۵ متری مقصد رسیدی 🔔", color = Color(0xFF2E7D32), style = MaterialTheme.typography.titleSmall)
                        }
                    }
                    Text("جهت: ${"%.0f".format(bearing)}° از شمال", style = MaterialTheme.typography.bodySmall)
                    if (me != null && tgt != null) {
                        val tx = tgt.first
                        val ty = tgt.second
                        val tl = hypot(tx, ty)
                        if (tl > 2.0) {
                            val cross = (tx * me.second - ty * me.first) / tl     // مثبت = سمت چپ مسیر
                            val along = ((me.first * tx + me.second * ty) / tl).coerceIn(0.0, tl)
                            val side = if (abs(cross) < 1.0) "روی مسیر"
                                       else "${"%.1f".format(abs(cross))} متر به ${if (cross > 0) "چپ" else "راست"} مسیر"
                            Text(
                                "نقطه‌ی سبز: ${"%.0f".format(along)} از ${"%.0f".format(tl)} متر | $side",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF2E7D32)
                            )
                        }
                    }
                    Text("(گوشی را افقی نگه دار)", style = MaterialTheme.typography.bodySmall)
                }
            }
        } else if (tgt != null) {
            Text("هدف: ${"%.1f".format(tgt.first)} متر شرق، ${"%.1f".format(tgt.second)} متر شمال از نقطه شروع")
        }

        if (msg.isNotEmpty()) Text(msg, color = Color(0xFFB00020))

        // ورودی فاصله
        Row(verticalAlignment = Alignment.CenterVertically) {
            Choice("شرق", isEast) { isEast = true }
            Spacer(Modifier.width(4.dp))
            Choice("غرب", !isEast) { isEast = false }
            Spacer(Modifier.width(8.dp))
            OutlinedTextField(
                value = eastText, onValueChange = { eastText = it },
                label = { Text("متر") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f)
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Choice("شمال", isNorth) { isNorth = true }
            Spacer(Modifier.width(4.dp))
            Choice("جنوب", !isNorth) { isNorth = false }
            Spacer(Modifier.width(8.dp))
            OutlinedTextField(
                value = northText, onValueChange = { northText = it },
                label = { Text("متر") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f)
            )
        }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Button(onClick = {
                if (fix == null) msg = "GPS هنوز آماده نیست"
                else { origin = fix; msg = "" }
            }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) { Text("ثبت نقطه شروع") }
            Button(onClick = { applyTarget() },
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFFD32F2F),
                    contentColor = Color.White
                ),
                modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) { Text("نمایش نقطه قرمز") }
            OutlinedButton(onClick = { target = null; eastText = ""; northText = "" },
                modifier = Modifier.weight(0.7f), contentPadding = PaddingValues(4.dp)) { Text("پاک") }
            Button(onClick = { resetCount++ },
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFFFF8F00),
                    contentColor = Color.White
                ),
                modifier = Modifier.weight(0.7f), contentPadding = PaddingValues(4.dp)) { Text("فیکس") }
        }
    }
}

@Composable
fun Choice(text: String, selected: Boolean, onClick: () -> Unit) {
    val pad = PaddingValues(horizontal = 12.dp)
    if (selected) Button(onClick = onClick, contentPadding = pad) { Text(text) }
    else OutlinedButton(onClick = onClick, contentPadding = pad) { Text(text) }
}

@Composable
fun Arrow(angle: Float, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        rotate(angle) {
            val w = size.width
            val h = size.height
            val path = Path().apply {
                moveTo(w * 0.5f, h * 0.05f)
                lineTo(w * 0.85f, h * 0.55f)
                lineTo(w * 0.62f, h * 0.55f)
                lineTo(w * 0.62f, h * 0.95f)
                lineTo(w * 0.38f, h * 0.95f)
                lineTo(w * 0.38f, h * 0.55f)
                lineTo(w * 0.15f, h * 0.55f)
                close()
            }
            drawPath(path, Color(0xFFD32F2F))
        }
    }
}

/**
 * نقشه‌ی زمین ۴۰۰×۴۰۰ متری. هر خانه ۱ متر مربع.
 * با دو انگشت زوم کن؛ با یک انگشت جابه‌جا کن؛ روی یک خانه ضربه بزن تا هدف شود.
 */
@Composable
fun FieldMap(
    me: Pair<Double, Double>?,
    target: Pair<Double, Double>?,
    showCompass: Boolean,
    heading: Float,
    resetKey: Int,
    realMap: Boolean,
    origin: LatLon?,
    showGuide: Boolean,
    modifier: Modifier = Modifier,
    onPick: (Double, Double) -> Unit
) {
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var scale by remember { mutableStateOf(0f) }          // پیکسل بر متر
    var pan by remember { mutableStateOf(Offset.Zero) }

    // دکمه‌ی فیکس: برگشت زوم و جابه‌جایی به حالت اول
    LaunchedEffect(resetKey) {
        scale = 0f
        pan = Offset.Zero
    }
    val pick by rememberUpdatedState(onPick)
    val scope = rememberCoroutineScope()
    var tileTick by remember { mutableStateOf(0) }   // هر کاشی تازه که برسه یکی زیاد می‌شه

    fun requestTile(z: Int, x: Int, y: Int) {
        val k = tileKey(z, x, y)
        if (TileStore.cache.get(k) != null || k in TileStore.inFlight) return
        val f = TileStore.failedAt[k]
        if (f != null && SystemClock.elapsedRealtime() - f < 15000L) return
        TileStore.inFlight.add(k)
        scope.launch {
            val bmp = TileStore.sem.withPermit { downloadTile(z, x, y) }
            TileStore.inFlight.remove(k)
            if (bmp != null) {
                TileStore.cache.put(k, bmp)
                TileStore.failedAt.remove(k)
            } else {
                TileStore.failedAt[k] = SystemClock.elapsedRealtime()
            }
            tileTick++
        }
    }
    val numPaint = remember {
        android.graphics.Paint().apply {
            isAntiAlias = true
            textAlign = android.graphics.Paint.Align.CENTER
            color = android.graphics.Color.argb(255, 60, 60, 60)
        }
    }
    val letterPaint = remember {
        android.graphics.Paint().apply {
            isAntiAlias = true
            isFakeBoldText = true
            textAlign = android.graphics.Paint.Align.CENTER
        }
    }

    // حرکت نرم نقطه‌ی آبی بین دو به‌روزرسانی GPS
    val animE by animateFloatAsState((me?.first ?: 0.0).toFloat(), spring(stiffness = Spring.StiffnessLow), label = "e")
    val animN by animateFloatAsState((me?.second ?: 0.0).toFloat(), spring(stiffness = Spring.StiffnessLow), label = "n")

    fun minScale(): Float =
        if (canvasSize.width > 0) minOf(canvasSize.width, canvasSize.height) / (FIELD + 10f) else 1f
    fun curScale(): Float = max(scale, minScale())

    Canvas(
        modifier = modifier
            .background(Color(0xFFDDDDDD))
            .pointerInput(Unit) {
                detectTransformGestures { centroid, panChange, zoom, _ ->
                    val old = curScale()
                    val new = (old * zoom).coerceIn(minScale(), 80f)
                    val c = Offset(canvasSize.width / 2f, canvasSize.height / 2f)
                    val np = centroid + panChange - c - (centroid - c - pan) * (new / old)
                    val lim = HALF * new
                    pan = Offset(np.x.coerceIn(-lim, lim), np.y.coerceIn(-lim, lim))
                    scale = new
                }
            }
            .pointerInput(Unit) {
                detectTapGestures { p ->
                    val s = curScale()
                    val c = Offset(canvasSize.width / 2f, canvasSize.height / 2f)
                    val e = (p.x - c.x - pan.x) / s
                    val n = -(p.y - c.y - pan.y) / s
                    if (abs(e) <= HALF && abs(n) <= HALF) {
                        pick(floor(e).toDouble() + 0.5, floor(n).toDouble() + 0.5)
                    }
                }
            }
    ) {
        canvasSize = IntSize(size.width.toInt(), size.height.toInt())
        val s = curScale()
        val cx = size.width / 2f
        val cy = size.height / 2f
        fun sx(e: Double) = cx + pan.x + (e * s).toFloat()
        fun sy(n: Double) = cy + pan.y - (n * s).toFloat()

        val top = sy(HALF.toDouble())
        val bottom = sy(-HALF.toDouble())
        val left = sx(-HALF.toDouble())
        val right = sx(HALF.toDouble())

        if (!realMap || origin == null) {
            // زمین سبز و خانه‌چین
            drawRect(
                Color(0xFFEFF7EA),
                topLeft = Offset(left, top),
                size = Size(FIELD * s, FIELD * s)
            )

            // خطوط شبکه (هرچه زوم بیشتر، ریزتر تا خانه‌های ۱ متری)
            val step = listOf(1, 5, 10, 25, 50).firstOrNull { it * s >= 14f } ?: 50
            for (k in -HALF..HALF) {
                if (k % step != 0) continue
                val major = k % 50 == 0
                val col = if (major) Color(0xFF6D8B6D) else Color(0xFFB5C9B5)
                val w = if (major) 2.5f else 1f
                val x = sx(k.toDouble())
                if (x in -10f..size.width + 10f)
                    drawLine(col, Offset(x, top), Offset(x, bottom), strokeWidth = w)
                val y = sy(k.toDouble())
                if (y in -10f..size.height + 10f)
                    drawLine(col, Offset(left, y), Offset(right, y), strokeWidth = w)
            }
        } else {
            // نقشه‌ی واقعی منطقه‌ی اطراف نقطه شروع
            @Suppress("UNUSED_VARIABLE")
            val tick = tileTick
            val lat0 = origin.lat
            val lon0 = origin.lon
            val cosL = cos(Math.toRadians(lat0))
            val z = (ln(156543.03392 * cosL * s.toDouble()) / ln(2.0)).roundToInt().coerceIn(3, 19)
            val eMin = (0f - cx - pan.x) / s
            val eMax = (size.width - cx - pan.x) / s
            val nMax = -(0f - cy - pan.y) / s
            val nMin = -(size.height - cy - pan.y) / s
            val lonMin = lon0 + eMin / (M_PER_DEG * cosL)
            val lonMax = lon0 + eMax / (M_PER_DEG * cosL)
            val latMax = lat0 + nMax / M_PER_DEG
            val latMin = lat0 + nMin / M_PER_DEG
            val lim = (1 shl z) - 1
            val x0 = floor(lonToTileX(lonMin, z)).toInt().coerceIn(0, lim)
            val x1 = floor(lonToTileX(lonMax, z)).toInt().coerceIn(0, lim)
            val y0 = floor(latToTileY(latMax, z)).toInt().coerceIn(0, lim)
            val y1 = floor(latToTileY(latMin, z)).toInt().coerceIn(0, lim)
            var anyDrawn = false
            if ((x1 - x0 + 1) * (y1 - y0 + 1) <= 60) {
                for (ty in y0..y1) {
                    for (tx in x0..x1) {
                        val lonW = tileXToLon(tx, z)
                        val lonE = tileXToLon(tx + 1, z)
                        val latN = tileYToLat(ty, z)
                        val latS = tileYToLat(ty + 1, z)
                        val tl = sx((lonW - lon0) * M_PER_DEG * cosL)
                        val tr = sx((lonE - lon0) * M_PER_DEG * cosL)
                        val tt = sy((latN - lat0) * M_PER_DEG)
                        val tb = sy((latS - lat0) * M_PER_DEG)
                        val dx = floor(tl).toInt()
                        val dy = floor(tt).toInt()
                        val dw = ceil(tr).toInt() - dx
                        val dh = ceil(tb).toInt() - dy
                        if (dw <= 0 || dh <= 0) continue
                        val bmp = TileStore.cache.get(tileKey(z, tx, ty))
                        if (bmp != null) {
                            drawImage(
                                bmp, IntOffset.Zero, IntSize(bmp.width, bmp.height),
                                IntOffset(dx, dy), IntSize(dw, dh),
                                filterQuality = FilterQuality.Medium
                            )
                            anyDrawn = true
                        } else {
                            requestTile(z, tx, ty)
                            // تا رسیدن کاشی، از نسخه‌ی کم‌کیفیت‌تر استفاده کن
                            for (d in 1..3) {
                                if (z - d < 0) break
                                val px = tx shr d
                                val py = ty shr d
                                val pb = TileStore.cache.get(tileKey(z - d, px, py)) ?: continue
                                val sub = pb.width shr d
                                drawImage(
                                    pb,
                                    IntOffset((tx - (px shl d)) * sub, (ty - (py shl d)) * sub),
                                    IntSize(sub, sub),
                                    IntOffset(dx, dy), IntSize(dw, dh),
                                    filterQuality = FilterQuality.Medium
                                )
                                anyDrawn = true
                                break
                            }
                        }
                    }
                }
            }
            if (!anyDrawn && TileStore.failedAt.isNotEmpty()) {
                numPaint.textSize = 38f
                drawContext.canvas.nativeCanvas.drawText("برای نقشه‌ی واقعی اینترنت لازم است", cx, cy, numPaint)
            }
        }
        // کادر زمین
        drawRect(Color.Black, Offset(left, top), Size(FIELD * s, FIELD * s), style = Stroke(4f))

        // نقطه شروع
        drawCircle(Color.Black, 6f, Offset(sx(0.0), sy(0.0)))

        // ---------- قطب‌نما ----------
        if (showCompass) {
            val rr = min(size.width, size.height) / 2f - 6f
            val c = Offset(cx, cy)
            fun dir(deg: Float): Offset {
                val t = Math.toRadians(deg.toDouble())
                return Offset(sin(t).toFloat(), -cos(t).toFloat())
            }
            // حلقه‌ی صفحه‌ی درجه
            drawCircle(Color(0xB3FFFFFF), rr - 15f, c, style = Stroke(30f))
            drawCircle(Color.Black, rr, c, style = Stroke(3f))
            drawCircle(Color.Black, rr - 30f, c, style = Stroke(2f))
            // خط‌های درجه (هر ۱ درجه)
            for (deg in 0 until 360) {
                val len = if (deg % 10 == 0) 22f else if (deg % 5 == 0) 15f else 9f
                val w = if (deg % 10 == 0) 2.5f else 1.2f
                val d = dir(deg.toFloat())
                drawLine(Color.Black, c + d * (rr - 1f), c + d * (rr - 1f - len), strokeWidth = w)
            }
            val nc = drawContext.canvas.nativeCanvas
            // عددهای درجه (هر ۱۰ درجه)
            numPaint.textSize = rr * 0.05f
            for (deg in 10..360 step 10) {
                nc.save()
                nc.rotate(deg.toFloat(), cx, cy)
                nc.drawText(deg.toString(), cx, cy - (rr - 44f) + numPaint.textSize * 0.35f, numPaint)
                nc.restore()
            }
            // حرف‌های جهت
            letterPaint.textSize = rr * 0.12f
            val lr = rr * 0.76f
            fun letter(t: String, deg: Float, col: Int) {
                val p = c + dir(deg) * lr
                letterPaint.color = col
                nc.drawText(t, p.x, p.y + letterPaint.textSize * 0.35f, letterPaint)
            }
            letter("N", 0f, android.graphics.Color.rgb(210, 0, 0))
            letter("E", 90f, android.graphics.Color.BLACK)
            letter("S", 180f, android.graphics.Color.rgb(70, 120, 230))
            letter("W", 270f, android.graphics.Color.BLACK)
            // عقربه‌ی قرمز: به سمتی که گوشی بهش اشاره می‌کنه
            val hd = dir(heading)
            val perp = Offset(-hd.y, hd.x)
            val tip = c + hd * (rr - 34f)
            val tail = c - hd * (rr * 0.22f)
            val needle = Path().apply {
                moveTo(tip.x, tip.y)
                lineTo(c.x + perp.x * 7f, c.y + perp.y * 7f)
                lineTo(tail.x, tail.y)
                lineTo(c.x - perp.x * 7f, c.y - perp.y * 7f)
                close()
            }
            drawPath(needle, Color(0xFFE53935))
            drawPath(needle, Color(0xFF7F0000), style = Stroke(2f))
            drawCircle(Color.Black, 7f, c)
        }

        val mp: Offset? = if (me != null) Offset(sx(animE.toDouble()), sy(animN.toDouble())) else null

        // خانه‌ی هدف + نقطه قرمز
        if (target != null) {
            val ce = floor(target.first)
            val cn = floor(target.second)
            if (s >= 4f) {
                drawRect(
                    Color(0x66FF0000),
                    topLeft = Offset(sx(ce), sy(cn + 1)),
                    size = Size(s, s)
                )
            }
            val tp = Offset(sx(target.first), sy(target.second))
            // خط مسیر ثابت از نقطه شروع تا هدف (سبز)
            drawLine(Color(0xFF43A047), Offset(sx(0.0), sy(0.0)), tp, strokeWidth = 4f)
            if (mp != null && showGuide) {
                // خط‌چین نازک از تو تا هدف
                drawLine(
                    Color(0xAAD32F2F), mp, tp,
                    strokeWidth = 2.5f,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(18f, 12f))
                )
                // فلش قرمز ثابت‌اندازه که از نقطه‌ی آبی به سمت هدف می‌ره
                val d = tp - mp
                val len = d.getDistance()
                if (len > 40f) {
                    val u = Offset(d.x / len, d.y / len)
                    val perp = Offset(-u.y, u.x)
                    val startA = mp + u * 20f
                    val tip = mp + u * (20f + min(len - 30f, 70f))
                    val neck = tip - u * 22f
                    val head = Path().apply {
                        moveTo(tip.x, tip.y)
                        lineTo(neck.x + perp.x * 14f, neck.y + perp.y * 14f)
                        lineTo(neck.x - perp.x * 14f, neck.y - perp.y * 14f)
                        close()
                    }
                    drawLine(Color.White, startA, neck, strokeWidth = 11f)
                    drawPath(head, Color.White, style = Stroke(6f))
                    drawLine(Color(0xFFD32F2F), startA, neck, strokeWidth = 6f)
                    drawPath(head, Color(0xFFD32F2F))
                }
            }
            drawCircle(Color.White, 15f, tp)
            drawCircle(Color.Red, 11f, tp)

            // نقطه‌ی سبز: پیشرفت تو روی خط شروع ← هدف
            if (me != null) {
                val tx = target.first
                val ty = target.second
                val len2 = tx * tx + ty * ty
                if (len2 > 1e-6) {
                    val t = ((me.first * tx + me.second * ty) / len2).coerceIn(0.0, 1.0)
                    val gp = Offset(sx(tx * t), sy(ty * t))
                    // فلش سبز روی خط، رو به هدف
                    val od = tp - Offset(sx(0.0), sy(0.0))
                    val ol = od.getDistance()
                    if (ol > 1f) {
                        val u = Offset(od.x / ol, od.y / ol)
                        val pr = Offset(-u.y, u.x)
                        val tipG = gp + u * 22f
                        val backL = gp - u * 15f + pr * 15f
                        val backR = gp - u * 15f - pr * 15f
                        val notch = gp - u * 5f
                        val arrowG = Path().apply {
                            moveTo(tipG.x, tipG.y)
                            lineTo(backL.x, backL.y)
                            lineTo(notch.x, notch.y)
                            lineTo(backR.x, backR.y)
                            close()
                        }
                        drawPath(arrowG, Color.White, style = Stroke(8f))
                        drawPath(arrowG, Color(0xFF2E7D32))
                    }
                }
            }
        }

        // موقعیت تو (نقطه‌ی آبی)
        if (mp != null) {
            drawCircle(Color.White, 17f, mp)
            drawCircle(Color(0xFF1976D2), 12f, mp)
        }
    }
}
