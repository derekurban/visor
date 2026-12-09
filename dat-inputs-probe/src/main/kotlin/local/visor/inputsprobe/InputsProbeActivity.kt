package local.visor.inputsprobe

import android.Manifest.permission.BLUETOOTH_CONNECT
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.view.KeyEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.DatError
import com.meta.wearable.dat.core.types.DatResult
import com.meta.wearable.dat.core.types.RegistrationState
import com.meta.wearable.dat.core.types.WearablesError
import com.meta.wearable.dat.inputs.addInputs
import com.meta.wearable.dat.inputs.removeInputs
import com.meta.wearable.dat.inputs.types.InputEvent
import com.meta.wearable.dat.inputs.types.InputSource
import com.meta.wearable.dat.inputs.types.InputsConfiguration
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class InputsProbeActivity : ComponentActivity() {
    private lateinit var register: Button
    private lateinit var start: Button
    private lateinit var stop: Button
    private lateinit var mediaButton: Button
    private lateinit var history: TextView
    private lateinit var screen: ScrollView
    private val entries = ArrayDeque<String>()
    private var initialized = false
    private var session: DeviceSession? = null
    private var sessionJob: Job? = null
    private var inputsJob: Job? = null
    private var mediaSession: MediaSession? = null
    private var mediaAudio: AudioTrack? = null

    private val bluetooth = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) registerWithMeta() else append(getString(R.string.bluetooth_required))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (16 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
            addView(TextView(context).apply { setText(R.string.instructions) })
            register = Button(context).apply {
                setText(R.string.register)
                setOnClickListener {
                    if (hasBluetooth()) registerWithMeta() else bluetooth.launch(BLUETOOTH_CONNECT)
                }
            }
            start = Button(context).apply {
                setText(R.string.start)
                isEnabled = false
                setOnClickListener { startSession() }
            }
            stop = Button(context).apply {
                setText(R.string.stop)
                isEnabled = false
                setOnClickListener {
                    isEnabled = false
                    removeInputs()
                    session?.stop()
                }
            }
            history = TextView(context).apply { setTextIsSelectable(true) }
            addView(register)
            addView(start)
            addView(stop)
            mediaButton = Button(context).apply {
                setText(R.string.start_media)
                setOnClickListener { if (mediaSession == null) startMediaProbe() else stopMediaProbe() }
            }
            addView(mediaButton)
            addView(history)
        }
        screen = ScrollView(this).apply { addView(content) }
        ViewCompat.setOnApplyWindowInsetsListener(screen) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(screen)
        if (hasBluetooth()) initialize()
    }

    private fun hasBluetooth() = checkSelfPermission(BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun initialize(): Boolean {
        if (initialized) return true
        val error = Wearables.initialize(applicationContext).errorOrNull()
        if (error != null && error != WearablesError.ALREADY_INITIALIZED) {
            append(getString(R.string.sdk_error, error.description))
            return false
        }
        initialized = true
        lifecycleScope.launch {
            Wearables.registrationState.collect {
                append(getString(R.string.registration_state, it.name))
                updateButtons()
            }
        }
        lifecycleScope.launch {
            Wearables.registrationErrorStream.collect { append(getString(R.string.sdk_error, it.description)) }
        }
        return true
    }

    private fun registerWithMeta() {
        if (initialize() && Wearables.registrationState.value != RegistrationState.REGISTERED) {
            Wearables.startRegistration(this)
        }
    }

    private fun startSession() {
        val active = Wearables.createSession(AutoDeviceSelector()).getOrNullOrShowError() ?: return
        session = active
        updateButtons()
        screen.keepScreenOn = true
        sessionJob = lifecycleScope.launch {
            launch { active.errors.collect { append(getString(R.string.sdk_error, it.description)) } }
            active.state.collect { state ->
                append(getString(R.string.session_state, state.name))
                when (state) {
                    DeviceSessionState.STARTED -> if (inputsJob == null) attachInputs(active)
                    DeviceSessionState.STOPPED -> releaseSession()
                    else -> Unit
                }
            }
        }
        active.start()
    }

    private fun attachInputs(active: DeviceSession) {
        val configuration = InputsConfiguration(
            sources = setOf(InputSource.ACTION_BUTTON, InputSource.CAPTURE_BUTTON, InputSource.CAPTOUCH),
            consumeBack = false,
        )
        val inputs = active.addInputs(configuration).getOrNullOrShowError() ?: return
        inputsJob = lifecycleScope.launch {
            launch { inputs.state.collect { append(getString(R.string.inputs_state, it.name)) } }
            launch {
                inputs.errors.collect { error ->
                    if (error != null) append(getString(R.string.inputs_error, error.name, error.description))
                }
            }
            inputs.events.collect { append(eventLine(it)) }
        }
    }

    private fun eventLine(event: InputEvent): String {
        val detail = when (event) {
            is InputEvent.Button -> event.button.name
            is InputEvent.Capture -> event.pressType.name
            is InputEvent.Nav -> event.direction.name
            is InputEvent.Drag -> event.action.name
            is InputEvent.Select -> "SELECT"
            is InputEvent.Back -> "BACK"
        }
        return getString(R.string.event, event.source.name, detail, event.timestampMs)
    }

    private fun <T, E : DatError> DatResult<T, E>.getOrNullOrShowError(): T? =
        onFailure { error, _ -> append(getString(R.string.sdk_error, error.description)) }.getOrNull()

    private fun removeInputs() {
        inputsJob?.cancel() ?: return
        inputsJob = null
        session?.takeIf { it.state.value != DeviceSessionState.STOPPED }?.removeInputs()?.getOrNullOrShowError()
    }

    private fun releaseSession() {
        removeInputs()
        sessionJob?.cancel()
        sessionJob = null
        session = null
        screen.keepScreenOn = mediaSession != null
        updateButtons()
    }

    private fun updateButtons() {
        val registered = initialized && Wearables.registrationState.value == RegistrationState.REGISTERED
        register.isEnabled = !registered
        start.isEnabled = registered && session == null
        stop.isEnabled = session != null
    }

    private fun append(line: String) {
        entries.addFirst(line)
        if (entries.size > 50) entries.removeLast()
        history.text = entries.joinToString("\n")
    }

    private fun startMediaProbe() {
        mediaSession = MediaSession(this, "VisorMediaKeys").apply {
            setPlaybackState(PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                .setState(PlaybackState.STATE_PLAYING, 0, 1f)
                .build())
            setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val event = IntentCompat.getParcelableExtra(mediaButtonIntent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                        ?: return false
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        append(getString(R.string.media_event, KeyEvent.keyCodeToString(event.keyCode)))
                    }
                    return true
                }
            })
            isActive = true
        }
        // Android selects the media-button session for a process that is actually playing audio.
        val silence = ShortArray(4_800)
        val playing = runCatching {
            val audio = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(48_000)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(silence.size * Short.SIZE_BYTES)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            mediaAudio = audio
            check(audio.write(silence, 0, silence.size) == silence.size)
            check(audio.setLoopPoints(0, silence.size, -1) == AudioTrack.SUCCESS)
            audio.play()
        }
        if (playing.isFailure) {
            stopMediaProbe()
            append(getString(R.string.media_failed))
            return
        }
        screen.keepScreenOn = true
        mediaButton.setText(R.string.stop_media)
        append(getString(R.string.media_ready))
    }

    private fun stopMediaProbe() {
        mediaAudio?.release()
        mediaAudio = null
        mediaSession?.release()
        mediaSession = null
        screen.keepScreenOn = session != null
        mediaButton.setText(R.string.start_media)
    }

    override fun onStop() {
        stopMediaProbe()
        super.onStop()
    }

    override fun onDestroy() {
        val active = session
        releaseSession()
        active?.stop()
        super.onDestroy()
    }
}
