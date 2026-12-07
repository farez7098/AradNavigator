package com.arad.navigator

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import com.arad.navigator.databinding.ActivityMainBinding
import com.google.android.gms.location.*
import com.google.android.material.chip.Chip
import okhttp3.*
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.annotations.Marker
import org.maplibre.android.annotations.MarkerOptions
import org.maplibre.android.annotations.PolylineOptions
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.offline.*
import java.io.IOException
import java.util.*
import java.util.concurrent.TimeUnit
import kotlin.math.*

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var binding: ActivityMainBinding
    private var mapLibreMap: MapLibreMap? = null
    private var tts: TextToSpeech? = null
    private var isSystemTtsPersian = false
    private var voicePlayer: MediaPlayer? = null
    private var musicPlayer: MediaPlayer? = null

    private var speechRecognizer: SpeechRecognizer? = null
    private lateinit var fusedLocationClient: FusedLocationProviderClient

    private var currentLocation: LatLng? = null
    private var myLocationMarker: Marker? = null
    private var destinationLocation: LatLng? = null
    private var activeRoutePoints: List<LatLng> = emptyList()

    private var isNavigating = false
    private var firstGpsFixDone = false
    private var drivingStartTime = 0L
    private var lastRerouteTime = 0L

    private var avoidTrafficZone = true
    private var avoidPollutionZone = true
    private var routePreference = "fastest"
    private var vehicleType = "car"
    private var isOfflineMode = false

    private var awaitingMusicGenre = false
    private var musicDialog: AlertDialog? = null
    private var isKeepAwakeActive = false
    private val handler = Handler(Looper.getMainLooper())

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    // ساختار گام‌های پیچ‌به‌پیچ مسیر (Turn-by-Turn Steps)
    data class NavStep(
        val instruction: String,
        val maneuverType: String,
        val startLat: Double,
        val startLng: Double,
        var announcedFar: Boolean = false,
        var announcedNear: Boolean = false
    )
    private val navSteps = mutableListOf<NavStep>()

    // ساختار دوربین‌های سرعت و دست‌اندازهای واقعی مسیر
    data class RoadAlert(
        val lat: Double,
        val lng: Double,
        val type: String, // "camera" یا "speed_bump"
        val speedLimit: Int,
        var alerted: Boolean = false
    )
    private val roadAlerts = mutableListOf<RoadAlert>()

    private val pickImageLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let {
            binding.imgFamily.setImageURI(it)
            getSharedPreferences("AradPrefs", Context.MODE_PRIVATE)
                .edit().putString("family_photo_uri", it.toString()).apply()
            speak("عکس عزیزانت ثبت شد. همیشه به سلامت برگردی.")
        }
    }

    private val pickAudioLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let { playAudioFromUri(it, "آهنگ انتخابی شما") }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapLibre.getInstance(this)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        tts = TextToSpeech(this, this)
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)

        loadSavedFamilyPhoto()
        setupMap(savedInstanceState)
        setupPoiChips()
        setupListeners()
        requestAppPermissions()
        startFatigueMonitor()
    }

    private fun requestAppPermissions() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        ActivityCompat.requestPermissions(this, perms.toTypedArray(), 100)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startLocationUpdates()
        }
    }

    private fun loadSavedFamilyPhoto() {
        val savedUri = getSharedPreferences("AradPrefs", Context.MODE_PRIVATE).getString("family_photo_uri", null)
        if (savedUri != null) {
            try { binding.imgFamily.setImageURI(Uri.parse(savedUri)) } catch (_: Exception) {}
        }
    }

    private fun setupMap(savedInstanceState: Bundle?) {
        binding.mapView.onCreate(savedInstanceState)
        binding.mapView.getMapAsync { map ->
            mapLibreMap = map
            map.setStyle(Style.Builder().fromUri("https://tiles.openfreemap.org/styles/liberty")) {
                startLocationUpdates()
            }
            map.addOnMapLongClickListener { point ->
                setDestinationAndRoute(point, "مقصد انتخابی روی نقشه")
                true
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return

        fusedLocationClient.lastLocation.addOnSuccessListener { loc ->
            if (loc != null && !firstGpsFixDone) {
                updateUserPositionOnMap(loc, moveCamera = true)
            }
        }

        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1200L)
            .setMinUpdateDistanceMeters(2f)
            .build()

        fusedLocationClient.requestLocationUpdates(request, object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val loc = result.lastLocation ?: return
                updateUserPositionOnMap(loc, moveCamera = (!firstGpsFixDone || isNavigating))
            }
        }, Looper.getMainLooper())
    }

    private fun updateUserPositionOnMap(loc: Location, moveCamera: Boolean) {
        val pos = LatLng(loc.latitude, loc.longitude)
        currentLocation = pos
        val speedKmh = (loc.speed * 3.6).toInt()
        binding.tvCurrentSpeed.text = speedKmh.toString()

        if (!firstGpsFixDone) {
            firstGpsFixDone = true
            binding.tvRouteSummary.text = "موقعیت شما تثبیت شد ✅"
        }

        mapLibreMap?.let { map ->
            myLocationMarker?.remove()
            myLocationMarker = map.addMarker(MarkerOptions().position(pos).title("خودروی من"))

            if (moveCamera) {
                val camPos = CameraPosition.Builder()
                    .target(pos)
                    .zoom(if (isNavigating) 17.8 else 15.8)
                    .tilt(if (isNavigating) 62.0 else 0.0)
                    .bearing(if (isNavigating && loc.hasBearing()) loc.bearing.toDouble() else 0.0)
                    .build()
                map.animateCamera(CameraUpdateFactory.newCameraPosition(camPos), 700)
            }
        }

        if (isNavigating) {
            processTurnByTurnNavigation(loc)
            checkRoadAlerts(loc, speedKmh)
            checkOffRouteAndReroute(pos)
        }
    }

    // بررسی لحظه‌ای پیچ‌های پیش‌رو و اعلام صوتی چند صد متر قبل از هر پیچ
    private fun processTurnByTurnNavigation(userLoc: Location) {
        if (navSteps.isEmpty()) return

        // پیدا کردن نزدیک‌ترین پیچ پیش‌رو که هنوز رد نشده است
        val nextStep = navSteps.firstOrNull { !it.announcedNear } ?: return
        val stepLoc = Location("").apply {
            latitude = nextStep.startLat
            longitude = nextStep.startLng
        }
        val distMeters = userLoc.distanceTo(stepLoc).toInt()

        runOnUiThread {
            binding.tvTurnDistance.text = if (distMeters >= 1000) {
                String.format("%.1f کیلومتر دیگر", distMeters / 1000.0)
            } else {
                "$distMeters متر دیگر"
            }
            binding.tvTurnStreet.text = nextStep.instruction
            binding.tvTurnArrow.text = getArrowForInstruction(nextStep.instruction)
        }

        // اعلام صوتی ۳۰۰ متر مانده به پیچ
        if (distMeters in 180..350 && !nextStep.announcedFar) {
            nextStep.announcedFar = true
            speak("تا سیصد متر دیگر، ${nextStep.instruction}")
        }
        // اعلام صوتی نهایی ۸۰ متر مانده به پیچ
        else if (distMeters <= 80 && !nextStep.announcedNear) {
            nextStep.announcedNear = true
            speak("الان ${nextStep.instruction}")
        }
    }

    private fun getArrowForInstruction(inst: String): String {
        return when {
            inst.contains("راست") -> "↱"
            inst.contains("چپ") -> "↰"
            inst.contains("دور") || inst.contains("برگرد") -> "🔄"
            inst.contains("میدان") -> "⭕"
            inst.contains("مقصد") -> "🏁"
            else -> "⬆️"
        }
    }

    // بازمحاسبه خودکار مسیر اگر راننده از مسیر خارج شد
    private fun checkOffRouteAndReroute(pos: LatLng) {
        if (activeRoutePoints.size < 2) return
        val now = System.currentTimeMillis()
        if (now - lastRerouteTime < 15_000L) return

        var minDistance = Float.MAX_VALUE
        val userLoc = Location("").apply { latitude = pos.latitude; longitude = pos.longitude }
        for (pt in activeRoutePoints) {
            val ptLoc = Location("").apply { latitude = pt.latitude; longitude = pt.longitude }
            val d = userLoc.distanceTo(ptLoc)
            if (d < minDistance) minDistance = d
        }

        // اگر بیش از ۶۰ متر از مسیر منحرف شد
        if (minDistance > 60f) {
            lastRerouteTime = now
            destinationLocation?.let { dest ->
                speak("خروج از مسیر. در حال محاسبه مسیر جدید...")
                calculateRoute(pos, dest)
            }
        }
    }

    // استخراج خودکار دوربین‌های سرعت و دست‌اندازهای واقعی کل مسیر از دیتابیس ایران
    private fun fetchRealRoadAlertsAlongRoute(start: LatLng, end: LatLng) {
        val minLat = min(start.latitude, end.latitude) - 0.02
        val maxLat = max(start.latitude, end.latitude) + 0.02
        val minLon = min(start.longitude, end.longitude) - 0.02
        val maxLon = max(start.longitude, end.longitude) + 0.02

        val overpassQuery = """
            [out:json][timeout:10];
            (
              node["highway"="speed_camera"]($minLat,$minLon,$maxLat,$maxLon);
              node["traffic_calming"]($minLat,$minLon,$maxLat,$maxLon);
            );
            out body;
        """.trimIndent()

        val url = "https://overpass-api.de/api/interpreter?data=${Uri.encode(overpassQuery)}"
        client.newCall(Request.Builder().url(url).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) {
                val body = response.body?.string() ?: return
                try {
                    val elements = JSONObject(body).getJSONArray("elements")
                    roadAlerts.clear()
                    for (i in 0 until elements.length()) {
                        val el = elements.getJSONObject(i)
                        val lat = el.getDouble("lat")
                        val lon = el.getDouble("lon")
                        val tags = el.optJSONObject("tags")
                        val isCamera = tags?.optString("highway") == "speed_camera"
                        val maxSpeedStr = tags?.optString("maxspeed", "80") ?: "80"
                        val speedLimit = maxSpeedStr.filter { it.isDigit() }.toIntOrNull() ?: 80

                        roadAlerts.add(
                            RoadAlert(
                                lat = lat,
                                lng = lon,
                                type = if (isCamera) "camera" else "speed_bump",
                                speedLimit = speedLimit
                            )
                        )
                    }
                } catch (_: Exception) {}
            }
        })
    }

    private fun checkRoadAlerts(userLoc: Location, currentSpeed: Int) {
        for (alert in roadAlerts) {
            val targetLoc = Location("").apply { latitude = alert.lat; longitude = alert.lng }
            val distance = userLoc.distanceTo(targetLoc)
            if (distance in 30f..350f && !alert.alerted) {
                alert.alerted = true
                if (alert.type == "camera") {
                    runOnUiThread { binding.tvSpeedLimit.text = "مجاز: ${alert.speedLimit}" }
                    if (currentSpeed > alert.speedLimit) {
                        speak("عزیزم سرعتت بالاست! سرعت رو بیار رو ${alert.speedLimit}")
                    } else {
                        speak("دوربین کنترل سرعت در پیش است. سرعت مجاز ${alert.speedLimit} کیلومتر.")
                    }
                } else if (alert.type == "speed_bump") {
                    speak("توجه! دویست متر جلوتر دست‌انداز داریم، سرعت رو کم کن.")
                }
            }
        }
    }

    private fun setupPoiChips() {
        val places = listOf(
            "⛽ پمپ بنزین" to "پمپ بنزین",
            "🔥 پمپ گاز CNG" to "جایگاه CNG",
            "🏥 بیمارستان" to "بیمارستان",
            "🕌 مسجد" to "مسجد",
            "🛏️ استراحتگاه" to "مجتمع رفاهی",
            "🏧 عابر بانک" to "عابر بانک",
            "🅿️ پارکینگ" to "پارکینگ",
            "💊 داروخانه" to "داروخانه",
            "🔧 تعمیرگاه" to "تعمیرگاه خودرو",
            "🛒 سوپر مارکت" to "سوپرمارکت"
        )
        for ((label, queryTerm) in places) {
            val chip = Chip(this).apply {
                text = label
                setOnClickListener {
                    speak("در حال جستجوی نزدیک‌ترین $queryTerm")
                    searchAddressInIran(queryTerm)
                }
            }
            binding.layoutPoiChips.addView(chip)
        }
    }

    private fun setupListeners() {
        binding.btnChangePhoto.setOnClickListener { pickImageLauncher.launch("image/*") }
        binding.btnVoiceCommand.setOnClickListener { startVoiceRecognition() }

        binding.fabMyLocation.setOnClickListener {
            val loc = currentLocation
            if (loc != null) {
                mapLibreMap?.animateCamera(
                    CameraUpdateFactory.newCameraPosition(
                        CameraPosition.Builder().target(loc).zoom(16.5).tilt(0.0).bearing(0.0).build()
                    )
                )
            } else {
                Toast.makeText(this, "لطفاً GPS گوشی را روشن کنید", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnSearchAction.setOnClickListener {
            hideKeyboard()
            val q = binding.etSearch.text.toString().trim()
            if (q.isNotEmpty()) handleTextOrVoiceQuery(q)
        }

        binding.etSearch.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                hideKeyboard()
                val q = v.text.toString().trim()
                if (q.isNotEmpty()) handleTextOrVoiceQuery(q)
                true
            } else false
        }

        binding.btnStartNavigation.setOnClickListener {
            val dest = destinationLocation
            if (dest == null) {
                speak("لطفاً اول مقصد رو جستجو کن یا روی نقشه نگه دار.")
                return@setOnClickListener
            }
            isNavigating = !isNavigating
            if (isNavigating) {
                drivingStartTime = System.currentTimeMillis()
                binding.btnStartNavigation.text = "توقف مسیریابی"
                binding.cardTurnInstruction.visibility = View.VISIBLE
                binding.cardSearchBar.visibility = View.GONE
                speak("بزن بریم رفیق! سفرت بی‌خطر.")
                currentLocation?.let { loc ->
                    mapLibreMap?.animateCamera(
                        CameraUpdateFactory.newCameraPosition(
                            CameraPosition.Builder().target(loc).zoom(17.8).tilt(62.0).build()
                        )
                    )
                }
            } else {
                binding.btnStartNavigation.text = "شروع مسیریابی"
                binding.cardTurnInstruction.visibility = View.GONE
                binding.cardSearchBar.visibility = View.VISIBLE
                speak("مسیریابی متوقف شد.")
            }
        }

        binding.btnOfflineMap.setOnClickListener { showOfflineManagerDialog() }
        binding.fabSavePlace.setOnClickListener { showSavePlaceDialog() }
        binding.fabKeepAwake.setOnClickListener { toggleKeepAwakeMode() }
        binding.fabMusic.setOnClickListener { openMusicGenreSelector() }
        binding.btnSettings.setOnClickListener { showNavigationSettingsDialog() }

        binding.chipGroupVehicle.setOnCheckedStateChangeListener { _, checkedIds ->
            vehicleType = when (checkedIds.firstOrNull()) {
                R.id.chipMoto -> "motorcycle"
                R.id.chipBike -> "bike"
                R.id.chipWalk -> "foot"
                R.id.chipTransit -> "transit"
                else -> "car"
            }
            val start = currentLocation
            val end = destinationLocation
            if (start != null && end != null) calculateRoute(start, end)
        }
    }

    // موتور صوتی هوشمند: پخش صدای واقعی فارسی از اینترنت + پشتیبانی از TTS گوشی
    private fun speak(text: String) {
        runOnUiThread {
            Toast.makeText(this, "🔊 $text", Toast.LENGTH_SHORT).show()
        }

        // کاهش موقت صدای موزیک هنگام صحبت دستیار
        musicPlayer?.setVolume(0.15f, 0.15f)
        handler.postDelayed({ musicPlayer?.setVolume(0.45f, 0.45f) }, 4000)

        if (isSystemTtsPersian) {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "ARAD_TTS")
        } else {
            // پخش مستقیم صدای فارسی شفاف بدون نیاز به نصب بسته روی گوشی
            try {
                voicePlayer?.release()
                val encodedText = Uri.encode(text.take(180))
                val ttsUrl = "https://translate.google.com/translate_tts?ie=UTF-8&client=tw-ob&tl=fa&q=$encodedText"
                voicePlayer = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                            .build()
                    )
                    setDataSource(ttsUrl)
                    prepareAsync()
                    setOnPreparedListener { start() }
                    setOnCompletionListener { release() }
                }
            } catch (_: Exception) {}
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val res = tts?.setLanguage(Locale("fa", "IR"))
            isSystemTtsPersian = (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED)
        }
    }

    private fun setDestinationAndRoute(target: LatLng, title: String) {
        destinationLocation = target
        mapLibreMap?.clear()
        currentLocation?.let {
            myLocationMarker = mapLibreMap?.addMarker(MarkerOptions().position(it).title("موقعیت من"))
        }
        mapLibreMap?.addMarker(MarkerOptions().position(target).title(title))
        binding.tvRouteSummary.text = "مقصد: $title"

        val start = currentLocation ?: LatLng(35.6892, 51.3890)
        calculateRoute(start, target)
        fetchRealRoadAlertsAlongRoute(start, target)
    }

    private fun searchAddressInIran(query: String) {
        binding.tvRouteSummary.text = "در حال جستجوی «$query»..."
        val neshanKey = getSharedPreferences("AradPrefs", Context.MODE_PRIVATE).getString("neshan_api_key", "") ?: ""

        if (neshanKey.isNotEmpty()) {
            val lat = currentLocation?.latitude ?: 35.6892
            val lng = currentLocation?.longitude ?: 51.3890
            val url = "https://api.neshan.org/v1/search?term=${Uri.encode(query)}&lat=$lat&lng=$lng"
            val req = Request.Builder().url(url).header("Api-Key", neshanKey).build()

            client.newCall(req).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { searchWithPhotonFallback(query) }
                override fun onResponse(call: Call, response: Response) {
                    val body = response.body?.string() ?: return
                    try {
                        val items = JSONObject(body).getJSONArray("items")
                        if (items.length() > 0) {
                            val first = items.getJSONObject(0)
                            val title = first.getString("title")
                            val locObj = first.getJSONObject("location")
                            val target = LatLng(locObj.getDouble("y"), locObj.getDouble("x"))
                            runOnUiThread {
                                setDestinationAndRoute(target, title)
                                speak("مقصد $title پیدا شد.")
                            }
                        } else {
                            searchWithPhotonFallback(query)
                        }
                    } catch (e: Exception) {
                        searchWithPhotonFallback(query)
                    }
                }
            })
        } else {
            searchWithPhotonFallback(query)
        }
    }

    private fun searchWithPhotonFallback(query: String) {
        val lat = currentLocation?.latitude ?: 35.6892
        val lon = currentLocation?.longitude ?: 51.3890
        val url = "https://photon.komoot.io/api/?q=${Uri.encode("$query ایران")}&lat=$lat&lon=$lon&limit=1"
        val req = Request.Builder().url(url).header("User-Agent", "AradNavigator/3.0").build()

        client.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread {
                    binding.tvRouteSummary.text = "خطا در اتصال اینترنت"
                    speak("اینترنت در دسترس نیست.")
                }
            }
            override fun onResponse(call: Call, response: Response) {
                val body = response.body?.string() ?: return
                try {
                    val features = JSONObject(body).getJSONArray("features")
                    if (features.length() > 0) {
                        val feat = features.getJSONObject(0)
                        val coords = feat.getJSONObject("geometry").getJSONArray("coordinates")
                        val props = feat.getJSONObject("properties")
                        val name = props.optString("name", query)
                        val target = LatLng(coords.getDouble(1), coords.getDouble(0))
                        runOnUiThread {
                            setDestinationAndRoute(target, name)
                            speak("مقصد $name پیدا شد.")
                        }
                    } else {
                        runOnUiThread {
                            binding.tvRouteSummary.text = "مقصد «$query» پیدا نشد"
                            speak("مکانی با این نام پیدا نشد.")
                        }
                    }
                } catch (_: Exception) {}
            }
        })
    }

    // دریافت مسیر به همراه تک‌تک گام‌های راهنمای پیچ‌ها (Turn-by-Turn Steps)
    private fun calculateRoute(start: LatLng, end: LatLng) {
        val neshanKey = getSharedPreferences("AradPrefs", Context.MODE_PRIVATE).getString("neshan_api_key", "") ?: ""

        if (neshanKey.isNotEmpty() && !isOfflineMode) {
            val type = if (vehicleType == "motorcycle") "motorcycle" else "car"
            val url = "https://api.neshan.org/v4/direction?type=$type&origin=${start.latitude},${start.longitude}&destination=${end.latitude},${end.longitude}&avoidTrafficZone=$avoidTrafficZone&avoidOddEvenZone=$avoidPollutionZone"
            val req = Request.Builder().url(url).header("Api-Key", neshanKey).build()

            client.newCall(req).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { calculateRouteWithValhalla(start, end) }
                override fun onResponse(call: Call, response: Response) {
                    val body = response.body?.string() ?: return
                    try {
                        val routes = JSONObject(body).getJSONArray("routes")
                        if (routes.length() > 0) {
                            val leg = routes.getJSONObject(0).getJSONArray("legs").getJSONObject(0)
                            val distText = leg.getJSONObject("distance").getString("text")
                            val durText = leg.getJSONObject("duration").getString("text")

                            // استخراج گام‌های صوتی پیچ‌به‌پیچ نشان
                            val stepsArr = leg.getJSONArray("steps")
                            navSteps.clear()
                            for (i in 0 until stepsArr.length()) {
                                val st = stepsArr.getJSONObject(i)
                                val inst = st.optString("instruction", "در مسیر ادامه دهید")
                                val startLoc = st.getJSONArray("start_location")
                                navSteps.add(
                                    NavStep(
                                        instruction = inst,
                                        maneuverType = st.optString("type", "turn"),
                                        startLat = startLoc.getDouble(1),
                                        startLng = startLoc.getDouble(0)
                                    )
                                )
                            }

                            val encoded = routes.getJSONObject(0).getJSONObject("overview_polyline").getString("points")
                            val points = decodePolyline(encoded)
                            runOnUiThread { drawRouteOnMap(points, distText, durText) }
                        } else {
                            calculateRouteWithValhalla(start, end)
                        }
                    } catch (e: Exception) { calculateRouteWithValhalla(start, end) }
                }
            })
        } else {
            calculateRouteWithValhalla(start, end)
        }
    }

    private fun calculateRouteWithValhalla(start: LatLng, end: LatLng) {
        val costing = when (vehicleType) {
            "bike" -> "bicycle"
            "foot" -> "pedestrian"
            "motorcycle" -> "motorcycle"
            else -> "auto"
        }
        val jsonBody = """
            {"locations":[{"lat":${start.latitude},"lon":${start.longitude}},{"lat":${end.latitude},"lon":${end.longitude}}],"costing":"$costing","directions_options":{"units":"kilometers","language":"fa-IR"}}
        """.trimIndent()
        val req = Request.Builder()
            .url("https://valhalla1.openstreetmap.de/route?json=${Uri.encode(jsonBody)}")
            .build()

        client.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread { drawRouteOnMap(listOf(start, end), "مسیر آفلاین", "بدون اینترنت") }
            }
            override fun onResponse(call: Call, response: Response) {
                val body = response.body?.string() ?: return
                try {
                    val trip = JSONObject(body).getJSONObject("trip")
                    val summary = trip.getJSONObject("summary")
                    val km = String.format("%.1f کیلومتر", summary.getDouble("length"))
                    val mins = "${(summary.getDouble("time") / 60).toInt()} دقیقه"
                    val leg = trip.getJSONArray("legs").getJSONObject(0)
                    val shape = leg.getString("shape")
                    val points = decodePolyline6(shape)

                    // استخراج مانورها از Valhalla
                    val maneuvers = leg.getJSONArray("maneuvers")
                    navSteps.clear()
                    for (i in 0 until maneuvers.length()) {
                        val m = maneuvers.getJSONObject(i)
                        val inst = m.optString("instruction", "در مسیر حرکت کنید")
                        val idx = m.optInt("begin_shape_index", 0)
                        if (idx < points.size) {
                            navSteps.add(
                                NavStep(
                                    instruction = inst,
                                    maneuverType = "turn",
                                    startLat = points[idx].latitude,
                                    startLng = points[idx].longitude
                                )
                            )
                        }
                    }

                    runOnUiThread { drawRouteOnMap(points, km, mins) }
                } catch (e: Exception) {
                    runOnUiThread { drawRouteOnMap(listOf(start, end), "مسیر آفلاین", "تخمینی") }
                }
            }
        })
    }

    private fun drawRouteOnMap(points: List<LatLng>, distText: String, durText: String) {
        if (points.isEmpty()) return
        activeRoutePoints = points
        mapLibreMap?.addPolyline(PolylineOptions().addAll(points).color(0xFF0EA5E9.toInt()).width(9f))
        binding.tvRouteSummary.text = "فاصله: $distText | زمان: $durText"
        val zoneText = if (avoidTrafficZone) "پرهیز از طرح ترافیک" else "عبور از طرح مجاز"
        binding.tvTrafficStatus.text = "$zoneText | مسیر: ${if (routePreference == "fastest") "سریع‌ترین" else "مناسب‌ترین"}"

        if (navSteps.isNotEmpty()) {
            binding.tvTurnStreet.text = navSteps.first().instruction
            binding.tvTurnArrow.text = getArrowForInstruction(navSteps.first().instruction)
        }

        if (points.size >= 2) {
            val boundsBuilder = LatLngBounds.Builder()
            points.forEach { boundsBuilder.include(it) }
            mapLibreMap?.animateCamera(CameraUpdateFactory.newLatLngBounds(boundsBuilder.build(), 120))
        }
    }

    private fun openMusicGenreSelector() {
        awaitingMusicGenre = true
        speak("چه سبکی پخش کنم؟ شاد، غمگین، رپ یا قدیمی؟")

        val options = arrayOf(
            "🔥 رپ (Rap)",
            "💃 شاد (Happy)",
            "🌧️ غمگین (Sad)",
            "📻 قدیمی (Classic)",
            "📂 انتخاب آهنگ دلخواه از حافظه گوشی",
            "⏹️ توقف پخش آهنگ"
        )

        musicDialog?.dismiss()
        musicDialog = AlertDialog.Builder(this)
            .setTitle("انتخاب سبک موسیقی (بگویید یا لمس کنید)")
            .setItems(options) { _, which ->
                awaitingMusicGenre = false
                when (which) {
                    0 -> playMusicByGenre("rap", "آهنگ رپ")
                    1 -> playMusicByGenre("happy", "آهنگ شاد")
                    2 -> playMusicByGenre("sad", "آهنگ غمگین")
                    3 -> playMusicByGenre("classic", "آهنگ قدیمی")
                    4 -> pickAudioLauncher.launch("audio/*")
                    5 -> {
                        musicPlayer?.stop()
                        musicPlayer?.release()
                        musicPlayer = null
                        speak("پخش موسیقی متوقف شد.")
                    }
                }
            }
            .setOnDismissListener { awaitingMusicGenre = false }
            .show()

        handler.postDelayed({ if (awaitingMusicGenre) startVoiceRecognition() }, 2500)
    }

    private fun playMusicByGenre(genre: String, title: String) {
        musicDialog?.dismiss()
        try {
            musicPlayer?.release()
            val afd = assets.openFd("music/${genre}_1.mp3")
            musicPlayer = MediaPlayer().apply {
                setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                setVolume(0.45f, 0.45f)
                isLooping = true
                prepare()
                start()
            }
            speak("در حال پخش $title.")
        } catch (_: Exception) {
            playFromDeviceMusicLibrary(genre, title)
        }
    }

    private fun playFromDeviceMusicLibrary(genre: String, title: String) {
        val uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE)
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"

        try {
            contentResolver.query(uri, projection, selection, null, null)?.use { cursor ->
                val tracks = mutableListOf<Pair<Uri, String>>()
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val trackTitle = cursor.getString(titleCol) ?: ""
                    tracks.add(Uri.withAppendedPath(uri, id.toString()) to trackTitle)
                }

                if (tracks.isNotEmpty()) {
                    val keywords = when (genre) {
                        "rap" -> listOf("rap", "رپ", "یاس", "پیشرو", "حصین", "تتلو", "شایع")
                        "sad" -> listOf("sad", "غم", "محسن", "چاوشی", "یگانه", "شادمهر")
                        "classic" -> listOf("old", "قدیمی", "هایده", "مهستی", "معین", "ابی", "داریوش", "گوگوش")
                        else -> listOf("shad", "شاد", "بندری", "ماکان", "بهنام", "بانی")
                    }
                    val matched = tracks.firstOrNull { (_, name) ->
                        keywords.any { kw -> name.contains(kw, ignoreCase = true) }
                    } ?: tracks.random()

                    playAudioFromUri(matched.first, matched.second)
                } else {
                    speak("هیچ آهنگی در گوشی پیدا نشد. گزینه انتخاب آهنگ از حافظه را بزنید.")
                }
            }
        } catch (_: Exception) {
            speak("دسترسی به فایل‌های صوتی گوشی را تایید کنید.")
        }
    }

    private fun playAudioFromUri(audioUri: Uri, label: String) {
        try {
            musicPlayer?.release()
            musicPlayer = MediaPlayer().apply {
                setDataSource(applicationContext, audioUri)
                setVolume(0.45f, 0.45f)
                isLooping = true
                prepare()
                start()
            }
            speak("در حال پخش $label")
        } catch (_: Exception) {}
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.etSearch.windowToken, 0)
    }

    private fun showOfflineManagerDialog() {
        val options = arrayOf(
            "📥 دانلود نقشه آفلاین محدوده فعلی (برای استفاده بدون اینترنت)",
            if (isOfflineMode) "🌐 بازگشت به حالت آنلاین" else "📴 فعال‌سازی حالت تمام آفلاین"
        )
        AlertDialog.Builder(this)
            .setTitle("مدیریت نقشه و مسیریابی آفلاین")
            .setItems(options) { _, which ->
                if (which == 0) {
                    downloadCurrentRegionOffline()
                } else {
                    isOfflineMode = !isOfflineMode
                    binding.tvTrafficStatus.text = if (isOfflineMode) "حالت آفلاین فعال است" else "حالت آنلاین فعال است"
                    speak(if (isOfflineMode) "حالت آفلاین فعال شد" else "حالت آنلاین فعال شد")
                }
            }
            .show()
    }

    private fun downloadCurrentRegionOffline() {
        val map = mapLibreMap ?: return
        val styleUrl = map.style?.uri ?: return
        val bounds = map.projection.visibleRegion.latLngBounds
        val definition = OfflineTilePyramidRegionDefinition(styleUrl, bounds, 10.0, 16.0, resources.displayMetrics.density)
        val metadata = "IranOfflineRegion".toByteArray()

        speak("دانلود نقشه آفلاین این منطقه شروع شد.")
        OfflineManager.getInstance(this).createOfflineRegion(definition, metadata, object : OfflineManager.CreateOfflineRegionCallback {
            override fun onCreate(offlineRegion: OfflineRegion) {
                offlineRegion.setDownloadState(OfflineRegion.STATE_ACTIVE)
                offlineRegion.setObserver(object : OfflineRegion.OfflineRegionObserver {
                    override fun onStatusChanged(status: OfflineRegionStatus) {
                        if (status.isComplete) {
                            runOnUiThread { speak("نقشه آفلاین با موفقیت ذخیره شد.") }
                        }
                    }
                    override fun onError(error: OfflineRegionError) {}
                    override fun mapboxTileCountLimitExceeded(limit: Long) {}
                })
            }
            override fun onError(error: String) {}
        })
    }

    private fun showNavigationSettingsDialog() {
        val items = arrayOf(
            "عدم ورود به طرح ترافیک",
            "عدم ورود به محدوده آلودگی هوا (زوج و فرد)",
            "انتخاب مناسب‌ترین مسیر (به جای سریع‌ترین)"
        )
        val checked = booleanArrayOf(avoidTrafficZone, avoidPollutionZone, routePreference == "optimal")
        AlertDialog.Builder(this)
            .setTitle("تنظیمات مسیریابی و API ایران")
            .setMultiChoiceItems(items, checked) { _, which, isChecked ->
                when (which) {
                    0 -> avoidTrafficZone = isChecked
                    1 -> avoidPollutionZone = isChecked
                    2 -> routePreference = if (isChecked) "optimal" else "fastest"
                }
            }
            .setNeutralButton("تنظیم کلید API نشان") { _, _ -> showNeshanApiKeyDialog() }
            .setPositiveButton("تایید") { _, _ ->
                val s = currentLocation; val e = destinationLocation
                if (s != null && e != null) calculateRoute(s, e)
            }
            .show()
    }

    private fun showNeshanApiKeyDialog() {
        val prefs = getSharedPreferences("AradPrefs", Context.MODE_PRIVATE)
        val input = EditText(this).apply {
            hint = "کلید API نشان (service.xxxx)"
            setText(prefs.getString("neshan_api_key", ""))
        }
        AlertDialog.Builder(this)
            .setTitle("اتصال به سرویس نقشه نشان")
            .setMessage("کلید سرویس خود را از platform.neshan.org وارد کنید:")
            .setView(input)
            .setPositiveButton("ذخیره") { _, _ ->
                prefs.edit().putString("neshan_api_key", input.text.toString().trim()).apply()
                Toast.makeText(this, "کلید API نشان ذخیره شد ✅", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("انصراف", null)
            .show()
    }

    private fun startFatigueMonitor() {
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (isNavigating && drivingStartTime > 0) {
                    val elapsedHours = (System.currentTimeMillis() - drivingStartTime) / (1000 * 60 * 60)
                    if (elapsedHours >= 2) {
                        speak("دو ساعته پشت فرمون هستی رفیق. اگه خوابت میاد یه کم استراحت کن، عزیزانت منتظرتن.")
                        drivingStartTime = System.currentTimeMillis()
                    }
                }
                handler.postDelayed(this, 60_000L)
            }
        }, 60_000L)
    }

    private fun toggleKeepAwakeMode() {
        isKeepAwakeActive = !isKeepAwakeActive
        if (isKeepAwakeActive) {
            val questions = listOf(
                "حالت هم‌صحبت فعال شد! بگو ببینم بهترین سفری که تا حالا رفتی کجا بوده؟",
                "بیدار بمون رفیق! یه معما بپرسم: اون چیه که هر چی ازش برداری بزرگ‌تر میشه؟",
                "هوای جاده چطوره؟ اگه خسته‌ای بگو نزدیک‌ترین استراحتگاه رو برات پیدا کنم."
            )
            speak(questions.random())
            handler.postDelayed({ if (isKeepAwakeActive) startVoiceRecognition() }, 4500)
        } else {
            speak("حالت هم‌صحبت غیرفعال شد.")
        }
    }

    private fun startVoiceRecognition() {
        if (speechRecognizer == null) speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fa-IR")
        }
        speechRecognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: return
                binding.etSearch.setText(spoken)
                handleTextOrVoiceQuery(spoken)
            }
            override fun onError(error: Int) {}
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        speechRecognizer?.startListening(intent)
    }

    private fun handleTextOrVoiceQuery(query: String) {
        val text = query.trim()
        if (awaitingMusicGenre) {
            awaitingMusicGenre = false
            when {
                text.contains("رپ") -> playMusicByGenre("rap", "آهنگ رپ")
                text.contains("شاد") -> playMusicByGenre("happy", "آهنگ شاد")
                text.contains("غمگین") -> playMusicByGenre("sad", "آهنگ غمگین")
                text.contains("قدیمی") -> playMusicByGenre("classic", "آهنگ قدیمی")
                else -> playMusicByGenre("happy", "آهنگ پیشنهادی")
            }
            return
        }
        if (text.contains("آهنگ") || text.contains("موزیک")) {
            openMusicGenreSelector()
            return
        }
        if (isKeepAwakeActive && !text.contains("بریم")) {
            speak("چه جالب! دمت گرم که سرحالی. بازم برام تعریف کن تا مسیر بگذره.")
            handler.postDelayed({ if (isKeepAwakeActive) startVoiceRecognition() }, 4000)
            return
        }
        val prefs = getSharedPreferences("AradPlaces", Context.MODE_PRIVATE)
        val cleanName = text.replace("بریم", "").replace("مسیریابی به", "").trim()
        val savedCoords = prefs.getString(cleanName, null)
        if (savedCoords != null) {
            val parts = savedCoords.split(",")
            val target = LatLng(parts[0].toDouble(), parts[1].toDouble())
            setDestinationAndRoute(target, cleanName)
            speak("مسیر به سمت $cleanName آماده شد. بزن بریم رفیق!")
            isNavigating = true
            drivingStartTime = System.currentTimeMillis()
            binding.btnStartNavigation.text = "توقف مسیریابی"
            binding.cardTurnInstruction.visibility = View.VISIBLE
            binding.cardSearchBar.visibility = View.GONE
            return
        }
        searchAddressInIran(cleanName)
    }

    private fun showSavePlaceDialog() {
        val loc = currentLocation
        if (loc == null) {
            Toast.makeText(this, "هنوز موقعیت GPS دریافت نشده است", Toast.LENGTH_SHORT).show()
            return
        }
        val input = EditText(this).apply { hint = "نام مکان (مثلاً: خونه، محل کار، باشگاه)" }
        AlertDialog.Builder(this)
            .setTitle("ذخیره موقعیت فعلی")
            .setView(input)
            .setPositiveButton("ذخیره") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    getSharedPreferences("AradPlaces", Context.MODE_PRIVATE).edit()
                        .putString(name, "${loc.latitude},${loc.longitude}").apply()
                    speak("مکان $name ذخیره شد. هر وقت بگی بریم $name، خودکار برات مسیریابی می‌کنم.")
                }
            }
            .setNegativeButton("لغو", null)
            .show()
    }

    private fun decodePolyline(encoded: String): List<LatLng> {
        val poly = ArrayList<LatLng>()
        var index = 0; val len = encoded.length
        var lat = 0; var lng = 0
        while (index < len) {
            var b: Int; var shift = 0; var result = 0
            do { b = encoded[index++].code - 63; result = result or (b and 0x1f shl shift); shift += 5 } while (b >= 0x20)
            lat += if (result and 1 != 0) (result shr 1).inv() else result shr 1
            shift = 0; result = 0
            do { b = encoded[index++].code - 63; result = result or (b and 0x1f shl shift); shift += 5 } while (b >= 0x20)
            lng += if (result and 1 != 0) (result shr 1).inv() else result shr 1
            poly.add(LatLng(lat.toDouble() / 1E5, lng.toDouble() / 1E5))
        }
        return poly
    }

    private fun decodePolyline6(encoded: String): List<LatLng> {
        val poly = ArrayList<LatLng>()
        var index = 0; val len = encoded.length
        var lat = 0; var lng = 0
        while (index < len) {
            var b: Int; var shift = 0; var result = 0
            do { b = encoded[index++].code - 63; result = result or (b and 0x1f shl shift); shift += 5 } while (b >= 0x20)
            lat += if (result and 1 != 0) (result shr 1).inv() else result shr 1
            shift = 0; result = 0
            do { b = encoded[index++].code - 63; result = result or (b and 0x1f shl shift); shift += 5 } while (b >= 0x20)
            lng += if (result and 1 != 0) (result shr 1).inv() else result shr 1
            poly.add(LatLng(lat.toDouble() / 1E6, lng.toDouble() / 1E6))
        }
        return poly
    }

    override fun onStart() { super.onStart(); binding.mapView.onStart() }
    override fun onResume() { super.onResume(); binding.mapView.onResume() }
    override fun onPause() { super.onPause(); binding.mapView.onPause() }
    override fun onStop() { super.onStop(); binding.mapView.onStop() }
    override fun onDestroy() {
        super.onDestroy()
        binding.mapView.onDestroy()
        tts?.shutdown()
        voicePlayer?.release()
        musicPlayer?.release()
        speechRecognizer?.destroy()
    }
}
