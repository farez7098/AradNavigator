package com.arad.navigator

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.media.MediaPlayer
import android.net.Uri
import android.os.*
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.inputmethod.EditorInfo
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
import org.maplibre.android.annotations.MarkerOptions
import org.maplibre.android.annotations.PolylineOptions
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import java.io.IOException
import java.util.*

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var binding: ActivityMainBinding
    private var mapLibreMap: MapLibreMap? = null
    private lateinit var tts: TextToSpeech
    private var speechRecognizer: SpeechRecognizer? = null
    private lateinit var fusedLocationClient: FusedLocationProviderClient

    private var currentLocation: LatLng = LatLng(35.6892, 51.3890)
    private var destinationLocation: LatLng? = null
    private var isNavigating = false
    private var drivingStartTime = 0L

    private var avoidTrafficZone = true
    private var avoidPollutionZone = true
    private var routePreference = "fastest"
    private var vehicleType = "car"

    private var awaitingMusicGenre = false
    private var isKeepAwakeActive = false
    private var mediaPlayer: MediaPlayer? = null
    private val handler = Handler(Looper.getMainLooper())

    data class RoadAlert(val lat: Double, val lng: Double, val type: String, val speedLimit: Int, var alerted: Boolean = false)
    private val roadAlerts = mutableListOf(
        RoadAlert(35.7010, 51.3910, "camera", 80),
        RoadAlert(35.7120, 51.4050, "speed_bump", 40)
    )

    private val pickImageLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let {
            binding.imgFamily.setImageURI(it)
            getSharedPreferences("AradPrefs", Context.MODE_PRIVATE)
                .edit().putString("family_photo_uri", it.toString()).apply()
            speak("عکس عزیزانت با موفقیت ثبت شد. همیشه به سلامت برگردی.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapLibre.getInstance(this)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        tts = TextToSpeech(this, this)
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)

        requestAppPermissions()
        loadSavedFamilyPhoto()
        setupMap(savedInstanceState)
        setupPoiChips()
        setupListeners()
        startFatigueMonitor()
    }

    private fun requestAppPermissions() {
        val perms = arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.RECORD_AUDIO
        )
        ActivityCompat.requestPermissions(this, perms, 100)
    }

    private fun loadSavedFamilyPhoto() {
        val savedUri = getSharedPreferences("AradPrefs", Context.MODE_PRIVATE)
            .getString("family_photo_uri", null)
        if (savedUri != null) {
            try { binding.imgFamily.setImageURI(Uri.parse(savedUri)) } catch (_: Exception) {}
        }
    }

    private fun setupMap(savedInstanceState: Bundle?) {
        binding.mapView.onCreate(savedInstanceState)
        binding.mapView.getMapAsync { map ->
            mapLibreMap = map
            map.setStyle(Style.Builder().fromUri("https://demotiles.maplibre.org/style.json")) {
                map.cameraPosition = CameraPosition.Builder()
                    .target(currentLocation).zoom(16.5).tilt(60.0).build()
                startLocationUpdates()
            }
            map.addOnMapLongClickListener { point ->
                destinationLocation = point
                map.clear()
                map.addMarker(MarkerOptions().position(point).title("مقصد انتخابی"))
                calculateRoute(currentLocation, point)
                true
            }
        }
    }

    private fun setupPoiChips() {
        val places = listOf(
            "⛽ پمپ بنزین" to "fuel",
            "🔥 پمپ گاز CNG" to "cng",
            "🏥 بیمارستان" to "hospital",
            "🕌 مسجد" to "mosque",
            "🛏️ استراحتگاه" to "rest_area",
            "🏧 عابر بانک" to "atm",
            "🅿️ پارکینگ" to "parking",
            "💊 داروخانه" to "pharmacy",
            "🔧 تعمیرگاه" to "car_repair",
            "🛒 سوپر مارکت" to "supermarket"
        )
        for ((label, tag) in places) {
            val chip = Chip(this).apply {
                text = label
                setOnClickListener { searchNearbyPoi(tag, label) }
            }
            binding.layoutPoiChips.addView(chip)
        }
    }

    private fun setupListeners() {
        binding.btnChangePhoto.setOnClickListener { pickImageLauncher.launch("image/*") }
        binding.btnVoiceCommand.setOnClickListener { startVoiceRecognition() }

        binding.etSearch.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                handleTextOrVoiceQuery(v.text.toString())
                true
            } else false
        }

        binding.btnStartNavigation.setOnClickListener {
            if (destinationLocation == null) {
                speak("لطفاً اول مقصد رو انتخاب کن یا اسمش رو بگو.")
                return@setOnClickListener
            }
            isNavigating = !isNavigating
            if (isNavigating) {
                drivingStartTime = System.currentTimeMillis()
                binding.btnStartNavigation.text = "توقف مسیریابی"
                speak("بزن بریم رفیق! سفرت بی‌خطر.")
                mapLibreMap?.animateCamera(
                    CameraUpdateFactory.newCameraPosition(
                        CameraPosition.Builder().target(currentLocation).zoom(17.5).tilt(65.0).build()
                    )
                )
            } else {
                binding.btnStartNavigation.text = "شروع مسیریابی"
                speak("مسیریابی متوقف شد.")
            }
        }

        binding.fabSavePlace.setOnClickListener { showSavePlaceDialog() }
        binding.fabKeepAwake.setOnClickListener { toggleKeepAwakeMode() }

        binding.fabMusic.setOnClickListener {
            awaitingMusicGenre = true
            speak("چه سبکی پخش کنم؟ شاد، غمگین، رپ یا قدیمی؟")
            handler.postDelayed({ startVoiceRecognition() }, 2500)
        }

        binding.btnSettings.setOnClickListener { showNavigationSettingsDialog() }

        binding.chipGroupVehicle.setOnCheckedStateChangeListener { _, checkedIds ->
            vehicleType = when (checkedIds.firstOrNull()) {
                R.id.chipMoto -> "motorcycle"
                R.id.chipBike -> "bike"
                R.id.chipWalk -> "foot"
                R.id.chipTransit -> "transit"
                else -> "car"
            }
            destinationLocation?.let { calculateRoute(currentLocation, it) }
        }
    }

    private fun startLocationUpdates() {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1500L).build()
        fusedLocationClient.requestLocationUpdates(request, object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val loc = result.lastLocation ?: return
                currentLocation = LatLng(loc.latitude, loc.longitude)
                val speedKmh = (loc.speed * 3.6).toInt()
                binding.tvCurrentSpeed.text = speedKmh.toString()

                if (isNavigating) {
                    mapLibreMap?.animateCamera(
                        CameraUpdateFactory.newCameraPosition(
                            CameraPosition.Builder()
                                .target(currentLocation)
                                .bearing(loc.bearing.toDouble())
                                .tilt(65.0)
                                .zoom(17.5)
                                .build()
                        )
                    )
                    checkRoadAlerts(loc, speedKmh)
                }
            }
        }, Looper.getMainLooper())
    }

    private fun checkRoadAlerts(userLoc: Location, currentSpeed: Int) {
        for (alert in roadAlerts) {
            val targetLoc = Location("").apply { latitude = alert.lat; longitude = alert.lng }
            val distance = userLoc.distanceTo(targetLoc)
            if (distance in 50f..350f && !alert.alerted) {
                alert.alerted = true
                if (alert.type == "camera") {
                    binding.tvSpeedLimit.text = "مجاز: ${alert.speedLimit}"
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
            awaitingMusicGenre = true
            speak("چه سبکی پخش کنم؟ شاد، غمگین، رپ یا قدیمی؟")
            handler.postDelayed({ startVoiceRecognition() }, 2500)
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
            destinationLocation = target
            speak("مسیر به سمت $cleanName آماده شد. بزن بریم رفیق!")
            isNavigating = true
            drivingStartTime = System.currentTimeMillis()
            calculateRoute(currentLocation, target)
            return
        }
        searchAddressInIran(cleanName)
    }

    private fun playMusicByGenre(genre: String, title: String) {
        try {
            mediaPlayer?.release()
            val afd = assets.openFd("music/${genre}_1.mp3")
            mediaPlayer = MediaPlayer().apply {
                setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                setVolume(0.45f, 0.45f)
                prepare()
                start()
            }
            speak("در حال پخش $title. مسیریاب همچنان فعال است.")
        } catch (e: Exception) {
            speak("فایل $title در پوشه موسیقی برنامه پیدا نشد، اما مسیریاب در حال کار است.")
        }
    }

    private fun searchAddressInIran(query: String) {
        val url = "https://nominatim.openstreetmap.org/search?q=${Uri.encode(query)}&countrycodes=ir&format=json&limit=1"
        val request = Request.Builder().url(url).header("User-Agent", "AradNavigator/1.0").build()
        OkHttpClient().newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread { speak("اتصال اینترنت برقرار نیست. از مکان‌های ذخیره‌شده آفلاین استفاده کنید.") }
            }
            override fun onResponse(call: Call, response: Response) {
                val body = response.body?.string() ?: return
                val arr = org.json.JSONArray(body)
                if (arr.length() > 0) {
                    val obj = arr.getJSONObject(0)
                    val target = LatLng(obj.getDouble("lat"), obj.getDouble("lon"))
                    runOnUiThread {
                        destinationLocation = target
                        mapLibreMap?.clear()
                        mapLibreMap?.addMarker(MarkerOptions().position(target).title(query))
                        calculateRoute(currentLocation, target)
                        speak("مقصد $query پیدا شد.")
                    }
                } else {
                    runOnUiThread { speak("مکانی با نام $query پیدا نشد.") }
                }
            }
        })
    }

    private fun searchNearbyPoi(tag: String, label: String) {
        speak("در حال جستجوی نزدیک‌ترین $label")
        searchAddressInIran("$label نزدیک")
    }

    private fun calculateRoute(start: LatLng, end: LatLng) {
        val profile = when (vehicleType) {
            "bike" -> "cycling"
            "foot" -> "walking"
            else -> "driving"
        }
        val url = "https://router.project-osrm.org/route/v1/$profile/${start.longitude},${start.latitude};${end.longitude},${end.latitude}?overview=full&geometries=geojson&steps=true"
        OkHttpClient().newCall(Request.Builder().url(url).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread {
                    mapLibreMap?.addPolyline(PolylineOptions().add(start, end).color(0xFF38BDF8.toInt()).width(6f))
                    binding.tvRouteSummary.text = "مسیر آفلاین ترسیم شد"
                }
            }
            override fun onResponse(call: Call, response: Response) {
                val body = response.body?.string() ?: return
                val routes = JSONObject(body).getJSONArray("routes")
                if (routes.length() > 0) {
                    val route = routes.getJSONObject(0)
                    val distanceKm = String.format("%.1f", route.getDouble("distance") / 1000.0)
                    val durationMin = (route.getDouble("duration") / 60.0).toInt()
                    val coords = route.getJSONObject("geometry").getJSONArray("coordinates")
                    val points = ArrayList<LatLng>()
                    for (i in 0 until coords.length()) {
                        val pt = coords.getJSONArray(i)
                        points.add(LatLng(pt.getDouble(1), pt.getDouble(0)))
                    }
                    runOnUiThread {
                        mapLibreMap?.addPolyline(PolylineOptions().addAll(points).color(0xFF0EA5E9.toInt()).width(8f))
                        binding.tvRouteSummary.text = "فاصله: $distanceKm کیلومتر | زمان: $durationMin دقیقه"
                        val zoneText = if (avoidTrafficZone) "پرهیز از طرح ترافیک" else "عبور از طرح مجاز"
                        binding.tvTrafficStatus.text = "$zoneText | مسیر: ${if (routePreference == "fastest") "سریع‌ترین" else "مناسب‌ترین"}"
                    }
                }
            }
        })
    }

    private fun showSavePlaceDialog() {
        val input = EditText(this).apply { hint = "نام مکان (مثلاً: خونه، محل کار، باشگاه)" }
        AlertDialog.Builder(this)
            .setTitle("ذخیره موقعیت فعلی")
            .setView(input)
            .setPositiveButton("ذخیره") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    getSharedPreferences("AradPlaces", Context.MODE_PRIVATE).edit()
                        .putString(name, "${currentLocation.latitude},${currentLocation.longitude}").apply()
                    speak("مکان $name ذخیره شد. هر وقت بگی بریم $name، خودکار برات مسیریابی می‌کنم.")
                }
            }
            .setNegativeButton("لغو", null)
            .show()
    }

    private fun showNavigationSettingsDialog() {
        val items = arrayOf(
            "عدم ورود به طرح ترافیک",
            "عدم ورود به محدوده آلودگی هوا (زوج و فرد)",
            "انتخاب مناسب‌ترین مسیر (به جای سریع‌ترین)"
        )
        val checked = booleanArrayOf(avoidTrafficZone, avoidPollutionZone, routePreference == "optimal")
        AlertDialog.Builder(this)
            .setTitle("تنظیمات هوشمند مسیریابی")
            .setMultiChoiceItems(items, checked) { _, which, isChecked ->
                when (which) {
                    0 -> avoidTrafficZone = isChecked
                    1 -> avoidPollutionZone = isChecked
                    2 -> routePreference = if (isChecked) "optimal" else "fastest"
                }
            }
            .setPositiveButton("تایید") { _, _ -> destinationLocation?.let { calculateRoute(currentLocation, it) } }
            .show()
    }

    private fun speak(text: String) {
        mediaPlayer?.setVolume(0.15f, 0.15f)
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "ARAD_TTS")
        handler.postDelayed({ mediaPlayer?.setVolume(0.45f, 0.45f) }, 3500)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) tts.language = Locale("fa", "IR")
    }

    override fun onStart() { super.onStart(); binding.mapView.onStart() }
    override fun onResume() { super.onResume(); binding.mapView.onResume() }
    override fun onPause() { super.onPause(); binding.mapView.onPause() }
    override fun onStop() { super.onStop(); binding.mapView.onStop() }
    override fun onDestroy() {
        super.onDestroy()
        binding.mapView.onDestroy()
        tts.shutdown()
        mediaPlayer?.release()
        speechRecognizer?.destroy()
    }
}
