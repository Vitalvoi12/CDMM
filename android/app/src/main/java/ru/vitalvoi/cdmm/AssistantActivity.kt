package ru.vitalvoi.cdmm

import android.media.MediaPlayer
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BulletSpan
import android.text.style.StyleSpan
import java.io.File
import java.io.FileInputStream
import android.Manifest
import android.app.KeyguardManager
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.animation.LayoutTransition
import android.animation.ValueAnimator
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import org.json.JSONObject
import ru.vitalvoi.cdmm.core.*
import java.util.Locale
import java.util.UUID
import kotlin.math.*

private val ink = Color.rgb(241, 238, 231)
private val muted = Color.rgb(169, 165, 156)
private val coral = Color.rgb(233, 130, 106)
private val surface = Color.rgb(32, 32, 29)
private val panelColor = Color.rgb(21, 21, 21)
private val outline = Color.rgb(57, 55, 50)
private const val EVENT_PREVIEW_SIZE = 3
private val motion = PathInterpolator(.22f, 1f, .36f, 1f)
private val minuteFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm")
private val dayFormat = DateTimeFormatter.ofPattern("d MMMM", Locale.forLanguageTag("ru"))
private val clockFormat = DateTimeFormatter.ofPattern("HH:mm")
private val planPhrase = Regex("""^запланируй\s+(.+?)\s+на\s+(сегодня|завтра)[.!?]*$""", RegexOption.IGNORE_CASE)
private fun Context.dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

private class VoiceMeter(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = coral }
    private var level = 0f
    var target = 0f
        set(value) { field = value.coerceIn(0f, 1f); invalidate() }

    override fun onDraw(canvas: Canvas) {
        level += (target - level) * 0.32f
        val unit = resources.displayMetrics.density
        for (i in -12..12) {
            val center = width / 2f + i * unit * 2.8f
            val height = unit * (0.7f + level * (1f - abs(i) / 13f) * (4f + 12f * abs(cos(i * 1.9)).toFloat()))
            paint.alpha = 245 - abs(i) * 9
            canvas.drawRoundRect(center - unit * .55f, this.height / 2f - height,
                center + unit * .55f, this.height / 2f + height, 3 * unit, 3 * unit, paint)
        }
        if (abs(target - level) > 0.01f) postInvalidateOnAnimation()
    }
}

private class LoadingDots(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = muted }
    private val radius = context.dp(3).toFloat()
    private val spacing = context.dp(10).toFloat()
    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1050
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { invalidate() }
    }

    init {
        contentDescription = "Обработка запроса"
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) animator.start() else animator.cancel()
    }

    override fun onDraw(canvas: Canvas) {
        val phase = if (animator.isRunning) animator.animatedFraction else 0f
        for (index in 0..2) {
            val pulse = max(0f, sin((phase - index * .17f) * 2f * PI).toFloat())
            paint.alpha = (100 + 155 * pulse).roundToInt()
            canvas.drawCircle(radius + spacing * index, height / 2f, radius, paint)
        }
    }
}

class AssistantActivity : ComponentActivity() {
    private lateinit var input: EditText
    private lateinit var status: TextView
    private lateinit var transcript: ScrollView
    private lateinit var transcriptContainer: FrameLayout
    private lateinit var moreEvents: Button
    private lateinit var eventList: EventListState

