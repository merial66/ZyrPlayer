package ru.zyr.player

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.View
import android.view.WindowManager

class MainActivity : Activity(), PlayerView.Listener, StereoPlayer.Sink {

    private class Track(val path: String, val title: String, val artist: String?)

    private val tracks = ArrayList<Track>()
    private var index = 0
    private var player: StereoPlayer? = null
    private lateinit var view: PlayerView
    private val handler = Handler(Looper.getMainLooper())
    private var volumePct = 100
    private var started = false

    private val ticker = object : Runnable {
        override fun run() {
            val p = player
            if (p != null) {
                view.posMs = p.positionMs
                view.playing = p.playing
            }
            handler.postDelayed(this, 200)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        volumeControlStream = AudioManager.STREAM_MUSIC
        view = PlayerView(this)
        view.listener = this
        setContentView(view)
        hideSystemUi()

        val perm = Manifest.permission.READ_EXTERNAL_STORAGE
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(perm), 1)
        else start()
        handler.post(ticker)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        start()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }

    private fun start() {
        if (started) return
        started = true
        loadTracks()
        view.trackCount = tracks.size
        if (tracks.isEmpty()) view.title = "НЕТ МУЗЫКИ ИЛИ НЕТ ДОСТУПА К ФАЙЛАМ" else select(0, false)
    }

    @Suppress("DEPRECATION")
    private fun loadTracks() {
        try {
            val cols = arrayOf(
                MediaStore.Audio.Media.DATA,
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST
            )
            contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cols,
                MediaStore.Audio.Media.IS_MUSIC + " != 0", null,
                MediaStore.Audio.Media.DATA + " ASC"
            )?.use { cur ->
                while (cur.moveToNext()) {
                    val artist = cur.getString(2)
                    tracks.add(Track(cur.getString(0), cur.getString(1) ?: "?",
                        if (artist == null || artist == "<unknown>") null else artist))
                }
            }
        } catch (e: Exception) { /* нет доступа */ }
    }

    private fun select(i: Int, autoplay: Boolean) {
        if (tracks.isEmpty()) return
        index = (i + tracks.size) % tracks.size
        releasePlayer()
        view.clearLevels()
        val t = tracks[index]
        view.trackNo = index + 1
        view.title = if (t.artist != null) t.artist + " - " + t.title else t.title
        view.posMs = 0
        val sp = StereoPlayer(t.path, this)
        if (sp.prepare()) {
            sp.volume = volumePct / 100f
            player = sp
            view.durMs = sp.durationMs
            if (autoplay) sp.start()
            view.playing = autoplay
        } else {
            view.durMs = 0
            view.playing = false
            view.title = "ОШИБКА ФАЙЛА: " + t.title
        }
    }

    // ---- StereoPlayer.Sink (вызывается из потока декодера) ----
    override fun onAnalysis(bandsL: FloatArray, bandsR: FloatArray, levelL: Float, levelR: Float) {
        view.feedSpectrum(bandsL, bandsR)
        view.feedLevels(levelL, levelR)
    }

    override fun onEnded(player: StereoPlayer) {
        handler.post { if (this.player === player) select(index + 1, true) }
    }

    // ---- управление ----
    override fun onPrev() { select(index - 1, player?.playing == true) }
    override fun onNext() { select(index + 1, player?.playing == true) }

    override fun onPlayPause() {
        val p = player ?: return
        if (p.playing) {
            p.pause(); view.playing = false; view.clearLevels()
        } else {
            p.start(); view.playing = true
        }
    }

    override fun onVolume(delta: Int) {
        volumePct = (volumePct + delta).coerceIn(0, 100)
        view.volumePct = volumePct
        player?.volume = volumePct / 100f
    }

    override fun onSeek(fraction: Float) {
        val p = player ?: return
        p.seekTo((fraction.coerceIn(0f, 1f) * p.durationMs).toInt())
    }

    private fun releasePlayer() {
        val p = player
        player = null
        p?.release()
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        releasePlayer()
        super.onDestroy()
    }
}
