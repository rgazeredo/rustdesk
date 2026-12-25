"""Android 14 lifecycle backport for the AZSign-patched RustDesk 1.4.9 tag."""
from pathlib import Path
import sys

app = Path(sys.argv[1]) / "flutter/android/app"
main = app / "src/main"
manifest = main / "AndroidManifest.xml"
service = main / "kotlin/com/carriez/flutter_hbb/MainService.kt"
audio = service.with_name("AudioRecordHandle.kt")
sources = {path: path.read_text() for path in (app / "build.gradle", manifest, service, audio)}
pending = sources.copy()
states = set()


def patch(path, old, new, count=1):
    source = sources[path]
    # Some replacements include the old anchor, e.g. the base FGS permission.
    if source.count(new) == count and old not in source.replace(new, ""):
        states.add("final")
    elif new not in source and source.count(old) == count and pending[path].count(old) == count:
        states.add("original")
        pending[path] = pending[path].replace(old, new)
    else:
        raise SystemExit(f"Unexpected 1.4.9 source in {path.name}: {old.splitlines()[0]}")


patch(app / "build.gradle", "targetSdkVersion 33", "targetSdkVersion 34")
permission = '    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />'
patch(manifest, permission, permission + """
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MICROPHONE" />""")
patch(manifest, 'android:foregroundServiceType="mediaProjection" />', '''android:exported="false"
            android:foregroundServiceType="specialUse|mediaProjection|microphone">
            <property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
                android:value="Remote support host waiting for an authorized session" />
        </service>''')

patch(service, "import android.content.pm.PackageManager",
      "import android.content.pm.PackageManager\nimport android.content.pm.ServiceInfo")
patch(service, "    private var mediaProjection: MediaProjection? = null", """
    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var microphoneActive = false

    @Synchronized
    private fun releaseProjection() {
        val old = mediaProjection ?: return
        mediaProjection = null
        _isReady = false
        projectionCallback?.let { old.unregisterCallback(it) }
        projectionCallback = null
        virtualDisplay?.release()
        virtualDisplay = null
        stopCapture()
        old.stop()
    }

    @Synchronized
    private fun acceptProjection(manager: MediaProjectionManager, result: Intent) {
        val resume = isStart
        releaseProjection()
        try {
            // Only the successful system consent activity supplies this result.
            if (Build.VERSION.SDK_INT >= 29) createForegroundNotification(projecting = true)
            val projection = manager.getMediaProjection(Activity.RESULT_OK, result) ?: return
            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    synchronized(this@MainService) {
                        if (mediaProjection !== projection) return
                        releaseProjection()
                        if (Build.VERSION.SDK_INT >= 29) createForegroundNotification()
                        checkMediaPermission()
                    }
                }
            }
            projection.registerCallback(callback, Handler(Looper.getMainLooper()))
            projectionCallback = callback
            mediaProjection = projection
            _isReady = true
        } catch (error: SecurityException) {
            Log.w(logTag, "Screen sharing was not authorized", error)
        } catch (error: IllegalStateException) {
            Log.w(logTag, "Screen sharing is unavailable", error)
        } finally {
            if (mediaProjection == null && Build.VERSION.SDK_INT >= 29) createForegroundNotification()
            checkMediaPermission()
        }
        if (resume && _isReady) startCapture()
    }
""".strip("\n"))
patch(service, """                mediaProjection =
                    mediaProjectionManager.getMediaProjection(Activity.RESULT_OK, it)
                checkMediaPermission()
                _isReady = true""", """                acceptProjection(mediaProjectionManager, it)""")
patch(service, """        checkMediaPermission()
        stopService(Intent(this, FloatingWindowService::class.java))""",
      """        releaseProjection()
        checkMediaPermission()
        stopService(Intent(this, FloatingWindowService::class.java))""")
patch(service, """        stopCapture()

        if (reuseVirtualDisplay) {
            virtualDisplay?.release()
            virtualDisplay = null
        }

        mediaProjection = null""", """        if (mediaProjection != null) releaseProjection() else stopCapture()""")

# Playback audio remains disabled. Voice calls use AudioSource.VOICE_COMMUNICATION.
patch(service, "    fun onVoiceCallStarted(): Boolean {", """    @Synchronized
    private fun voiceCall(enabled: Boolean, change: () -> Boolean): Boolean {
        if (Build.VERSION.SDK_INT < 30) return change()
        if (enabled && !microphoneActive) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
            try {
                createForegroundNotification(microphone = true)
            } catch (error: SecurityException) {
                return false
            } catch (error: IllegalStateException) {
                return false
            }
            microphoneActive = true
        }
        var success = false
        try {
            success = change()
            return success
        } finally {
            if (microphoneActive && (!enabled || !success)) {
                microphoneActive = false
                createForegroundNotification()
            }
        }
    }

    fun onVoiceCallStarted(): Boolean {""")
for method, active in [("onVoiceCallStarted", "true"), ("onVoiceCallClosed", "false"),
                       ("switchToVoiceCall", "true"), ("switchOutVoiceCall", "false")]:
    call = f"audioRecordHandle.{method}(mediaProjection)"
    patch(service, call, f"voiceCall({active}) {{ {call} }}")
patch(service, "        audioRecordHandle.tryReleaseAudio()", """        audioRecordHandle.tryReleaseAudio()
        if (microphoneActive) {
            microphoneActive = false
            createForegroundNotification()
        }""")
