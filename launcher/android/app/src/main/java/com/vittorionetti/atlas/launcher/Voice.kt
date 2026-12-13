package com.vittorionetti.atlas.launcher

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import org.json.JSONObject

/**
 * Voice in the home search (1.9.0).
 *
 * Android's speech service (Google's, on this phone) listens inside Atlas while the mic is on. The words come back to
 * the home page while you say them ("partial") and once more when you stop ("final"), so the search fills in the way
 * typing fills it. The service ends by itself when you pause; [stop] ends it now and keeps what it heard; [cancel] ends
 * it with nothing more to say. A ring around the mic follows your voice ("level").
 * Each listening gets a new recognizer, and one that was stopped or replaced never speaks again.
 * Everything here runs on the main thread, as Android requires.
 */
class Voice(private val act: Activity, private val send: (JSONObject) -> Unit) {
    private var sr: SpeechRecognizer? = null
    private var gen = 0
    private var levelAt = 0L
    private val main = Handler(Looper.getMainLooper())

    /** Is there a speech service on the phone to listen with? */
    fun available(): Boolean = SpeechRecognizer.isRecognitionAvailable(act)

    fun start() {
        cancel()
        val my = ++gen
        val r = SpeechRecognizer.createSpeechRecognizer(act)
        sr = r
        fun out(state: String, more: JSONObject.() -> Unit = {}) {
            if (my == gen) send(JSONObject().put("state", state).apply(more))
        }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = out("ready")
            override fun onBeginningOfSpeech() = out("speech")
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
                if (t.isNotEmpty()) out("partial") { put("text", t) }
            }
            override fun onResults(results: Bundle?) {
                out("final") { put("text", words(results, false)) }
                done(my)
            }
            override fun onError(error: Int) {
                out("error") { put("code", error) }
                done(my)
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_WEB_SEARCH)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, act.packageName))
    }

    /** The mic again: stop listening now. The words heard so far still come, as "final". */
    fun stop() {
        sr?.stopListening()
    }

    /** Back, a touch elsewhere, the Home button, Atlas off the screen: stop now, and nothing more comes. */
    fun cancel() {
        gen++
        val r = sr ?: return
        sr = null
        try { r.cancel() } catch (e: Exception) { /* it had already finished */ }
        r.destroy()
    }

    /** A recognizer that has had its say is let go, once its own call has returned. */
    private fun done(my: Int) {
        if (my != gen) return
        gen++
        val r = sr ?: return
        sr = null
        main.post { r.destroy() }
    }

    companion object {
        /** The best guess. While you speak, Google also sends the end it isn't sure of yet; it goes on the end here too. */
        private fun words(b: Bundle?, partial: Boolean): String {
            val sure = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            val unsure = if (partial) b?.getStringArrayList("android.speech.extra.UNSTABLE_TEXT")?.firstOrNull()?.trim().orEmpty() else ""
            return listOf(sure, unsure).filter { it.isNotEmpty() }.joinToString(" ")
        }

        /** No speech service to listen with: Google's own voice box, which needs nothing allowed. Its words come back
         *  through onActivityResult. */
        fun boxIntent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_WEB_SEARCH)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Find an app or file, or search Google")

        fun picked(data: Intent?): String = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim().orEmpty()
    }
}
