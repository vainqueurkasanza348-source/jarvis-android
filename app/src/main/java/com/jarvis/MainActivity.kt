package com.jarvis

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity(), TextToSpeech.OnInitListener {

    private val API_URL = "https://jarvis-it57.vercel.app/api/chat"
    private val ui = Handler(Looper.getMainLooper())
    private val history = JSONArray()
    private var listening = false
    private var awaitingQuestion = false
    private var ready = false
    private lateinit var status: TextView
    private lateinit var button: Button
    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    private val prefs by lazy { getSharedPreferences("jarvis", MODE_PRIVATE) }
    private val serviceIntent by lazy { Intent(this, ListenService::class.java) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
            setBackgroundColor(0xFF030A14.toInt())
        }
        status = TextView(this).apply {
            text = "JARVIS prêt"
            textSize = 22f
            setTextColor(0xFF00D9FF.toInt())
            gravity = Gravity.CENTER
        }
        button = Button(this).apply {
            text = "DÉMARRER L'ÉCOUTE"
            setOnClickListener { toggle() }
        }
        layout.addView(status)
        layout.addView(button)
        setContentView(layout)
        tts = TextToSpeech(this, this)
    }

    override fun onInit(s: Int) {
        if (s == TextToSpeech.SUCCESS) {
            val t = tts ?: return
            t.language = Locale.FRENCH
            t.setSpeechRate(0.95f)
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
            stopService(serviceIntent)
            button.text = "DÉMARRER L'ÉCOUTE"
            setStatus("EN PAUSE")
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

    // Gère la mémoire en local, sinon envoie la question à l'IA
    private fun process(q: String) {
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
        askServer(q)
    }

    private fun askServer(question: String) {
        setStatus("JARVIS RÉFLÉCHIT...")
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

    private fun speak(text: String) {
        setStatus(text)
        ui.post { recognizer?.cancel() }
        if (ready) {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis-" + System.currentTimeMillis())
        } else {
            restart()
        }
    }

    override fun onDestroy() {
        stopService(serviceIntent)
        tts?.shutdown()
        recognizer?.destroy()
        super.onDestroy()
    }
}