    class EventListState : ViewModel() {
        var reply: JSONObject? = null
        var expanded = false
        var scrollY = 0
    }
    private lateinit var mic: ImageButton
    private lateinit var mode: ImageButton
    private lateinit var meter: VoiceMeter
    private lateinit var panel: LinearLayout
    private lateinit var response: LinearLayout
    private lateinit var resultTitle: TextView
    private lateinit var resultMessage: TextView
    private lateinit var commandCard: LinearLayout
    private lateinit var subject: EditText
    private lateinit var whenField: TextView
    private lateinit var controls: FrameLayout
    private lateinit var confirm: TextView
    private var draft: JSONObject? = null
    private var shownStart: LocalDateTime? = null
    private var completedDraft = false
    private var recordingDraft = false
    private var draftText: String? = null
    private var typing = false
    private lateinit var loadingDots: LoadingDots
    private var busy = false
        set(value) {
            field = value
            loadingDots.visibility = if (value) View.VISIBLE else View.GONE
        }
    private var pendingText: String? = null
    private var requestId: String? = null
    private var recording: CommandRecording? = null
    private var transcriptionGeneration = 0
    private var transcribing = false
    private var recognizer: SpeechRecognizer? = null
    private var speech: TextToSpeech? = null
    private var playback: MediaPlayer? = null
    private var speechGeneration = 0
    private var speechReady = false
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) listen() else {
            edit(true)
            status.text = "Для диктовки разреши доступ к микрофону."
        }
    }

    private fun rounded(color: Int, radius: Int, stroke: Boolean = false) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke) setStroke(dp(1), outline)
    }

    private fun label(size: Float, color: Int) = TextView(this).apply {
        textSize = size
        includeFontPadding = false
        setTextColor(color)
        typeface = resources.getFont(R.font.inter)
    }

    private fun button(icon: Int, description: String, accent: Boolean = false, action: () -> Unit) = ImageButton(this).apply {
        background = RippleDrawable(ColorStateList.valueOf(0x38ffffff), rounded(if (accent) coral else surface, 24), null)
        setImageResource(icon)
        setColorFilter(if (accent) Color.rgb(11, 11, 10) else ink)
        contentDescription = description
        setOnClickListener { action() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        eventList = ViewModelProvider(this)[EventListState::class.java]
        panel = object : LinearLayout(this) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                val height = if (eventList.expanded) {
                    val limit = (availableScreenHeight() * .8f).roundToInt()
                    val available = if (MeasureSpec.getMode(heightSpec) == MeasureSpec.UNSPECIFIED) limit
                        else min(limit, MeasureSpec.getSize(heightSpec))
                    MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST)
                } else heightSpec
                super.onMeasure(widthSpec, height)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(15), dp(18), dp(16))
            background = rounded(panelColor, 22, true)
            isFocusableInTouchMode = true
            layoutTransition = LayoutTransition().apply {
                enableTransitionType(LayoutTransition.CHANGING)
                setDuration(320)
                for (type in listOf(LayoutTransition.CHANGING, LayoutTransition.CHANGE_APPEARING,
                    LayoutTransition.CHANGE_DISAPPEARING, LayoutTransition.APPEARING, LayoutTransition.DISAPPEARING)) {
                    setInterpolator(type, motion)
                }
            }
        }
        val header = FrameLayout(this)
        var dragStart = 0f
        header.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    panel.animate().cancel()
                    dragStart = event.rawY
                }
                MotionEvent.ACTION_MOVE -> panel.translationY = ((event.rawY - dragStart) * .58f).coerceAtLeast(0f)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (event.actionMasked == MotionEvent.ACTION_UP && panel.translationY > dp(42)) finish()
                    else {
                        panel.animate().translationY(0f).setDuration(340).setInterpolator(motion).start()
                        if (event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
                    }
                }
            }
            true
        }
        val brand = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(this@AssistantActivity).apply {
                setImageResource(R.drawable.assistant_logo)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(9) })
            addView(label(15f, ink).apply {
                text = "CDMM"
                setTypeface(typeface, Typeface.BOLD)
            })
        }
        header.addView(brand, FrameLayout.LayoutParams(WRAP_CONTENT, MATCH_PARENT, Gravity.START))
        panel.addView(header, MATCH_PARENT, dp(27))
        panel.addView(View(this).apply { setBackgroundColor(outline) },
            LinearLayout.LayoutParams(MATCH_PARENT, dp(1)).apply { topMargin = dp(9) })
        status = label(13f, muted).apply {
            text = savedInstanceState?.getCharSequence("status") ?: "Чем помочь?"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        transcript = ScrollView(this).apply {
            addView(status)
            isVerticalScrollBarEnabled = false
        }
        transcriptContainer = object : FrameLayout(this) {
            override fun onMeasure(w: Int, h: Int) {
                super.onMeasure(w, if (eventList.expanded) h
                    else MeasureSpec.makeMeasureSpec(dp(160), MeasureSpec.AT_MOST))
            }
        }.apply { addView(transcript, MATCH_PARENT, WRAP_CONTENT) }
        panel.addView(transcriptContainer, row(top = 15))
        loadingDots = LoadingDots(this).apply { visibility = View.GONE }
        panel.addView(loadingDots, row(top = 4, height = 16))
        moreEvents = Button(this).apply {
            visibility = View.GONE
            background = RippleDrawable(ColorStateList.valueOf(0x38ffffff), null, rounded(surface, 8))
            setTextColor(coral)
            textSize = 13f
            isAllCaps = false
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(8), 0, dp(8), 0)
            setOnClickListener {
                eventList.expanded = !eventList.expanded
                eventList.scrollY = 0
                renderEventList()
            }
        }
        panel.addView(moreEvents, row())
        input = EditText(this).apply {
            typeface = resources.getFont(R.font.inter)
            setTextColor(ink)
            setHintTextColor(muted)
            textSize = 14f
            background = rounded(panelColor, 7, true)
            setPadding(dp(8), 0, dp(8), 0)
            setSingleLine(true)
            hint = "Напиши команду"
            imeOptions = EditorInfo.IME_ACTION_SEND
            setText(savedInstanceState?.getString("input"))
            setOnEditorActionListener { _, id, _ ->
                if (id == EditorInfo.IME_ACTION_SEND) { send(); true } else false
            }
            visibility = View.GONE
        }
        panel.addView(input, row(top = 8, height = 40))
        controls = FrameLayout(this)
        mic = button(R.drawable.panel_mic, "Говорить", true) {
            val active = recording
            if (active != null) active.stop() else if (recognizer != null) recognizer?.stopListening() else listen()
        }
        mode = button(R.drawable.panel_keyboard, "Ввести текст") { if (typing) send() else edit(true) }
        meter = VoiceMeter(this).apply { visibility = View.INVISIBLE }
        controls.addView(meter, FrameLayout.LayoutParams(dp(74), dp(40), Gravity.END or Gravity.CENTER_VERTICAL))
        controls.addView(mic, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.START or Gravity.CENTER_VERTICAL))
        controls.addView(mode, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.END or Gravity.CENTER_VERTICAL))
        panel.addView(controls, row(top = 12, height = 40))
        response = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(surface, 13)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            visibility = View.GONE
        }
        response.addView(label(15f, coral).apply { text = "✓" },
            LinearLayout.LayoutParams(dp(24), WRAP_CONTENT))
        resultTitle = label(13f, ink).apply { setTypeface(typeface, Typeface.BOLD); text = "Добавлено в календарь" }
        resultMessage = label(12f, muted)
        response.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(resultTitle)
            addView(resultMessage, row(top = 4))
        })
        panel.addView(response, row(top = 14))
        commandCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(surface, 13)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            visibility = View.GONE
        }
        commandCard.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(this@AssistantActivity).apply {
                setImageResource(R.drawable.assistant_calendar)
                setColorFilter(coral)
            }, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(10) })
            addView(label(14f, ink).apply { text = "Учебный блок"; setTypeface(typeface, Typeface.BOLD) })
        })
        val fields = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        subject = EditText(this).apply {
            typeface = resources.getFont(R.font.inter).let { Typeface.create(it, Typeface.BOLD) }
            textSize = 13f
            includeFontPadding = false
            setTextColor(ink)
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_DONE
            setSelectAllOnFocus(true)
            contentDescription = "Предмет"
        }
        whenField = label(13f, ink).apply {
            gravity = Gravity.CENTER_VERTICAL
            setTypeface(typeface, Typeface.BOLD)
            setOnClickListener { if (draft != null && !completedDraft && !busy) chooseDate() }
        }
        for ((title, field) in listOf("Предмет" to subject, "Когда" to whenField)) {
            fields.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(label(10f, coral).apply { text = title })
                addView(field, row(top = 4, height = 30))
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (field === subject) marginEnd = dp(8)
            })
        }
        commandCard.addView(fields, row(top = 12))
        panel.addView(commandCard, row(top = 12))
        confirm = label(13f, Color.rgb(18, 14, 12)).apply {
            text = "Добавить в календарь"
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            background = RippleDrawable(ColorStateList.valueOf(0x38ffffff), rounded(coral, 11), null)
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            setOnClickListener { commitDraft() }
        }
        panel.addView(confirm, row(top = 11, height = 40))
        setContentView(panel)
        window.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        window.attributes = window.attributes.apply { y = dp(10) }
        window.setLayout(min((resources.displayMetrics.widthPixels * .906f).roundToInt(), dp(460)), WRAP_CONTENT)
        window.setDimAmount(.58f)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        setFinishOnTouchOutside(true)
        pendingText = savedInstanceState?.getString("pendingText")
        requestId = savedInstanceState?.getString("requestId")
        speech = TextToSpeech(this) { result ->
            if (result == TextToSpeech.SUCCESS) speechReady = (speech?.setLanguage(Locale.forLanguageTag("ru-RU")) ?: -1) >= 0
        }
        draftText = savedInstanceState?.getString("draftText")
        val savedDraft = savedInstanceState?.getString("draft")
        if (savedInstanceState != null && savedDraft != null) {
            showDraft(JSONObject(savedDraft))
            subject.setText(savedInstanceState.getString("draftSubject").orEmpty())
            shownStart = savedInstanceState.getString("draftStart")?.let(LocalDateTime::parse) ?: shownStart
            updateWhenLabel()
            if (savedInstanceState.getBoolean("completedDraft")) showResult(savedInstanceState.getString("resultMessage").orEmpty())
        } else if (savedInstanceState?.getBoolean("typing") == true) edit(true)
        if (eventList.reply != null) renderEventList()
        if (savedInstanceState == null && intent.action == Intent.ACTION_ASSIST) panel.post { listen() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == Intent.ACTION_ASSIST) window.decorView.post { listen() }
    }

    private fun edit(enabled: Boolean) {
        if (enabled) { stopSpeech(); releaseRecognizer() }
        typing = enabled
        input.visibility = if (enabled) View.VISIBLE else View.GONE
        mode.setImageResource(if (enabled) R.drawable.panel_send else R.drawable.panel_keyboard)
        mode.contentDescription = if (enabled) "Отправить" else "Ввести текст"
        val keyboard = getSystemService(InputMethodManager::class.java)
        if (enabled) {
            input.requestFocus()
            input.post { keyboard.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT) }
        } else keyboard.hideSoftInputFromWindow(input.windowToken, 0)
    }

    private fun unlocked(): Boolean {
        if (!getSystemService(KeyguardManager::class.java).isDeviceLocked) return true
        status.text = "Разблокируй телефон перед выполнением команды"
        return false
    }

    private fun releaseRecognizer() {
        recording?.close()
        recording = null
        val current = recognizer
        recognizer = null
        current?.cancel()
        current?.destroy()
        mic.setImageResource(R.drawable.panel_mic)
        mic.contentDescription = "Говорить"
        meter.target = 0f
        mode.visibility = View.VISIBLE
        meter.visibility = View.INVISIBLE
        if (recordingDraft) {
            recordingDraft = false
            commandCard.visibility = View.GONE
        }
    }

    private fun listen() {
        if (busy || isFinishing || recording != null || recognizer != null || !unlocked()) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        val capture = if (android.os.Build.VERSION.SDK_INT >= 33) {
            runCatching { CommandRecording() }.getOrNull()
        } else null
        if (capture == null && !SpeechRecognizer.isRecognitionAvailable(this)) {
            edit(true)
            status.text = "Диктовка недоступна. Введи команду текстом."
            return
        }
        stopSpeech()
        edit(false)
        recording = capture
        val current = if (SpeechRecognizer.isRecognitionAvailable(this)) SpeechRecognizer.createSpeechRecognizer(this) else null
        var androidText: String? = null
        recognizer = current
        clearCard()
        mode.visibility = View.INVISIBLE
        meter.visibility = View.VISIBLE
        meter.target = .13f
        status.text = "Слушаю…"
        mic.setImageResource(R.drawable.panel_stop)
        mic.contentDescription = "Завершить диктовку"
        current?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) { if (recognizer === current) meter.target = (rmsdB + 2) / 12 }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { if (recognizer === current) meter.target = 0f }
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(results: Bundle?) {
                if (recognizer !== current) return
                results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let {
                    androidText = it
                    status.text = it
                    showRecordingCard(it)
                }
            }
            override fun onResults(results: Bundle?) {
                if (recognizer !== current) return
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (capture != null) { androidText = text ?: androidText; return }
                releaseRecognizer()
                if (text.isNullOrBlank()) { status.text = "Не расслышал. Повтори команду."; return }
                input.setText(text)
                send()
            }
            override fun onError(error: Int) {
                if (recognizer !== current) return
                if (capture != null) return
                releaseRecognizer()
                status.text = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Не расслышал. Повтори команду."
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Проверь соединение и повтори команду."
                    else -> "Диктовка прервалась. Повтори или введи текст."
                }
            }
        })
        current?.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            if (capture == null) {
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, CommandRecording.END_SILENCE_MS)
            }
            if (capture != null && android.os.Build.VERSION.SDK_INT >= 33) {
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, capture.audioSource)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, CommandRecording.ENCODING)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, CommandRecording.RATE)
            }
        })
        capture?.start(
            level = { value -> runOnUiThread { if (recording === capture) meter.target = value } },
            finished = { pcm -> runOnUiThread {
                if (recording === capture && !isFinishing) {
                    releaseRecognizer()
                    transcribe(pcm, androidText)
                }
            } },
        )
    }

    private fun transcribe(pcm: ByteArray, androidText: String?) {
        if (pcm.isEmpty() && androidText.isNullOrBlank()) {
            status.text = "Не расслышал. Повтори команду."
            return
        }
        busy = true
        mic.isEnabled = false
        mode.isEnabled = false
        transcribing = true
        val generation = ++transcriptionGeneration
        Thread {
            val text = if (pcm.isEmpty()) null else runCatching { Api(Store(this)).transcribe(pcm) }.getOrNull()
            runOnUiThread {
                if (generation != transcriptionGeneration || isFinishing || isDestroyed) return@runOnUiThread
                transcribing = false
                busy = false
                mic.isEnabled = true
                mode.isEnabled = true
                if (!text.isNullOrBlank()) {
                    input.setText(text)
                    send()
                } else if (!androidText.isNullOrBlank()) {
                    status.text = "Проверь распознанный текст"
                    input.setText(androidText)
                    edit(true)
                } else {
                    status.text = "Не удалось распознать запись. Повтори или введи команду."
                }
            }
        }.start()
    }

    private fun send() {
        if (busy || !unlocked()) return
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        stopSpeech()
        edit(false)
        val id = requestId?.takeIf { pendingText == text } ?: UUID.randomUUID().toString()
        requestId = id
        pendingText = text
        busy = true
        mode.isEnabled = false
        mic.isEnabled = false
        clearEventList()
        status.text = text
        Thread {
            val api = Api(Store(this))
            val result = runCatching {
                val preview = api.assistantPreview(text)
                if (preview.optString("action") == "create_event") preview
                else JSONObject(api.assistant(text, id)).also { Cdmm.refreshSoon(applicationContext) }
            }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                busy = false
                mode.isEnabled = true
                mic.isEnabled = true
                result.onSuccess { reply ->
                    val args = reply.optJSONObject("args")
                    if (args != null && reply.optString("action") == "create_event") {
                        draftText = text
                        showDraft(args)
                        return@onSuccess
                    }
                    val message = reply.getString("message")
                    requestId = null
                    pendingText = null
                    input.text.clear()
                    showReply(reply, message)
                    status.alpha = 0.4f
                    status.animate().alpha(1f).setDuration(300).setInterpolator(motion).start()
                    val route = reply.optString("clientRoute")
                    if (route.isNotEmpty()) {
                        startActivity(Intent(this, MainActivity::class.java).putExtra("cdmmAssistantRoute", route))
                        finish()
                    } else if (hasWindowFocus()) speak(id, message)
                }.onFailure { error ->
                    status.text = when (error) {
                        is UnauthorizedException -> "Войди в CDMM на телефоне."
                        is ApiException -> error.message
                        else -> "Не удалось связаться с CDMM. Повтори команду."
                    }
                }
            }
        }.start()
    }

    private fun row(top: Int = 0, height: Int? = null) =
        LinearLayout.LayoutParams(MATCH_PARENT, height?.let { dp(it) } ?: WRAP_CONTENT).apply {
            topMargin = dp(top)
        }

    private fun clearCard() {
        clearEventList()
        draft = null
        draftText = null
        shownStart = null
        completedDraft = false
        recordingDraft = false
        commandCard.visibility = View.GONE
        response.visibility = View.GONE
        confirm.visibility = View.GONE
        controls.visibility = View.VISIBLE
        status.visibility = View.VISIBLE
    }

    private fun setFieldStyle(editable: Boolean) {
        subject.isEnabled = editable
        subject.isFocusable = editable
        subject.isFocusableInTouchMode = editable
        whenField.isEnabled = editable
        subject.background = if (editable) rounded(panelColor, 6, true) else null
        whenField.background = if (editable) rounded(panelColor, 6, true) else null
        val pad = if (editable) dp(6) else 0
        subject.setPadding(pad, 0, pad, 0)
        whenField.setPadding(pad, 0, pad, 0)
        subject.setTextColor(ink)
        whenField.setTextColor(ink)
        for (field in listOf(subject, whenField)) {
            field.layoutParams = field.layoutParams.apply { height = dp(if (editable) 30 else 17) }
        }
    }

    private fun showRecordingCard(text: String) {
        val match = planPhrase.find(text) ?: return
        val title = match.groupValues[1].trim().replace(Regex("ику$", RegexOption.IGNORE_CASE), "ика")
        recordingDraft = true
        setFieldStyle(false)
        subject.setText(title.replaceFirstChar { it.titlecase() })
        whenField.text = match.groupValues[2].replaceFirstChar { it.titlecase() }
        commandCard.visibility = View.VISIBLE
    }

    private fun showDraft(args: JSONObject) {
        draft = args
        shownStart = runCatching { LocalDateTime.parse(args.getString("start")) }.getOrNull()
        completedDraft = false
        controls.visibility = View.GONE
        response.visibility = View.GONE
        status.visibility = View.VISIBLE
        setFieldStyle(true)
        val title = args.optString("subject").ifBlank { args.optString("title") }
        subject.setText(title.replaceFirstChar { it.titlecase() })
        updateWhenLabel()
        commandCard.visibility = View.VISIBLE
        confirm.visibility = View.VISIBLE
        confirm.isEnabled = shownStart != null
        if (shownStart == null) status.text = "Не удалось определить дату события. Повтори команду."
    }

    private fun dateLabel(date: LocalDate): String = when (date) {
        LocalDate.now() -> "Сегодня"
        LocalDate.now().plusDays(1) -> "Завтра"
        else -> dayFormat.format(date)
    }

    private fun updateWhenLabel() {
        val start = shownStart ?: return
        val day = dateLabel(start.toLocalDate())
        whenField.text = if (start.hour != 9 || start.minute != 0)
            "$day, ${clockFormat.format(start)}" else day
        whenField.contentDescription = "$day, ${clockFormat.format(start)}. Изменить дату и время"
    }

    private fun chooseDate() {
        val start = shownStart ?: return
        DatePickerDialog(this, { _, year, month, day ->
            val date = LocalDate.of(year, month + 1, day)
            TimePickerDialog(this, { _, hour, minute ->
                shownStart = date.atTime(hour, minute)
                updateWhenLabel()
            }, start.hour, start.minute, true).show()
        }, start.year, start.monthValue - 1, start.dayOfMonth).show()
    }

    private fun commitDraft() {
        if (busy || !unlocked()) return
        val previous = draft ?: return
        val start = shownStart ?: return
        val title = subject.text.toString().trim()
        val text = draftText ?: return
        if (title.isEmpty()) { subject.error = "Укажи предмет"; return }
        val args = JSONObject(previous.toString())
        val oldTitle = previous.optString("subject").ifBlank { previous.optString("title") }
        if (!title.equals(oldTitle, ignoreCase = true)) {
            args.put("title", title)
            args.remove("subject")
        }
        if (args.has("end")) {
            val original = LocalDateTime.parse(previous.getString("start"))
            val end = LocalDateTime.parse(previous.getString("end"))
            args.put("end", minuteFormat.format(start.plus(java.time.Duration.between(original, end))))
        }
        args.put("start", minuteFormat.format(start))
        val id = requestId ?: UUID.randomUUID().toString().also { requestId = it }
        busy = true
        confirm.isEnabled = false
        setFieldStyle(false)
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(subject.windowToken, 0)
        Thread {
            val result = runCatching {
                JSONObject(Api(Store(this)).assistant(text, id, args)).also { Cdmm.refreshSoon(applicationContext) }
            }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                busy = false
                result.onSuccess { reply ->
                    requestId = null
                    pendingText = null
                    input.text.clear()
                    if (reply.optBoolean("eventAdded")) {
                        showResult(reply.optString("message"))
                    } else {
                        status.text = formatReply(reply, reply.optString("message"))
                        confirm.isEnabled = true
                        setFieldStyle(true)
                    }
                }.onFailure { error ->
                    confirm.isEnabled = true
                    setFieldStyle(true)
                    status.text = if (error is ApiException) error.message else "Не удалось добавить. Попробуй ещё раз."
                }
            }
        }.start()
    }

    private fun showResult(message: String) {
        completedDraft = true
        status.visibility = View.GONE
        response.visibility = View.VISIBLE
        confirm.visibility = View.GONE
        setFieldStyle(false)
        updateWhenLabel()
        val start = shownStart
        resultMessage.text = if (start == null) message else
            "${subject.text} · ${dateLabel(start.toLocalDate()).lowercase()} в ${clockFormat.format(start)}."
    }

    private fun availableScreenHeight(): Int {
        if (Build.VERSION.SDK_INT < 30) return resources.displayMetrics.heightPixels
        val metrics = windowManager.currentWindowMetrics
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
        )
        return metrics.bounds.height() - insets.top - insets.bottom
    }

    private fun updateEventListLayout() {
        val expanded = eventList.expanded
        val offset = if (expanded) (availableScreenHeight() * .1f).roundToInt() else dp(10)
        window.attributes = window.attributes.apply { y = offset }
        transcriptContainer.layoutParams = row(top = 15).apply { weight = if (expanded) 1f else 0f }
        transcript.isVerticalScrollBarEnabled = expanded
        panel.requestLayout()
    }

    private fun clearEventList() {
        if (eventList.reply == null) return
        eventList.reply = null
        eventList.expanded = false
        eventList.scrollY = 0
        moreEvents.visibility = View.GONE
        updateEventListLayout()
        transcript.scrollTo(0, 0)
    }

    private fun showReply(reply: JSONObject, message: String) {
        clearEventList()
        val list = reply.optJSONObject("list")
        if (list != null && hiddenEventCount(list) > 0) {
            eventList.reply = reply
            renderEventList()
        } else {
            status.text = formatReply(reply, message)
            transcript.scrollTo(0, 0)
        }
    }

    private fun hiddenEventCount(list: JSONObject): Int {
        val extra = list.optJSONArray("extraItems") ?: return 0
        return (list.optJSONArray("items")?.length() ?: 0) + extra.length() - EVENT_PREVIEW_SIZE
    }

    private fun renderEventList() {
        val reply = eventList.reply ?: return
        status.text = formatReply(reply, reply.optString("message"), eventList.expanded)
        val count = hiddenEventCount(reply.getJSONObject("list"))
        moreEvents.text = if (eventList.expanded) "Свернуть" else "Ещё: $count"
        moreEvents.visibility = View.VISIBLE
        updateEventListLayout()
        transcript.post { transcript.scrollTo(0, eventList.scrollY) }
    }

    private fun formatReply(reply: JSONObject, message: String, expanded: Boolean = false): CharSequence {
        val list = reply.optJSONObject("list") ?: return message
        val items = list.optJSONArray("items") ?: return message
        if (items.length() == 0) return message
        val result = SpannableStringBuilder(list.getString("title"))
        result.setSpan(StyleSpan(Typeface.BOLD), 0, result.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val extra = list.optJSONArray("extraItems")
        val extraCount = extra?.length() ?: 0
        val visibleCount = when {
            extra == null -> items.length()
            expanded -> items.length() + extraCount
            else -> min(EVENT_PREVIEW_SIZE, items.length())
        }
        for (i in 0 until visibleCount) {
            val row = if (i < items.length()) items.getJSONObject(i)
                else extra!!.getJSONObject(i - items.length())
            val color = runCatching { Color.parseColor(row.optString("color")) }.getOrDefault(muted)
            result.append("\n")
            val start = result.length
            result.append(row.getString("text"))
            result.setSpan(BulletSpan(dp(8), color, dp(5)), start, result.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (extra == null && list.optInt("remaining") > 0) result.append("\nЕщё: ").append(list.getInt("remaining").toString())
        return result
    }

    private fun stopSpeech() {
        speechGeneration++
        playback?.release()
        playback = null
        speech?.stop()
    }

    private fun speak(id: String, message: String) {
        stopSpeech()
        val generation = speechGeneration
        Thread {
            val result = runCatching {
                val audio = Api(Store(this)).assistantSpeech(id)
                val file = File.createTempFile("speech-", ".mp3", cacheDir)
                try {
                    file.writeBytes(audio)
                    val player = MediaPlayer()
                    try {
                        FileInputStream(file).use { player.setDataSource(it.fd) }
                        player.prepare()
                        player
                    } catch (error: Exception) {
                        player.release()
                        throw error
                    }
                } finally { file.delete() }
            }
            runOnUiThread {
                if (generation != speechGeneration || isFinishing || isDestroyed || !hasWindowFocus()) {
                    result.getOrNull()?.release()
                    return@runOnUiThread
                }
                result.onSuccess { player ->
                    playback = player
                    player.setOnCompletionListener { if (playback === it) stopSpeech() }
                    player.start()
                }.onFailure {
                    if (speechReady) speech?.speak(message, TextToSpeech.QUEUE_FLUSH, null, id)
                }
            }
        }.start()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("input", input.text.toString())
        eventList.scrollY = transcript.scrollY
        outState.putCharSequence("status", eventList.reply?.let { formatReply(it, "") } ?: status.text)
        outState.putBoolean("typing", typing || busy)
        outState.putString("pendingText", pendingText)
        outState.putString("requestId", requestId)
        outState.putString("draft", draft?.toString())
        outState.putString("draftText", draftText)
        outState.putString("draftSubject", subject.text.toString())
        outState.putString("draftStart", shownStart?.toString())
        outState.putBoolean("completedDraft", completedDraft)
        outState.putString("resultMessage", resultMessage.text.toString())
    }

    override fun onStop() {
        super.onStop()
        if (transcribing) {
            transcribing = false
            transcriptionGeneration++
            busy = false
            mic.isEnabled = true
            mode.isEnabled = true
            status.text = "Диктовка остановлена"
        }
        if (recognizer != null || recording != null) {
            releaseRecognizer()
            status.text = "Диктовка остановлена"
        }
        stopSpeech()
    }

    override fun onDestroy() {
        speech?.shutdown()
        super.onDestroy()
    }
}
