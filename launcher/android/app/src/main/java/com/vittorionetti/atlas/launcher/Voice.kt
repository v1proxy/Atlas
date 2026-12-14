package com.vittorionetti.atlas.launcher

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import org.json.JSONObject

/**
 * Voice in the home search (1.9.0; 1.9.1: English, and pauses).
 *
 * Android's speech service listens inside Atlas while the mic is on. The words come back to the home page while you
 * say them ("partial") and once more when you are done ("final"), so the search fills in the way typing fills it.
 * It listens for US English whatever the phone's own language. A pause no longer ends it: when Google's recognizer
 * closes a stretch of speech, a new stretch starts at once and its words are added, until nothing more is said for
 * [QUIET_MS] or the mic is tapped. [stop] ends it now and keeps what it heard; [cancel] ends it with nothing more to
 * say. A ring around the mic follows your voice ("level").
 * If the phone's own speech service has no English, Google's app listens instead (it works online).
 * Each stretch gets a new recognizer, and one that was stopped or replaced never speaks again.
 * Everything here runs on the main thread, as Android requires.
 */
class Voice(private val act: Activity, private val send: (JSONObject) -> Unit) {
    private var sr: SpeechRecognizer? = null
    private var gen = 0
    private var levelAt = 0L
    private var said = ""                     // the stretches already heard, before the last pause
    private var stopping = false              // the mic was tapped again: finish with what was heard
    private var viaGoogleApp = false          // the phone's own service had no English: Google's app listens instead
    private var waiting: Runnable? = null     // the next stretch about to start, or the wait for more speech
    private val main = Handler(Looper.getMainLooper())

    /** Is there a speech service on the phone to listen with? */
    fun available(): Boolean = SpeechRecognizer.isRecognitionAvailable(act)

    fun start() {
        cancel()
        said = ""
        stopping = false
        listen(true)
    }

    /** The mic again: stop listening now and keep the words heard so far (they still come, as "final"). */
    fun stop() {
        stopping = true
        if (waiting != null) finish(said)     // between stretches, or waiting for more: nothing more is coming
        else sr?.stopListening()
    }

    /** Back, a touch elsewhere, the Home button, Atlas off the screen: stop now, and nothing more comes. */
    fun cancel() {
        gen++
        clearWait()
        drop(true)
    }

    private fun listen(first: Boolean) {
        val my = ++gen
        val r = create()
        sr = r
        fun out(state: String, more: JSONObject.() -> Unit = {}) {
            if (my == gen) send(JSONObject().put("state", state).apply(more))
        }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (my != gen) return
                if (first) out("ready") else later(QUIET_MS) { finish(said) }     // nothing more said: done
            }
            override fun onBeginningOfSpeech() {
                if (my != gen) return
                if (!first) clearWait()
                out("speech")
            }
            override fun onRmsChanged(rmsdB: Float) {
                val now = SystemClock.uptimeMillis()
                if (now - levelAt < 60) return
                levelAt = now
                out("level") { put("level", ((rmsdB + 2f) / 12f).coerceIn(0f, 1f).toDouble()) }
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() = out("end")
            override fun onPartialResults(partialResults: Bundle?) {
                val t = words(partialResults, true)
                if (t.isNotEmpty()) out("partial") { put("text", join(said, t)) }
            }
            override fun onResults(results: Bundle?) {
                if (my != gen) return
                val t = words(results, false)
                val all = join(said, t)
                if (stopping || t.isEmpty()) return finish(all)
                said = all
                out("partial") { put("text", all) }
                later(NEXT_MS) { drop(true); listen(false) }      // a pause: listen on for more
            }
            override fun onError(error: Int) {
                if (my != gen) return
                // 12 and 13: this service has no English (not supported, or not downloaded): Google's app, once
                if (first && said.isEmpty() && !viaGoogleApp && (error == 12 || error == 13) && googleApp() != null) {
                    viaGoogleApp = true
                    return later(NEXT_MS) { drop(true); listen(true) }
                }
                if (!first || said.isNotEmpty()) return finish(said)     // after words, any ending keeps them
                fail(error)
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        if (!first) later(QUIET_MS + 1500) { finish(said) }   // in case the next stretch never gets going
        r.startListening(intent())
    }

    private fun finish(text: String) {
        clearWait()
        send(JSONObject().put("state", "final").put("text", text))
        gen++
        drop(false)
    }

    private fun fail(code: Int) {
        clearWait()
        send(JSONObject().put("state", "error").put("code", code))
        gen++
        drop(false)
    }

    private fun later(ms: Long, block: () -> Unit) {
        clearWait()
        val w = Runnable { waiting = null; block() }
        waiting = w
        main.postDelayed(w, ms)
    }

    private fun clearWait() {
        waiting?.let { main.removeCallbacks(it) }
        waiting = null
    }

    /** Let the recognizer go: at once, or after its own call has returned (from inside one of its callbacks). */
    private fun drop(now: Boolean) {
        val r = sr ?: return
        sr = null
        try { r.cancel() } catch (e: Exception) { /* it had already finished */ }
        if (now) r.destroy() else main.post { r.destroy() }
    }

    private fun create(): SpeechRecognizer {
        val g = if (viaGoogleApp) googleApp() else null
        return if (g != null) SpeechRecognizer.createSpeechRecognizer(act, g) else SpeechRecognizer.createSpeechRecognizer(act)
    }

    @Suppress("DEPRECATION")
    private fun googleApp(): ComponentName? = act.packageManager
        .queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
        .firstOrNull { it.serviceInfo?.packageName == GOOGLE_APP }
        ?.let { ComponentName(it.serviceInfo.packageName, it.serviceInfo.name) }

    private fun intent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_WEB_SEARCH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, LANG)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, LANG)
        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        // services that honor these wait longer before closing a stretch (the restart above covers those that don't)
        .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
        .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
        .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, act.packageName)

    companion object {
        private const val LANG = "en-US"                 // he speaks English to it, whatever the phone's language
        private const val QUIET_MS = 1800L               // after a pause, how long to wait for more words
        private const val NEXT_MS = 60L                  // the breath between one stretch and the next
        private const val GOOGLE_APP = "com.google.android.googlequicksearchbox"

        /** The best guess. While you speak, Google also sends the end it isn't sure of yet; it goes on the end here too. */
        private fun words(b: Bundle?, partial: Boolean): String {
            val sure = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            val unsure = if (partial) b?.getStringArrayList("android.speech.extra.UNSTABLE_TEXT")?.firstOrNull()?.trim().orEmpty() else ""
            return join(sure, unsure)
        }

        private fun join(a: String, b: String): String = listOf(a, b).filter { it.isNotBlank() }.joinToString(" ")

        /** No speech service to listen with: Google's own voice box, which needs nothing allowed. Its words come back
         *  through onActivityResult. */
        fun boxIntent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_WEB_SEARCH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, LANG)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Find an app or file, or search Google")

        fun picked(data: Intent?): String = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim().orEmpty()
    }
}