patch(service, "    private fun createForegroundNotification() {", """    private fun createForegroundNotification(
        projecting: Boolean = mediaProjection != null,
        microphone: Boolean = microphoneActive
    ) {""")
patch(service, "        startForeground(DEFAULT_NOTIFY_ID, notification)", """        if (Build.VERSION.SDK_INT >= 29) {
            var types = if (Build.VERSION.SDK_INT >= 34) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE
            }
            if (projecting) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (Build.VERSION.SDK_INT >= 30 && microphone) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            startForeground(DEFAULT_NOTIFY_ID, notification, types)
        } else {
            startForeground(DEFAULT_NOTIFY_ID, notification)
        }""")

# A recorder object alone does not mean that capture has started.
patch(audio, "    private var audioRecordStat = false", "    @Volatile private var audioRecordStat = false")
patch(audio, "        if (minBufferSize == 0) {", "        if (minBufferSize <= 0) {")
patch(audio, """    fun startAudioRecorder() {
        checkAudioReader()
        if (audioReader != null && audioRecorder != null && minBufferSize != 0) {
            try {
                FFI.setFrameRawEnable("audio", true)
                audioRecorder!!.startRecording()
                audioRecordStat = true
                audioThread = thread {
                    while (audioRecordStat) {
                        audioReader!!.readSync(audioRecorder!!)?.let {
                            FFI.onAudioFrameUpdate(it)
                        }
                    }
                    // let's release here rather than onDestroy to avoid threading issue
                    audioRecorder?.release()
                    audioRecorder = null
                    minBufferSize = 0
                    FFI.setFrameRawEnable("audio", false)
                    Log.d(logTag, "Exit audio thread")
                }
            } catch (e: Exception) {
                Log.d(logTag, "startAudioRecorder fail:$e")
            }
        } else {
            Log.d(logTag, "startAudioRecorder fail")
        }
    }""", """    fun startAudioRecorder(): Boolean {
        val recorder = audioRecorder ?: return false
        try {
            checkAudioReader()
            val reader = checkNotNull(audioReader)
            check(minBufferSize > 0)
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            audioRecordStat = true
            FFI.setFrameRawEnable("audio", true)
            audioThread = thread {
                try {
                    while (audioRecordStat) {
                        reader.readSync(recorder)?.let { FFI.onAudioFrameUpdate(it) }
                    }
                } finally {
                    releaseRecorder(recorder)
                }
            }
            return true
        } catch (error: Exception) {
            releaseRecorder(recorder)
            Log.e(logTag, "Audio recording did not start", error)
            return false
        }
    }

    private fun releaseRecorder(recorder: AudioRecord) {
        audioRecordStat = false
        audioRecorder = null
        audioReader = null
        minBufferSize = 0
        FFI.setFrameRawEnable("audio", false)
        recorder.release()
    }""")
patch(audio, "if (it.getAudioSource() == MediaRecorder.AudioSource.VOICE_COMMUNICATION) {",
      """if (audioRecordStat && it.recordingState == AudioRecord.RECORDSTATE_RECORDING &&
                it.getAudioSource() == MediaRecorder.AudioSource.VOICE_COMMUNICATION) {""")
patch(audio, "        startAudioRecorder()\n        return true", "        return startAudioRecorder()", count=2)

# A failed projection must be retired before MainActivity can ask for fresh consent.
patch(service, """        surface = createSurface()

        if (useVP9) {
            startVP9VideoRecorder(mediaProjection!!)
        } else {
            startRawVideoRecorder(mediaProjection!!)
        }""", """        val attached = try {
            surface = createSurface()
            if (useVP9) {
                startVP9VideoRecorder(mediaProjection!!)
            } else {
                startRawVideoRecorder(mediaProjection!!)
            }
            surface?.isValid == true && virtualDisplay?.surface === surface
        } catch (error: RuntimeException) {
            Log.w(logTag, "Could not attach projection display", error)
            false
        }
        if (!attached) {
            releaseProjection()
            if (Build.VERSION.SDK_INT >= 29) createForegroundNotification()
            checkMediaPermission()
            return false
        }""")
patch(service, """        try {
            virtualDisplay?.let {
                it.resize(SCREEN_INFO.width, SCREEN_INFO.height, SCREEN_INFO.dpi)
                it.setSurface(s)
            } ?: let {
                virtualDisplay = mp.createVirtualDisplay(
                    "RustDeskVD",
                    SCREEN_INFO.width, SCREEN_INFO.height, SCREEN_INFO.dpi, VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    s, null, null
                )
            }
        } catch (e: SecurityException) {
            Log.w(logTag, "createOrSetVirtualDisplay: got SecurityException, re-requesting confirmation");
            // This initiates a prompt dialog for the user to confirm screen projection.
            requestMediaProjection()
        }""", """        virtualDisplay?.let {
            it.resize(SCREEN_INFO.width, SCREEN_INFO.height, SCREEN_INFO.dpi)
            it.setSurface(s)
        } ?: let {
            virtualDisplay = mp.createVirtualDisplay(
                "RustDeskVD",
                SCREEN_INFO.width, SCREEN_INFO.height, SCREEN_INFO.dpi, VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                s, null, null
            )
        }""")
patch(service, "        surface?.release()", "        surface?.release()\n        surface = null")

if len(states) != 1:
    raise SystemExit("Mixed Android 14 patch state, no files changed")
if states == {"original"}:
    for path, source in pending.items():
        path.write_text(source)
