// test_android14.py inserts the patched methods at the two markers.
import kotlin.concurrent.thread

const val logTag = "test"
object Log {
    fun d(vararg args: Any) {}
    fun w(vararg args: Any) {}
    fun e(vararg args: Any) {}
}
object FFI {
    val enabled = mutableSetOf<String>()
    fun setFrameRawEnable(name: String, value: Boolean) {
        if (value) enabled.add(name) else enabled.remove(name)
    }
    fun onAudioFrameUpdate(frame: Int) {}
}
object Build { object VERSION { const val SDK_INT = 34 } }
object Manifest { object permission { const val RECORD_AUDIO = "audio" } }
object PackageManager { const val PERMISSION_GRANTED = 0 }
object MediaRecorder { object AudioSource { const val VOICE_COMMUNICATION = 7 } }
const val AUDIO_SAMPLE_RATE = 48000
const val AUDIO_CHANNEL_MASK = 1
const val AUDIO_ENCODING = 1
class AudioReader(size: Int, count: Int) {
    init { check(failure != "reader") }
    fun readSync(recorder: AudioRecord): Int? { Thread.sleep(1); return null }
}
var failure = ""
class AudioRecord {
    companion object {
        const val RECORDSTATE_RECORDING = 3
        fun getMinBufferSize(vararg args: Int) = if (failure == "buffer") -2 else 128
    }
    var released = false
    var recordingState = 0
    fun getAudioSource() = 7
    fun startRecording() {
        if (failure == "throw") throw SecurityException()
        if (failure != "silent") recordingState = RECORDSTATE_RECORDING
    }
    fun release() { released = true }
}
class Audio {
    var audioRecorder: AudioRecord? = null
    var audioReader: AudioReader? = null
    var minBufferSize = 0
    @Volatile var audioRecordStat = false
    var audioThread: Thread? = null
    val created = mutableListOf<AudioRecord>()
    fun createAudioRecorder(voice: Boolean, mp: MediaProjection?): Boolean {
        audioRecorder = AudioRecord().also { created.add(it) }
        return true
    }
    fun tryReleaseAudio() { audioRecordStat = false; audioThread?.join() }
    // AUDIO
}
object SCREEN_INFO { const val width = 100; const val height = 200; const val dpi = 96 }
const val VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR = 1
class Surface {
    var isValid = failure != "invalid"
    fun release() { isValid = false }
}
class Display(var target: Surface?) {
    val surface get() = target
    fun setSurface(s: Surface?) { target = s }
    fun resize(vararg size: Int) {}
    fun release() { target = null }
}
class MediaProjection {
    var stopped = false
    fun unregisterCallback(cb: Any) {}
    fun stop() { stopped = true }
    fun createVirtualDisplay(name: String, w: Int, h: Int, dpi: Int, flags: Int,
                             s: Surface, cb: Any?, handler: Any?) = when (failure) {
        "null" -> null
        "revoked" -> throw SecurityException()
        else -> Display(s)
    }
}
object MainActivity {
    val rdClipboardManager = this
    fun setCaptureStarted(value: Boolean) {}
}
object resources { object configuration { const val orientation = 1 } }
class Encoder { fun signalEndOfInputStream() {}; fun stop() {}; fun release() {} }
class Host {
    var microphoneActive = false
    var micType = false
    val audioRecordHandle = Audio()
    fun checkSelfPermission(name: String) = if (failure == "denied") -1 else 0
    fun createForegroundNotification(microphone: Boolean = microphoneActive) { micType = microphone }
    fun voice() = voiceCall(true) { audioRecordHandle.switchToVoiceCall(mediaProjection) }
    var mediaProjection: MediaProjection? = null
    var projectionCallback: Any? = null
    var virtualDisplay: Display? = null
    var surface: Surface? = null
    var imageReader: java.io.Closeable? = null
    var videoEncoder: Encoder? = null
    var _isReady = false
    var _isStart = false
    var _isAudioStart = false
    val isStart get() = _isStart
    val useVP9 = false
    val reuseVirtualDisplay = true
    fun updateScreenInfo(orientation: Int) {}
    fun createSurface() = Surface()
    fun startVP9VideoRecorder(mp: MediaProjection): Unit = error("unexpected VP9")
    fun checkMediaPermission() {}
    // SERVICE
}
fun main() {
    for (mode in listOf("denied", "throw", "silent", "buffer", "reader")) {
        val host = Host()
        failure = mode
        check(!host.voice() && !host.micType && !host.microphoneActive)
        val audio = host.audioRecordHandle
        check(audio.created.size == if (mode == "denied") 0 else 1)
        check(audio.created.all { it.released } && audio.audioRecorder == null && FFI.enabled.isEmpty())
        failure = ""
        check(host.voice() && host.micType && "audio" in FFI.enabled)
        host.stopCapture()
        check(!host.micType && FFI.enabled.isEmpty())
    }
    for (mode in listOf("null", "revoked", "invalid")) {
        val host = Host()
        val first = MediaProjection()
        host.mediaProjection = first
        host._isReady = true
        failure = mode
        check(!host.startCapture() && !host.isStart && !host._isReady)
        check(first.stopped && host.virtualDisplay == null && host.surface == null && FFI.enabled.isEmpty())
        failure = ""
        check(!host.startCapture()) // consent declined, no fresh projection
        host.mediaProjection = MediaProjection()
        host._isReady = true
        check(host.startCapture() && host.isStart && "video" in FFI.enabled)
        host.stopCapture()
        check(FFI.enabled.isEmpty())
    }
    println("PASS: microphone denial, throw, silent failure, buffer, reader, display null, revoke, invalid surface and retries")
}
