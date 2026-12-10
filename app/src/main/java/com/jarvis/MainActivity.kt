package com.jarvis

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.view.Gravity
import android.webkit.WebView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity(), TextToSpeech.OnInitListener {

    private val API_URL = "https://jarvis-it57.vercel.app/api/chat"
    private val TTS_URL = "https://jarvis-it57.vercel.app/api/tts"
    private val ui = Handler(Looper.getMainLooper())
    private val history = JSONArray()
    private var listening = false
    private var awaitingQuestion = false
    private var ready = false
    private lateinit var web: WebView
    private lateinit var status: TextView
    private lateinit var button: Button
    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    private var mediaPlayer: MediaPlayer? = null
    private val prefs by lazy { getSharedPreferences("jarvis", MODE_PRIVATE) }
    private val serviceIntent by lazy { Intent(this, ListenService::class.java) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this).apply {
            setBackgroundColor(0xFF050B16.toInt())
        }

        // Animation de l'agent (fichier app/src/main/assets/jarvis_anim.html)
        web = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            loadUrl("file:///android_asset/jarvis_anim.html")
        }
        root.addView(
            web,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )

        status = TextView(this).apply {
            text = "JARVIS prêt"
            textSize = 18f
            setTextColor(0xFF00D9FF.toInt())
            gravity = Gravity.CENTER
            setPadding(24, 96, 24, 0)
        }
        root.addView(
            status,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        )

        button = Button(this).apply {
            text = "DÉMARRER L'ÉCOUTE"
            setOnClickListener { toggle() }
        }
        root.addView(
            button,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = 96 }
        )

        setContentView(root)
        tts = TextToSpeech(this, this)
    }

    // Change l'état visuel de l'agent : idle, listening, thinking, speaking
    private fun setAgent(state: String) {
        ui.post { web.evaluateJavascript("setState('$state')", null) }
    }

    override fun onInit(s: Int) {
        if (s == TextToSpeech.SUCCESS) {
            val t = tts ?: return
            t.language = Locale.FRENCH
            t.setSpeechRate(prefs.getFloat("vitesse", 0.95f))
            t.setPitch(1.0f)
            val frVoices = t.voices?.filter { it.locale.language == "fr" } ?: emptyList()
            val best = frVoices.firstOrNull { it.quality >= Voice.QUALITY_HIGH } ?: frVoices.firstOrNull()
            best?.let { t.voice = it }
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { ui.post { if (listening) startOne() } }
                override fun onError(id: String?) { ui.post { if (listening) startOne() } }
            })
            ready = true
        }
    }

    private fun hasMicPermission() =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun toggle() {
        if (listening) {
            listening = false
            awaitingQuestion = false
            recognizer?.cancel()
            stopPlayer()
            stopService(serviceIntent)
            button.text = "DÉMARRER L'ÉCOUTE"
            setStatus("EN PAUSE")
            setAgent("idle")
        } else {
            if (!hasMicPermission()) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
                return
            }
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
            }
            listening = true
            button.text = "ARRÊTER"
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent) else startService(serviceIntent)
            startOne()
        }
    }

    private fun setStatus(t: String) = runOnUiThread { status.text = t }

    private fun startOne() {
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this)
            recognizer?.setRecognitionListener(listener)
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fr-FR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        }
        setStatus(if (awaitingQuestion) "JE VOUS ÉCOUTE, MONSIEUR..." else "EN ATTENTE DU MOT « JARVIS »")
        setAgent(if (awaitingQuestion) "listening" else "idle")
        recognizer?.startListening(intent)
    }

    private val listener = object : RecognitionListener {
        override fun onResults(results: Bundle?) {
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
            handle(text.lowercase(Locale.FRENCH))
        }
        override fun onError(error: Int) {
            ui.postDelayed({ if (listening) startOne() }, 800)
        }
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun restart() {
        ui.postDelayed({ if (listening) startOne() }, 300)
    }

    private fun handle(text: String) {
        if (text.isBlank()) { restart(); return }
        if (awaitingQuestion) {
            awaitingQuestion = false
            process(text)
            return
        }
        if (text.contains("jarvis")) {
            val question = text.substringAfter("jarvis").trim()
            if (question.isEmpty()) {
                awaitingQuestion = true
                speak("Oui, Monsieur ?")
            } else {
                process(question)
            }
        } else {
            restart()
        }
    }

    // Commandes locales d'abord, puis l'IA si rien ne correspond
    private fun process(q: String) {
        // Mémoire du prénom
        val m = Regex("(je m'appelle|mon nom est|appelle-moi)\\s+([\\p{L}'-]+)").find(q)
        if (m != null) {
            val p = m.groupValues[2].replaceFirstChar { it.uppercase() }
            prefs.edit().putString("prenom", p).apply()
            speak("Très bien, je retiendrai que vous vous appelez $p, Monsieur.")
            return
        }
        if (q.contains("comment je m'appelle")) {
            val p = prefs.getString("prenom", "") ?: ""
            speak(if (p.isNotEmpty()) "Vous vous appelez $p, Monsieur." else "Je ne connais pas encore votre prénom, Monsieur.")
            return
        }

        // Heure et date
        if (q.contains("quelle heure")) {
            speak("Il est ${SimpleDateFormat("HH:mm", Locale.FRENCH).format(Date())}, Monsieur.")
            return
        }
        if (q.contains("quelle date") || q.contains("quel jour")) {
            speak("Nous sommes le ${SimpleDateFormat("EEEE d MMMM yyyy", Locale.FRENCH).format(Date())}, Monsieur.")
            return
        }

        // Volume (avant la musique, pour que « mets le son » ne lance pas une appli)
        val audio = getSystemService(AUDIO_SERVICE) as AudioManager
        if (Regex("(monte|augmente|hausse|remonte).*(son|volume)").containsMatchIn(q)) {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            speak("Volume augmenté, Monsieur.")
            return
        }
        if (Regex("(baisse|diminue|réduis).*(son|volume)").containsMatchIn(q)) {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            speak("Volume baissé, Monsieur.")
            return
        }
        if (Regex("(maximum|max).*(son|volume)").containsMatchIn(q)) {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC), AudioManager.FLAG_SHOW_UI)
            speak("Volume au maximum, Monsieur.")
            return
        }
        if (Regex("(coupe|silence|muet).*(son|volume)").containsMatchIn(q)) {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
            speak("Son coupé, Monsieur.")
            return
        }

        // Lampe du téléphone
        if (Regex("(allume|allumer|active).*(lumière|flash|lampe|torche)").containsMatchIn(q)) {
            speak(if (setTorch(true)) "Lumière allumée, Monsieur." else "Je ne trouve pas la lampe de ce téléphone.")
            return
        }
        if (Regex("(éteins|éteindre|coupe|désactive).*(lumière|flash|lampe|torche)").containsMatchIn(q)) {
            speak(if (setTorch(false)) "Lumière éteinte, Monsieur." else "Je ne trouve pas la lampe de ce téléphone.")
            return
        }

        // Minuteur et rappel (chiffres uniquement, ex. « rappelle-moi dans 10 minutes »)
        val t = Regex("(minuteur|rappelle|rappel).*?(\\d+)\\s*(seconde|minute|heure)").find(q)
        if (t != null) {
            val n = t.groupValues[2].toInt()
            val secs = n * when (t.groupValues[3]) {
                "seconde" -> 1
                "minute" -> 60
                else -> 3600
            }
            val intent = Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, secs)
                .putExtra(AlarmClock.EXTRA_MESSAGE, "JARVIS")
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            if (intent.resolveActivity(packageManager) != null) {
                speak("Minuteur lancé pour $n ${t.groupValues[3]}, Monsieur.")
                startActivity(intent)
            } else {
                speak("Je ne peux pas créer de minuteur sur ce téléphone, Monsieur.")
            }
            return
        }

        // Photo
        if (Regex("(prends|prendre|fais).*photo").containsMatchIn(q)) {
            val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
            if (intent.resolveActivity(packageManager) != null) {
                speak("J'ouvre l'appareil photo, Monsieur.")
                startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } else {
                speak("Je ne trouve pas d'appareil photo, Monsieur.")
            }
            return
        }

        // Réglages système (Android interdit d'allumer ces fonctions directement, on ouvre l'écran)
        if (q.contains("bluetooth")) {
            speak("J'ouvre les réglages Bluetooth, Monsieur.")
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        if (q.contains("wifi") || q.contains("wi-fi")) {
            speak("J'ouvre les réglages Wi-Fi, Monsieur.")
            startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        if (q.contains("mode avion")) {
            speak("J'ouvre les réglages du mode avion, Monsieur.")
            startActivity(Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }

        // Vitesse de la voix
        if (q.contains("plus vite")) {
            changeSpeed(0.15f)
            speak("Je parle plus vite, Monsieur.")
            return
        }
        if (q.contains("plus lentement")) {
            changeSpeed(-0.15f)
            speak("Je parle plus lentement, Monsieur.")
            return
        }

        // Musique : première application de musique trouvée sur le téléphone
        if (Regex("(mets|met|joue|lance).*(musique|chanson)").containsMatchIn(q)) {
            val pkg = listOf("youtube music", "spotify", "deezer", "musique", "music", "apple music")
                .firstNotNullOfOrNull { findApp(it) }
            val intent = pkg?.let { packageManager.getLaunchIntentForPackage(it) }
            if (intent != null) {
                speak("Je lance la musique, Monsieur.")
                startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } else {
                speak("Je ne trouve pas d'application de musique sur ce téléphone, Monsieur.")
            }
            return
        }

        // Ouverture de n'importe quelle application installée
        if (Regex("(ouvre|ouvrir|lance|lancer)\\s").containsMatchIn(q)) {
            val name = extractAppName(q)
            if (name != null) {
                openAppByName(name)
                return
            }
        }

        askServer(q)
    }

    // Extrait le nom de l'application dans « ouvre WhatsApp », « ouvre le MetaTrader »…
    private fun extractAppName(q: String): String? {
        val m = Regex("(ouvre|ouvrir|lance|lancer)\\s+(?:l'|le |la |les |l )?(.+)").find(q) ?: return null
        return m.groupValues[2]
            .replace(Regex("\\b(s'il te plaît|s'il vous plaît|stp|application|appli|moi)\\b"), "")
            .trim()
            .ifEmpty { null }
    }

    // Liste les applications lançables et renvoie le nom du paquet correspondant
    private fun findApp(name: String): String? {
        val n = name.trim().lowercase(Locale.FRENCH)
        if (n.length < 2) return null
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = packageManager.queryIntentActivities(intent, 0).map {
            it.loadLabel(packageManager).toString().lowercase(Locale.FRENCH) to it.activityInfo.packageName
        }
        return (apps.firstOrNull { it.first == n }
            ?: apps.firstOrNull { it.first.contains(n) }
            ?: apps.firstOrNull { n.contains(it.first) && it.first.length >= 3 })?.second
    }

    private fun openAppByName(name: String) {
        val pkg = findApp(name)
        val intent = pkg?.let { packageManager.getLaunchIntentForPackage(it) }
        if (intent != null) {
            speak("J'ouvre ${name.replaceFirstChar { it.uppercase() }}, Monsieur.")
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            speak("Je ne trouve pas $name sur ce téléphone, Monsieur.")
        }
    }

    private fun changeSpeed(delta: Float) {
        val nouvelle = (prefs.getFloat("vitesse", 0.95f) + delta).coerceIn(0.5f, 2.0f)
        prefs.edit().putFloat("vitesse", nouvelle).apply()
        tts?.setSpeechRate(nouvelle)
    }

    private fun setTorch(on: Boolean): Boolean {
        return try {
            val cm = getSystemService(CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return false
            cm.setTorchMode(id, on)
            true
        } catch (e: CameraAccessException) {
            false
        }
    }

    private fun askServer(question: String) {
        setStatus("JARVIS RÉFLÉCHIT...")
        setAgent("thinking")
        thread {
            val reply: String = try {
                val conn = URL(API_URL).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.doOutput = true
                conn.connectTimeout = 15000
                conn.readTimeout = 60000
                val memory = JSONObject().put("prenom", prefs.getString("prenom", "") ?: "")
                val body = JSONObject()
                    .put("message", question)
                    .put("history", history)
                    .put("memory", memory)
                    .toString()
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val raw = (if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream)
                    .bufferedReader().use { it.readText() }
                val json = JSONObject(raw)
                if (json.has("reply")) json.getString("reply")
                else "Désolé Monsieur, je n'arrive pas à joindre mon cerveau."
            } catch (e: Exception) {
                "Désolé Monsieur, je n'ai pas de connexion pour le moment."
            }
            history.put(JSONObject().put("role", "user").put("content", question))
            history.put(JSONObject().put("role", "assistant").put("content", reply))
            speak(reply)
        }
    }

    // Demande l'audio au serveur (voix naturelle). Renvoie null si ça échoue.
    private fun fetchAudio(text: String): ByteArray? = try {
        val conn = URL(TTS_URL).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.setRequestProperty("Content-Type", "application/json")
        conn.doOutput = true
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        conn.outputStream.use { it.write(JSONObject().put("text", text).toString().toByteArray(Charsets.UTF_8)) }
        if (conn.responseCode in 200..299) conn.inputStream.use { it.readBytes() } else null
    } catch (e: Exception) {
        null
    }

    // Joue le fichier audio. Renvoie false si la lecture est impossible.
    private fun playAudio(bytes: ByteArray): Boolean {
        return try {
            val file = File(cacheDir, "jarvis.mp3")
            file.writeBytes(bytes)
            stopPlayer()
            mediaPlayer = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnCompletionListener { onSpoken() }
                setOnErrorListener { _, _, _ -> onSpoken(); true }
                prepare()
                start()
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun stopPlayer() {
        mediaPlayer?.release()
        mediaPlayer = null
    }

    // Appelé quand JARVIS a fini de parler : on réécoute si l'écoute est active
    private fun onSpoken() {
        stopPlayer()
        if (listening) startOne() else setAgent("idle")
    }

    private fun fallbackSpeak(text: String) {
        if (ready) {
            setAgent("speaking")
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis-" + System.currentTimeMillis())
        } else {
            restart()
        }
    }

    private fun speak(text: String) {
        setStatus(text)
        setAgent("speaking")
        ui.post { recognizer?.cancel() }
        thread {
            val bytes = fetchAudio(text)
            ui.post {
                val played = bytes != null && playAudio(bytes)
                if (!played) fallbackSpeak(text)
            }
        }
    }

    override fun onDestroy() {
        stopService(serviceIntent)
        stopPlayer()
        tts?.shutdown()
        recognizer?.destroy()
        web.destroy()
        super.onDestroy()
    }
}
