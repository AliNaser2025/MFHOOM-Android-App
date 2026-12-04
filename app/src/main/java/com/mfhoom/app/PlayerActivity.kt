package com.mfhoom.app

import android.content.ComponentName
import android.net.Uri
import android.os.Bundle
import android.os.CountDownTimer
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.PlayerView
import com.google.common.util.concurrent.ListenableFuture
import java.io.File
import java.util.Locale

class PlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_FILE_PATH = "extra_file_path"
        const val EXTRA_TITLE     = "extra_title"
    }

    private lateinit var playerView: PlayerView
    private lateinit var tvPlayerTitle: TextView
    private lateinit var tvSleepTimerStatus: TextView
    private lateinit var btnClosePlayer: Button
    private lateinit var btnBackgroundPlay: Button
    private lateinit var btnPrevTrack: Button
    private lateinit var btnSpeedToggle: Button
    private lateinit var btnSleepTimer: Button
    private lateinit var btnNextTrack: Button

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null

    private val speeds = floatArrayOf(0.5f, 1.0f, 1.25f, 1.5f, 2.0f)
    private var speedIndex = 1 // 1.0x

    private val sleepMinutesOptions = intArrayOf(0, 15, 30, 45, 60)
    private var sleepIndex = 0
    private var sleepCountDownTimer: CountDownTimer? = null

    private var initialFilePath: String = ""
    private var initialTitle: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)

        playerView         = findViewById(R.id.playerView)
        tvPlayerTitle      = findViewById(R.id.tvPlayerTitle)
        tvSleepTimerStatus = findViewById(R.id.tvSleepTimerStatus)
        btnClosePlayer     = findViewById(R.id.btnClosePlayer)
        btnBackgroundPlay  = findViewById(R.id.btnBackgroundPlay)
        btnPrevTrack       = findViewById(R.id.btnPrevTrack)
        btnSpeedToggle     = findViewById(R.id.btnSpeedToggle)
        btnSleepTimer      = findViewById(R.id.btnSleepTimer)
        btnNextTrack       = findViewById(R.id.btnNextTrack)

        initialFilePath = intent.getStringExtra(EXTRA_FILE_PATH) ?: ""
        initialTitle    = intent.getStringExtra(EXTRA_TITLE) ?: "مشغل مفهوم V2"

        if (initialFilePath.isNotBlank() && PlaylistManager.current()?.filePath != initialFilePath) {
            PlaylistManager.setSingle(initialTitle, initialFilePath)
        }
        tvPlayerTitle.text = PlaylistManager.current()?.title ?: initialTitle

        btnClosePlayer.setOnClickListener {
            mediaController?.pause()
            finish()
        }

        btnBackgroundPlay.setOnClickListener {
            Toast.makeText(this, "🎧 سيستمر التشغيل في الخلفية عبر إشعار المشغل", Toast.LENGTH_SHORT).show()
            moveTaskToBack(true)
        }

        btnSpeedToggle.setOnClickListener {
            speedIndex = (speedIndex + 1) % speeds.size
            val spd = speeds[speedIndex]
            btnSpeedToggle.text = "⚡ ${spd}x"
            mediaController?.setPlaybackSpeed(spd)
        }

        btnSleepTimer.setOnClickListener {
            cycleSleepTimer()
        }

        btnPrevTrack.setOnClickListener {
            val prev = PlaylistManager.previous()
            if (prev != null) {
                playEntry(prev)
            } else {
                mediaController?.seekTo(0)
            }
        }

        btnNextTrack.setOnClickListener {
            val next = PlaylistManager.next()
            if (next != null) {
                playEntry(next)
            } else {
                Toast.makeText(this, "لا يوجد ملف تالٍ في القائمة", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val sessionToken = SessionToken(this, ComponentName(this, MediaPlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, sessionToken).buildAsync()
        controllerFuture?.addListener({
            try {
                val controller = controllerFuture?.get() ?: return@addListener
                mediaController = controller
                playerView.player = controller

                controller.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED) {
                            val next = PlaylistManager.next()
                            if (next != null) {
                                playEntry(next)
                            }
                        }
                    }
                })

                val entry = PlaylistManager.current()
                if (entry != null && controller.currentMediaItem == null) {
                    playEntry(entry)
                } else if (initialFilePath.isNotBlank() && controller.currentMediaItem?.localConfiguration?.uri?.path != initialFilePath) {
                    playEntry(PlaylistEntry(initialTitle, initialFilePath))
                }
            } catch (e: Exception) {
                Toast.makeText(this, "تعذر تشغيل المشغل: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun playEntry(entry: PlaylistEntry) {
        val controller = mediaController ?: return
        val uri: Uri = if (entry.filePath.startsWith("content://")) {
            Uri.parse(entry.filePath)
        } else {
            val file = File(entry.filePath)
            if (!file.exists()) {
                Toast.makeText(this, "الملف غير موجود: ${entry.filePath}", Toast.LENGTH_SHORT).show()
                return
            }
            Uri.fromFile(file)
        }
        tvPlayerTitle.text = entry.title
        val mediaItem = MediaItem.Builder()
            .setUri(uri)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(entry.title).build())
            .build()

        controller.setMediaItem(mediaItem)
        controller.setPlaybackSpeed(speeds[speedIndex])
        controller.prepare()
        controller.play()
    }

    private fun cycleSleepTimer() {
        sleepCountDownTimer?.cancel()
        sleepIndex = (sleepIndex + 1) % sleepMinutesOptions.size
        val mins = sleepMinutesOptions[sleepIndex]
        if (mins == 0) {
            tvSleepTimerStatus.text = "⏱️ مؤقت النوم: متوقف"
            btnSleepTimer.text = "⏱️ مؤقت"
            return
        }

        btnSleepTimer.text = "⏱️ ${mins}د"
        val millis = mins * 60_000L
        sleepCountDownTimer = object : CountDownTimer(millis, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                val totalSec = millisUntilFinished / 1000
                val m = totalSec / 60
                val s = totalSec % 60
                tvSleepTimerStatus.text = String.format(Locale.US, "⏱️ الإيقاف التلقائي بعد: %02d:%02d", m, s)
            }

            override fun onFinish() {
                tvSleepTimerStatus.text = "⏱️ انتهى المؤقت — تم إيقاف التشغيل"
                btnSleepTimer.text = "⏱️ مؤقت"
                sleepIndex = 0
                mediaController?.pause()
            }
        }.start()
    }

    override fun onStop() {
        playerView.player = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        mediaController = null
        super.onStop()
    }

    override fun onDestroy() {
        sleepCountDownTimer?.cancel()
        super.onDestroy()
    }
}
