package com.cairotv.player

import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.FileProvider
import android.provider.Settings
import androidx.activity.OnBackPressedCallback
import android.text.InputType
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.util.Xml
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory

import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.ImageLoader
import coil.load
import coil.memory.MemoryCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.channel.ChannelInfo
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabInfo
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem

import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.util.VLCVideoLayout
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*
import java.util.zip.GZIPInputStream

data class StreamLink(val url: String, val format: String, val userAgent: String = "", val drmKey: String = "")
data class EpgEntry(val start: Long, val stop: Long, val title: String)
data class Channel(
    val name: String,
    var category: String,
    var logo: String,
    var epgId: String,
    var mediaType: String = "LIVE",
    val streams: MutableList<StreamLink> = mutableListOf()
)

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

    private lateinit var guideOverlay: LinearLayout
    private lateinit var bottomOsd: LinearLayout
    private lateinit var vodControlsRow: LinearLayout
    private lateinit var rvCategories: RecyclerView
    private lateinit var rvChannels: RecyclerView
    private lateinit var etSearch: EditText
    private lateinit var exoPlayerView: PlayerView
    private lateinit var vlcVideoLayout: VLCVideoLayout

    private lateinit var tvGuideTitle: TextView
    private lateinit var tvGuideEpgDetail: TextView
    private lateinit var tvOsdChannel: TextView
    private lateinit var tvOsdServer: TextView
    private lateinit var tvOsdNow: TextView
    private lateinit var tvOsdNext: TextView
    private lateinit var tvVodTime: TextView
    private lateinit var pbOsd: ProgressBar
    private lateinit var seekVod: SeekBar
    private lateinit var btnPlayPause: Button

    private var exoPlayer: ExoPlayer? = null
    private var libVLC: LibVLC? = null
    private var vlcPlayer: org.videolan.libvlc.MediaPlayer? = null

    private val masterChannels = linkedMapOf<String, Channel>()
    private val epgMap = mutableMapOf<String, MutableList<EpgEntry>>()
    private var visibleChannels: List<Channel> = emptyList()
    private var currentChannelIndex = -1
    private var currentStreamIndex = 0
    private var engineMode = 0
    private var currentMediaType = "LIVE"
    private var selectedCategory = "All"

    private val uiHandler = Handler(Looper.getMainLooper())
    private var watchdogRunnable: Runnable? = null
    private var hideOsdRunnable: Runnable? = null
    private lateinit var lowRamImageLoader: ImageLoader

    private val pickLocalM3u = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importFromUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        lowRamImageLoader = ImageLoader.Builder(this)
            .memoryCache { MemoryCache.Builder(this).maxSizePercent(0.10).build() }
            .crossfade(false).build()

        guideOverlay = findViewById(R.id.guideOverlay)
        bottomOsd = findViewById(R.id.bottomOsd)
        vodControlsRow = findViewById(R.id.vodControlsRow)
        rvCategories = findViewById(R.id.rvCategories)
        rvChannels = findViewById(R.id.rvChannels)
        etSearch = findViewById(R.id.etSearch)
        exoPlayerView = findViewById(R.id.exoPlayerView)
        vlcVideoLayout = findViewById(R.id.vlcVideoLayout)
        tvGuideTitle = findViewById(R.id.tvGuideTitle)
        tvGuideEpgDetail = findViewById(R.id.tvGuideEpgDetail)
        tvOsdChannel = findViewById(R.id.tvOsdChannel)
        tvOsdServer = findViewById(R.id.tvOsdServer)
        tvOsdNow = findViewById(R.id.tvOsdNow)
        tvOsdNext = findViewById(R.id.tvOsdNext)
        tvVodTime = findViewById(R.id.tvVodTime)
        pbOsd = findViewById(R.id.pbOsd)
        seekVod = findViewById(R.id.seekVod)
        btnPlayPause = findViewById(R.id.btnPlayPause)

        exoPlayerView.useController = false
        rvCategories.layoutManager = LinearLayoutManager(this)
        rvChannels.layoutManager = LinearLayoutManager(this)

        val tapToShowGuide = View.OnClickListener {
            if (guideOverlay.visibility != View.VISIBLE) {
                guideOverlay.visibility = View.VISIBLE
                bottomOsd.visibility = View.GONE
            }
        }
        exoPlayerView.setOnClickListener(tapToShowGuide)
        vlcVideoLayout.setOnClickListener(tapToShowGuide)

        findViewById<Button>(R.id.tabLive).setOnClickListener { switchTab("LIVE") }
        findViewById<Button>(R.id.tabMovies).setOnClickListener { switchTab("MOVIE") }
        findViewById<Button>(R.id.tabSeries).setOnClickListener { switchTab("SERIES") }
        findViewById<Button>(R.id.btnSettings).setOnClickListener { showSettingsMenu() }
        btnPlayPause.setOnClickListener { togglePlayPause() }
        seekVod.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) seekToPercent(progress)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                applyFilter(selectedCategory, etSearch.text.toString()); true
            } else false
        }
        findViewById<View>(R.id.welcomeOverlay)?.let { welcome ->
            welcome.setOnClickListener { welcome.visibility = View.GONE; requestInitialTvFocus() }
            uiHandler.postDelayed({ welcome.visibility = View.GONE; requestInitialTvFocus() }, 2500L)
        }
        initEngines()
        loadSavedPlaylistsFromDisk()
        startVodProgressTicker()
    }


    private fun togglePlayPause() {
        val p = exoPlayer ?: return
        if (p.isPlaying) { p.pause(); btnPlayPause.text = "Play" } else { p.play(); btnPlayPause.text = "Pause" }
    }

    private fun seekToPercent(pct: Int) {
        val p = exoPlayer ?: return
        val dur = p.duration
        if (dur > 0L) p.seekTo((dur * pct) / 100L)
    }

    private fun startVodProgressTicker() {
        uiHandler.postDelayed(object : Runnable {
            override fun run() {
                val ch = visibleChannels.getOrNull(currentChannelIndex)
                if (ch != null && ch.mediaType != "LIVE" && bottomOsd.visibility == View.VISIBLE) {
                    val dur = exoPlayer?.duration?.coerceAtLeast(1L) ?: 1L
                    val pos = exoPlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L
                    seekVod.progress = ((pos * 100L) / dur).toInt().coerceIn(0, 100)
                    tvVodTime.text = "${formatDurationMs(pos)} / ${formatDurationMs(dur)}"
                }
                if (System.currentTimeMillis() / 1000L % 60L == 0L) {
                    try {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        val wv = findViewById<WebView>(R.id.youtubeWebView)
                        if (wv != null && wv.visibility == View.VISIBLE) {
                            wv.onResume()
                            wv.resumeTimers()
                            wv.evaluateJavascript("void(0);", null)
                        }
                    } catch (_: Throwable) {}
                }
                uiHandler.postDelayed(this, 1000L)
            }
        }, 1000L)
    }

    private fun switchTab(tab: String) {
        currentMediaType = tab
        selectedCategory = "All"
        refreshCategoriesAndList()
    }

    private fun enterPipMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                guideOverlay.visibility = View.GONE
                bottomOsd.visibility = View.GONE
                val params = PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()
                enterPictureInPictureMode(params)
            } catch (_: Exception) {}
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (currentChannelIndex >= 0) enterPipMode()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            guideOverlay.visibility = View.GONE
            bottomOsd.visibility = View.GONE
        } else {
            guideOverlay.visibility = View.VISIBLE
        }
    }


    private fun prefs() = getSharedPreferences("cairotv_prefs", Context.MODE_PRIVATE)


    private fun hasMasterPin(): Boolean = !(prefs().getString("master_pin", "") ?: "").isEmpty()

    private fun isCategoryLocked(category: String): Boolean {
        if (!hasMasterPin()) return false
        val lockedCats = prefs().getStringSet("locked_categories", emptySet()) ?: emptySet()
        if (lockedCats.contains(category)) return true
        val low = category.lowercase(Locale.ROOT)
        return listOf("adult", "xxx", "18+", "+18", "erotic", "porn").any { low.contains(it) }
    }

    private fun requirePin(title: String, onGranted: () -> Unit) {
        val savedPin = prefs().getString("master_pin", "") ?: ""
        if (savedPin.isEmpty()) {
            onGranted()
            return
        }
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "Enter PIN"
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("Unlock") { _, _ ->
                if (input.text.toString() == savedPin) {
                    onGranted()
                } else {
                    Toast.makeText(this, "Incorrect PIN", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSecurityMenu() {
        val p = prefs()
        val hasPin = !(p.getString("master_pin", "") ?: "").isEmpty()
        val lockLists = p.getBoolean("lock_playlists", false)
        val lockedCats = p.getStringSet("locked_categories", emptySet()) ?: emptySet()

        val items = arrayOf(
            if (hasPin) "Change / Remove Master PIN" else "Set Master PIN",
            "Protect Playlists & EPG URLs: ${if (lockLists) "ON" else "OFF"}",
            "Parental Locked Categories (${lockedCats.size} locked)"
        )
        AlertDialog.Builder(this)
            .setTitle("Security & Parental Controls")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        val input = EditText(this).apply {
                            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                            hint = "New 4-digit PIN (leave blank to clear)"
                        }
                        AlertDialog.Builder(this)
                            .setTitle("Set Master PIN")
                            .setView(input)
                            .setPositiveButton("Save") { _, _ ->
                                val newPin = input.text.toString().trim()
                                p.edit().putString("master_pin", newPin).apply()
                                Toast.makeText(this, if (newPin.isEmpty()) "PIN removed" else "Master PIN saved", Toast.LENGTH_SHORT).show()
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                    1 -> {
                        if (!hasPin) {
                            Toast.makeText(this, "Set a Master PIN first", Toast.LENGTH_SHORT).show()
                        } else {
                            p.edit().putBoolean("lock_playlists", !lockLists).apply()
                            showSecurityMenu()
                        }
                    }
                    2 -> {
                        if (!hasPin) {
                            Toast.makeText(this, "Set a Master PIN first", Toast.LENGTH_SHORT).show()
                            return@setItems
                        }
                        val allCats = masterChannels.values.map { it.category }.distinct().sorted().toTypedArray()
                        if (allCats.isEmpty()) {
                            Toast.makeText(this, "Import a playlist first to see categories", Toast.LENGTH_SHORT).show()
                            return@setItems
                        }
                        val checked = BooleanArray(allCats.size) { lockedCats.contains(allCats[it]) }
                        val updated = lockedCats.toMutableSet()
                        AlertDialog.Builder(this)
                            .setTitle("Select Categories to Lock")
                            .setMultiChoiceItems(allCats, checked) { _, idx, isChecked ->
                                if (isChecked) updated.add(allCats[idx]) else updated.remove(allCats[idx])
                            }
                            .setPositiveButton("Save") { _, _ ->
                                p.edit().putStringSet("locked_categories", updated).apply()
                                Toast.makeText(this, "${updated.size} categories locked", Toast.LENGTH_SHORT).show()
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                }
            }
            .setNegativeButton("Back", null)
            .show()
    }


    private fun checkForAppUpdates() {
        val currentVer = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "2.6" } catch (_: Exception) { "2.6" }
        val apiUrl = "https://github.com" + "/repos/VBCherie2425/cairotv-player/releases/latest"
        val apkUrl = "https://github.com" + "/VBCherie2425/cairotv-player" + "/releases/latest/download/CairoTV.apk"

        Toast.makeText(this, "Checking for updates (Current: v$currentVer)...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch(Dispatchers.IO) {
            var releaseName = "Latest Build"
            var publishedAt = ""
            try {
                val conn = URL(apiUrl).openConnection() as HttpURLConnection
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                conn.connectTimeout = 8000
                val json = JSONObject(conn.inputStream.bufferedReader().readText())
                releaseName = json.optString("name", "Latest Build")
                publishedAt = json.optString("published_at", "").take(10)
            } catch (_: Exception) {}

            withContext(Dispatchers.Main) {
                val msg = if (publishedAt.isNotEmpty()) {
                    "Installed: v$currentVer\nAvailable: $releaseName ($publishedAt)\n\nDownload and install the update now?"
                } else {
                    "Installed: v$currentVer\n\nDownload and install the latest CairoTV.apk now?"
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("CairoTV Software Update")
                    .setMessage(msg)
                    .setPositiveButton("Download & Install") { _, _ ->
                        downloadAndInstallApk(apkUrl)
                    }
                    .setNegativeButton("Later", null)
                    .show()
            }
        }
    }

    private fun downloadAndInstallApk(apkUrl: String) {
        Toast.makeText(this, "Downloading update in background...", Toast.LENGTH_LONG).show()
        tvGuideEpgDetail.text = "Downloading CairoTV update..."
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val outFile = File(cacheDir, "CairoTV-update.apk")
                if (outFile.exists()) outFile.delete()
                val conn = URL(apkUrl).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 15000
                conn.readTimeout = 30000
                conn.inputStream.use { input ->
                    outFile.outputStream().use { output -> input.copyTo(output) }
                }
                withContext(Dispatchers.Main) {
                    tvGuideEpgDetail.text = "Launching installer..."
                    val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", outFile)
                    val installIntent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(installIntent)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    tvGuideEpgDetail.text = "Direct download failed, opening browser..."
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(apkUrl)))
                }
            }
        }
    }

    private fun showSettingsMenu() {
        val p = prefs()
        val bootOn = p.getBoolean("auto_start_boot", false)
        val lastChOn = p.getBoolean("auto_last_channel", true)
        val autoUpdOn = p.getBoolean("auto_update_start", true)
        val showClock = p.getBoolean("show_local_clock", true)
        val showPad = p.getBoolean("show_number_pad", false)
        val ccOn = p.getBoolean("closed_captions", true)
        val cursorOn = p.getBoolean("cursor_mode", false)
        val engineLabel = when (engineMode) { 1 -> "ExoPlayer"; 2 -> "LibVLC"; else -> "Auto (Exo + VLC)" }
        val verName = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "2.6" } catch (_: Exception) { "2.6" }

        val menuEntries = listOf<Pair<String, () -> Unit>>(
            "Playlists & Sources (Live / Movies / Series / EPG)" to {
                if (hasMasterPin()) requirePin("Enter PIN to Access Playlist & EPG URLs") { showAddPlaylistDialog() }
                else showAddPlaylistDialog()
            },
            "Auto-Start App on Boot: ${if (bootOn) "ON" else "OFF"}" to {
                val nextBoot = !bootOn
                p.edit().putBoolean("auto_start_boot", nextBoot).apply()
                if (nextBoot && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
                    Toast.makeText(this, "Allow 'Display over other apps' so CairoTV can auto-start on boot", Toast.LENGTH_LONG).show()
                    try { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) } catch (_: Exception) {}
                } else {
                    Toast.makeText(this, "Auto-Start on Boot: ${if (nextBoot) "ON" else "OFF"}", Toast.LENGTH_SHORT).show()
                    showSettingsMenu()
                }
            },
            "Wake & Play Last Channel: ${if (lastChOn) "ON" else "OFF"}" to {
                p.edit().putBoolean("auto_last_channel", !lastChOn).apply()
                Toast.makeText(this, "Wake & Play Last Channel: ${if (!lastChOn) "ON" else "OFF"}", Toast.LENGTH_SHORT).show()
                showSettingsMenu()
            },
            "Auto-Update Playlist & EPG on Start: ${if (autoUpdOn) "ON" else "OFF"}" to {
                p.edit().putBoolean("auto_update_start", !autoUpdOn).apply()
                Toast.makeText(this, "Auto-Update on Start: ${if (!autoUpdOn) "ON" else "OFF"}", Toast.LENGTH_SHORT).show()
                showSettingsMenu()
            },
            "Show Local Time & Date: ${if (showClock) "ON" else "OFF"}" to {
                p.edit().putBoolean("show_local_clock", !showClock).apply()
                applyClockVisibility()
                Toast.makeText(this, "Show Local Time & Date: ${if (!showClock) "ON" else "OFF"}", Toast.LENGTH_SHORT).show()
                showSettingsMenu()
            },
            "Set Local Timezone" to {
                showTimezonePickerDialog()
            },
            "On-Screen 0-9 Channel Keypad: ${if (showPad) "ON" else "OFF"}" to {
                p.edit().putBoolean("show_number_pad", !showPad).apply()
                applyNumberKeypadVisibility()
                Toast.makeText(this, "On-Screen 0-9 Keypad: ${if (!showPad) "ON" else "OFF"}", Toast.LENGTH_SHORT).show()
                showSettingsMenu()
            },
            "Security & Parental Controls (PIN)" to {
                requirePin("Security & Parental Controls") { showSecurityMenu() }
            },
            "Player Engine: $engineLabel" to {
                engineMode = (engineMode + 1) % 3
                val nextName = when (engineMode) { 1 -> "ExoPlayer"; 2 -> "LibVLC"; else -> "Auto" }
                Toast.makeText(this, "Engine switched to: $nextName", Toast.LENGTH_SHORT).show()
                playCurrentStream()
            },
            "Switch Backup Server" to {
                tryNextStream("Manual switch")
            },
            "Closed Captions (CC): ${if (ccOn) "ON" else "OFF"}" to {
                toggleClosedCaptions()
                showSettingsMenu()
            },
            "Control Mode: ${if (cursorOn) "On-Screen Cursor Pad" else "TV Remote (D-Pad)"}" to {
                val nextCursor = !cursorOn
                p.edit().putBoolean("cursor_mode", nextCursor).apply()
                applyControlMode()
                Toast.makeText(this, "Control Mode: ${if (nextCursor) "On-Screen Cursor Pad" else "TV Remote (D-Pad)"}", Toast.LENGTH_SHORT).show()
                showSettingsMenu()
            },
            "Audio & Subtitle Tracks" to {
                showTrackPickerDialog()
            },
            "Picture-in-Picture (PiP)" to {
                enterPipMode()
            },
            "Fullscreen Watch Mode" to {
                guideOverlay.visibility = View.GONE
                showOsdBanner("Live")
            },
            "App Version: v$verName  •  Check for Updates" to {
                checkForAppUpdates()
            },
            "Clear All Cache" to {
                stopAllPlayback()
                masterChannels.clear()
                epgMap.clear()
                File(filesDir, "channels_cache.json").delete()
                lowRamImageLoader.memoryCache?.clear()
                refreshCategoriesAndList()
                Toast.makeText(this, "Cache cleared — reloading saved playlists...", Toast.LENGTH_SHORT).show()
                autoRefreshSavedSources()
            }
        )

        val labels = menuEntries.map { it.first }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("CairoTV Settings (v$verName)")
            .setItems(labels) { _, which ->
                menuEntries[which].second.invoke()
            }
            .setNegativeButton("Close", null)

            .show()
    }

    private fun showAddPlaylistDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_add_playlist, null)
        val etLive = view.findViewById<EditText>(R.id.etLiveUrl)
        val etMovies = view.findViewById<EditText>(R.id.etMoviesUrl)
        val etSeries = view.findViewById<EditText>(R.id.etSeriesUrl)
        val etEpg = view.findViewById<EditText>(R.id.etEpgUrl)
        val etHost = view.findViewById<EditText>(R.id.etXtreamHost)
        val etUser = view.findViewById<EditText>(R.id.etXtreamUser)
        val etPass = view.findViewById<EditText>(R.id.etXtreamPass)

        etLive.setText(prefs().getString("url_live", ""))
        etMovies.setText(prefs().getString("url_movies", ""))
        etSeries.setText(prefs().getString("url_series", ""))
        etEpg.setText(prefs().getString("url_epg", ""))

        val dialog = AlertDialog.Builder(this)
            .setView(view)
            .setPositiveButton("Import & Merge") { _, _ ->
                val liveUrl = etLive.text.toString().trim()
                val moviesUrl = etMovies.text.toString().trim()
                val seriesUrl = etSeries.text.toString().trim()
                val epgUrl = etEpg.text.toString().trim()
                val host = etHost.text.toString().trim().trimEnd('/')
                val user = etUser.text.toString().trim()
                val pass = etPass.text.toString().trim()

                prefs().edit()
                    .putString("url_live", liveUrl)
                    .putString("url_movies", moviesUrl)
                    .putString("url_series", seriesUrl)
                    .putString("url_epg", epgUrl)
                    .apply()

                if (host.isNotEmpty() && user.isNotEmpty()) {
                    val xLive = "$host/get.php?username=$user&password=$pass&type=m3u_plus&output=ts"
                    val xEpg = epgUrl.ifEmpty { "$host/xmltv.php?username=$user&password=$pass" }
                    prefs().edit().putString("url_live", xLive).putString("url_epg", xEpg).apply()
                    importTypedSources(listOf("LIVE" to xLive), xEpg)
                } else {
                    val list = mutableListOf<Pair<String, String>>()
                    if (liveUrl.isNotEmpty()) list.add("LIVE" to liveUrl)
                    if (moviesUrl.isNotEmpty()) list.add("MOVIE" to moviesUrl)
                    if (seriesUrl.isNotEmpty()) list.add("SERIES" to seriesUrl)
                    if (list.isNotEmpty() || epgUrl.isNotEmpty()) {
                        importTypedSources(list, epgUrl)
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .create()

        view.findViewById<Button>(R.id.btnPickLocalFile).setOnClickListener {
            dialog.dismiss(); pickLocalM3u.launch(arrayOf("*/*"))
        }
        view.findViewById<Button>(R.id.btnClearAll).setOnClickListener {
            masterChannels.clear(); epgMap.clear()
            prefs().edit().remove("url_live").remove("url_movies").remove("url_series").remove("url_epg").remove("saved_sources").apply()
            File(filesDir, "channels_cache.json").delete()
            refreshCategoriesAndList(); dialog.dismiss()
            Toast.makeText(this, "All playlists cleared", Toast.LENGTH_SHORT).show()
        }
        dialog.show()
    }

    private fun importTypedSources(sources: List<Pair<String, String>>, epgUrl: String) {
        tvGuideEpgDetail.text = "Importing playlists & EPG..."
        lifecycleScope.launch(Dispatchers.IO) {
            for ((mediaType, url) in sources) {
                try {
                    val lower = url.lowercase(Locale.ROOT)
                    if (lower.contains("youtube.com") || lower.contains("youtu.be") || lower.startsWith("rtmp") || lower.startsWith("rtsp") || lower.contains(".mpd") || lower.contains(".ts")) {
                        val name = Uri.parse(url).lastPathSegment ?: "Direct Stream"
                        addStreamToChannel(name, "Direct Streams", "", "", url, "", "", mediaType)
                    } else {
                        val conn = URL(url).openConnection() as HttpURLConnection
                        conn.setRequestProperty("User-Agent", "VLC/3.0.18 LibVLC/3.0.18")
                        conn.connectTimeout = 10000; conn.readTimeout = 15000
                        conn.inputStream.use { parseM3UStream(it, mediaType) }
                    }
                } catch (_: Exception) {}
            }
            saveChannelsToDisk()
            if (epgUrl.isNotEmpty()) {
                withContext(Dispatchers.Main) { tvGuideEpgDetail.text = "Loading XMLTV EPG guide..." }
                parseXmltvFromUrl(epgUrl)
            }
            withContext(Dispatchers.Main) {
                refreshCategoriesAndList()
                tvGuideEpgDetail.text = "Loaded ${masterChannels.size} items across Live, Movies & Series"
            }
        }
    }

    private fun detectFormat(u: String): String {
        val l = u.lowercase(Locale.ROOT)
        return when {
            l.contains("youtube.com") || l.contains("youtu.be") -> "youtube"
            l.startsWith("rtmp://") || l.startsWith("rtmps://") -> "rtmp"
            l.startsWith("rtsp://") || l.startsWith("rtsps://") -> "rtsp"
            l.startsWith("udp://") || l.startsWith("rtp://") || l.startsWith("mms://") -> "udp"
            l.contains(".mpd") || l.contains("/manifest") -> "dash"
            l.contains(".m3u8") || l.contains("format=m3u8") || l.contains("output=hls") -> "hls"
            l.contains(".ts") || l.contains("output=ts") || l.contains("extension=ts") -> "ts"
            l.contains(".mp4") || l.contains(".mkv") || l.contains(".webm") || l.contains(".avi") -> "vod"
            else -> "auto"
        }
    }

    private fun classifyMediaType(name: String, cat: String, url: String): String {
        val u = url.lowercase(Locale.ROOT)
        val n = name.lowercase(Locale.ROOT)
        val c = cat.lowercase(Locale.ROOT)
        if (u.contains("/series/") || c.contains("series") || Regex("""s\d{1,2}\s*e\d{1,2}""").containsMatchIn(n)) return "SERIES"
        if (u.contains("/movie/") || u.endsWith(".mp4") || u.endsWith(".mkv") || u.endsWith(".avi") || c.contains("movie") || c.contains("vod")) return "MOVIE"
        return "LIVE"
    }

    private fun importFromUrl(playlistUrl: String, epgUrl: String) {
        tvGuideEpgDetail.text = "Downloading & merging streams..."
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val lower = playlistUrl.lowercase(Locale.ROOT)
                if (lower.contains("youtube.com") || lower.contains("youtu.be") || lower.startsWith("rtmp") || lower.startsWith("rtsp") || lower.contains(".mpd") || lower.contains(".ts")) {
                    val name = Uri.parse(playlistUrl).lastPathSegment ?: "Direct Stream"
                    addStreamToChannel(name, "Direct Streams", "", "", playlistUrl, "", "")
                } else {
                    val conn = URL(playlistUrl).openConnection() as HttpURLConnection
                    conn.setRequestProperty("User-Agent", "VLC/3.0.18 LibVLC/3.0.18")
                    conn.connectTimeout = 10000; conn.readTimeout = 15000
                    conn.inputStream.use { parseM3UStream(it) }
                }
                saveSourceUrl(playlistUrl, epgUrl)
                saveChannelsToDisk()
                if (epgUrl.isNotEmpty()) {
                    withContext(Dispatchers.Main) { tvGuideEpgDetail.text = "Loading XMLTV EPG guide..." }
                    parseXmltvFromUrl(epgUrl)
                }
                withContext(Dispatchers.Main) {
                    refreshCategoriesAndList()
                    tvGuideEpgDetail.text = "Loaded ${masterChannels.size} channels/VODs"
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { tvGuideEpgDetail.text = "Import failed: ${e.message}" }
            }
        }
    }

    private fun importFromUri(uri: Uri) {
        tvGuideEpgDetail.text = "Reading local M3U file..."
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                contentResolver.openInputStream(uri)?.use { parseM3UStream(it) }
                saveChannelsToDisk()
                withContext(Dispatchers.Main) {
                    refreshCategoriesAndList()
                    tvGuideEpgDetail.text = "Loaded ${masterChannels.size} items from file"
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { tvGuideEpgDetail.text = "File error: ${e.message}" }
            }
        }
    }

    private fun parseM3UStream(input: InputStream, forcedType: String = "AUTO") {
        val reader = BufferedReader(InputStreamReader(input))
        var curName = ""
        var curLogo = ""
        var curCat = "General"
        var curEpg = ""
        var curUA = ""
        var curDRM = ""
        val reLogo = Regex("""tvg-logo="([^"]*)"""")
        val reGroup = Regex("""group-title="([^"]*)"""")
        val reId = Regex("""(?:tvg-id|channel-id)="([^"]*)"""")

        reader.forEachLine { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#EXTM3U")) return@forEachLine
            when {
                line.startsWith("#EXTINF:") -> {
                    curLogo = reLogo.find(line)?.groupValues?.get(1) ?: ""
                    curCat = reGroup.find(line)?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: "General"
                    curEpg = reId.find(line)?.groupValues?.get(1) ?: ""
                    val commaIdx = line.lastIndexOf(',')
                    curName = if (commaIdx != -1 && commaIdx < line.length - 1) line.substring(commaIdx + 1).trim() else ""
                }
                line.startsWith("#EXTVLCOPT:http-user-agent=") -> curUA = line.substringAfter("=")
                line.startsWith("#KODIPROP:inputstream.adaptive.license_key=") -> curDRM = line.substringAfter("=")
                !line.startsWith("#") -> {
                    val cleanUrl = line.split(Regex("\\s+"))[0].trim()
                    if (cleanUrl.contains("://")) {
                        val finalName = curName.ifBlank { "Channel ${masterChannels.size + 1}" }
                        addStreamToChannel(finalName, curCat, curLogo, curEpg, cleanUrl, curUA, curDRM, forcedType)
                        curUA = ""
                        curDRM = ""
                    }
                }
            }
        }
    }

    private fun inferMediaType(name: String, cat: String, url: String): String {
        val c = cat.lowercase(Locale.ROOT)
        val u = url.lowercase(Locale.ROOT)
        val n = name.lowercase(Locale.ROOT)
        return when {
            c.contains("series") || u.contains("/series/") || Regex("""s\d{1,2}e\d{1,2}""").containsMatchIn(n) -> "SERIES"
            c.contains("movie") || c.contains("vod") || u.contains("/movie/") || u.endsWith(".mp4") || u.endsWith(".mkv") -> "MOVIE"
            else -> "LIVE"
        }
    }

    private fun addStreamToChannel(name: String, cat: String, logo: String, epgId: String, url: String, ua: String, drm: String, forcedType: String = "AUTO") {
        val key = name.lowercase(Locale.ROOT).trim()
        val mType = if (forcedType != "AUTO") forcedType else classifyMediaType(name, cat, url)
        val existing = masterChannels[key]
        if (existing != null) {
            if (existing.logo.isBlank() && logo.isNotBlank()) existing.logo = logo
            if (existing.epgId.isBlank() && epgId.isNotBlank()) existing.epgId = epgId
            if (existing.streams.none { it.url == url }) existing.streams.add(StreamLink(url, detectFormat(url), ua, drm))
        } else {
            masterChannels[key] = Channel(name, cat, logo, epgId, mType, mutableListOf(StreamLink(url, detectFormat(url), ua, drm)))
        }
    }

    private fun parseXmltvFromUrl(epgUrl: String) {
        try {
            val conn = URL(epgUrl).openConnection() as HttpURLConnection
            conn.setRequestProperty("User-Agent", "VLC/3.0.18 LibVLC/3.0.18")
            conn.connectTimeout = 10000
            val stream = if (epgUrl.lowercase(Locale.ROOT).endsWith(".gz")) GZIPInputStream(conn.inputStream) else conn.inputStream
            val validIds = masterChannels.values.flatMap { listOf(it.epgId.lowercase(Locale.ROOT), it.name.lowercase(Locale.ROOT)) }.filter { it.isNotBlank() }.toSet()
            val now = System.currentTimeMillis() / 1000L
            val maxTime = now + 24 * 3600
            val parser = Xml.newPullParser()
            parser.setInput(stream, "UTF-8")
            var eventType = parser.eventType
            var curChan = ""; var curStart = 0L; var curStop = 0L; var curTitle = ""

            while (eventType != XmlPullParser.END_DOCUMENT) {
                if (eventType == XmlPullParser.START_TAG) {
                    when (parser.name) {
                        "programme" -> {
                            curChan = (parser.getAttributeValue(null, "channel") ?: "").lowercase(Locale.ROOT)
                            curStart = parseXmlTime(parser.getAttributeValue(null, "start") ?: "")
                            curStop = parseXmlTime(parser.getAttributeValue(null, "stop") ?: "")
                            curTitle = ""
                        }
                        "title" -> if (curChan.isNotEmpty()) curTitle = parser.nextText()
                    }
                } else if (eventType == XmlPullParser.END_TAG && parser.name == "programme") {
                    if (curStop > now && curStart < maxTime && validIds.contains(curChan) && curTitle.isNotBlank()) {
                        epgMap.getOrPut(curChan) { mutableListOf() }.add(EpgEntry(curStart, curStop, curTitle))
                    }
                    curChan = ""
                }
                eventType = parser.next()
            }
            stream.close()
        } catch (_: Exception) {}
    }

    private fun parseXmlTime(s: String): Long {
        return try {
            val clean = s.trim()
            if (clean.length >= 20) SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US).parse(clean)?.time?.div(1000L) ?: 0L
            else if (clean.length >= 14) SimpleDateFormat("yyyyMMddHHmmss", Locale.US).parse(clean.substring(0, 14))?.time?.div(1000L) ?: 0L
            else 0L
        } catch (_: Exception) { 0L }
    }


    private fun saveSourceUrl(playlistUrl: String, epgUrl: String) {
        if (playlistUrl.isBlank()) return
        val raw = prefs().getString("saved_sources", "[]") ?: "[]"
        val arr = try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
        val updated = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("m3u") != playlistUrl) updated.put(o)
        }
        updated.put(JSONObject().apply {
            put("m3u", playlistUrl)
            put("epg", epgUrl)
        })
        prefs().edit().putString("saved_sources", updated.toString()).apply()
    }

    private fun autoRefreshSavedSources() {
        if (!prefs().getBoolean("auto_update_start", true)) return
        val list = mutableListOf<Pair<String, String>>()
        prefs().getString("url_live", "")?.takeIf { it.isNotEmpty() }?.let { list.add("LIVE" to it) }
        prefs().getString("url_movies", "")?.takeIf { it.isNotEmpty() }?.let { list.add("MOVIE" to it) }
        prefs().getString("url_series", "")?.takeIf { it.isNotEmpty() }?.let { list.add("SERIES" to it) }
        val epg = prefs().getString("url_epg", "") ?: ""
        if (list.isNotEmpty() || epg.isNotEmpty()) {
            importTypedSources(list, epg)
        }
    }

    private fun resumeLastWatchedChannel() {
        if (!prefs().getBoolean("auto_last_channel", true)) return
        val lastName = prefs().getString("last_channel_name", "") ?: ""
        if (lastName.isEmpty() || masterChannels.isEmpty()) return
        val lastType = prefs().getString("last_media_type", "LIVE") ?: "LIVE"
        currentMediaType = lastType
        selectedCategory = "All"
        refreshCategoriesAndList()
        val idx = visibleChannels.indexOfFirst { it.name.trim().equals(lastName.trim(), ignoreCase = true) }
        if (idx >= 0) {
            currentChannelIndex = idx
            currentStreamIndex = 0
            guideOverlay.visibility = View.GONE
            findViewById<View>(R.id.welcomeOverlay)?.visibility = View.GONE
            uiHandler.postDelayed({
                if (currentChannelIndex == idx) playCurrentStream()
            }, 1200L)
        }
    }

    private fun saveChannelsToDisk() {
        val arr = JSONArray()
        for (ch in masterChannels.values) {
            val obj = JSONObject()
            obj.put("name", ch.name); obj.put("category", ch.category); obj.put("logo", ch.logo)
            obj.put("epgId", ch.epgId); obj.put("mediaType", ch.mediaType)
            val sArr = JSONArray()
            for (s in ch.streams) {
                val sObj = JSONObject()
                sObj.put("url", s.url); sObj.put("format", s.format); sObj.put("ua", s.userAgent); sObj.put("drm", s.drmKey)
                sArr.put(sObj)
            }
            obj.put("streams", sArr)
            arr.put(obj)
        }
        File(filesDir, "channels_cache.json").writeText(arr.toString())
    }

    private fun loadSavedPlaylistsFromDisk() {
        val f = File(filesDir, "channels_cache.json")
        if (!f.exists()) { refreshCategoriesAndList(); return }
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val arr = JSONArray(f.readText())
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val sArr = obj.getJSONArray("streams")
                    val list = mutableListOf<StreamLink>()
                    for (j in 0 until sArr.length()) {
                        val s = sArr.getJSONObject(j)
                        list.add(StreamLink(s.getString("url"), s.getString("format"), s.optString("ua"), s.optString("drm")))
                    }
                    val name = obj.getString("name")
                    masterChannels[name.lowercase(Locale.ROOT)] = Channel(
                        name = name,
                        category = obj.getString("category"),
                        logo = obj.optString("logo"),
                        epgId = obj.optString("epgId"),
                        mediaType = obj.optString("mediaType", "LIVE"),
                        streams = list
                    )
                }
            } catch (_: Exception) {}
            withContext(Dispatchers.Main) {
                refreshCategoriesAndList()
                resumeLastWatchedChannel()
                autoRefreshSavedSources()
            }
        }
    }

    private fun refreshCategoriesAndList() {
        val sectionItems = masterChannels.values.filter { it.mediaType == currentMediaType }
        val cats = mutableListOf("★ Favorites", "All")
        cats.addAll(sectionItems.map { it.category }.distinct().sorted())
        rvCategories.adapter = CategoryAdapter(cats)
        applyFilter(selectedCategory, etSearch.text.toString())
    }

    private fun applyFilter(category: String, query: String) {
        selectedCategory = category
        val favs = getFavorites()
        val q = query.lowercase(Locale.ROOT).trim()
        visibleChannels = masterChannels.values.filter { ch ->
            val typeMatch = ch.mediaType == currentMediaType
            val catMatch = when (category) { "All" -> true; "★ Favorites" -> favs.contains(ch.name); else -> ch.category == category }
            typeMatch && catMatch && (q.isEmpty() || ch.name.lowercase(Locale.ROOT).contains(q))
        }
        rvChannels.adapter = ChannelAdapter(visibleChannels)
        rvChannels.post { requestInitialTvFocus() }
    }


    private var lastBackPressMs = 0L

    private fun handleSmartBack() {
        if (guideOverlay.visibility != View.VISIBLE) {
            guideOverlay.visibility = View.VISIBLE
            bottomOsd.visibility = View.GONE
            rvChannels.requestFocus()
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastBackPressMs < 2000L) {
            moveTaskToBack(true)
        } else {
            lastBackPressMs = now
            Toast.makeText(this, "Press Back again to minimize", Toast.LENGTH_SHORT).show()
        }
    }


    private fun requestInitialTvFocus() {
        if (guideOverlay.visibility == View.VISIBLE) {
            if (visibleChannels.isNotEmpty()) {
                rvChannels.requestFocus()
            } else {
                findViewById<View>(R.id.btnSettings)?.requestFocus()
            }
        }
    }


    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
                if (currentFocus !is EditText) {
                    val digit = (event.keyCode - KeyEvent.KEYCODE_0).toString()
                    appendChannelDigit(digit)
                    return true
                }
            }
            if (event.keyCode in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9) {
                if (currentFocus !is EditText) {
                    val digit = (event.keyCode - KeyEvent.KEYCODE_NUMPAD_0).toString()
                    appendChannelDigit(digit)
                    return true
                }
            }
            if ((event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER) && typedChannelDigits.isNotEmpty()) {
                commitTypedChannelNumber()
                return true
            }
            if (guideOverlay.visibility != View.VISIBLE) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> {
                        zapChannel(-1); return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> {
                        zapChannel(1); return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_NEXT -> {
                        tryNextStream("Backup switch"); return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MENU -> {
                        guideOverlay.visibility = View.VISIBLE
                        bottomOsd.visibility = View.GONE
                        requestInitialTvFocus()
                        return true
                    }
                }
            } else if (currentFocus == null) {
                requestInitialTvFocus()
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (guideOverlay.visibility != View.VISIBLE) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_LEFT -> {
                    guideOverlay.visibility = View.VISIBLE; bottomOsd.visibility = View.GONE; rvChannels.requestFocus(); return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> { zapChannel(-1); return true }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> { zapChannel(1); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { tryNextStream("Backup switch"); return true }
            }
        }
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            handleSmartBack()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun zapChannel(delta: Int) {
        if (visibleChannels.isEmpty()) return
        val nextIdx = (currentChannelIndex + delta + visibleChannels.size) % visibleChannels.size
        val nextCh = visibleChannels[nextIdx]
        val doZap: () -> Unit = {
            currentChannelIndex = nextIdx
            currentStreamIndex = 0
            playCurrentStream()
        }
        if (isCategoryLocked(nextCh.category)) {
            requirePin("Parental Control: ${nextCh.category}", doZap)
        } else {
            doZap()
        }
    }

    private fun getFavorites(): MutableSet<String> =
        getSharedPreferences("cairotv_prefs", Context.MODE_PRIVATE).getStringSet("favorites", emptySet())?.toMutableSet() ?: mutableSetOf()

    private fun toggleFavorite(channelName: String) {
        val favs = getFavorites()
        val added = if (favs.contains(channelName)) { favs.remove(channelName); false } else { favs.add(channelName); true }
        getSharedPreferences("cairotv_prefs", Context.MODE_PRIVATE).edit().putStringSet("favorites", favs).apply()
        Toast.makeText(this, if (added) "★ Added to Favorites" else "Removed from Favorites", Toast.LENGTH_SHORT).show()
        applyFilter(selectedCategory, etSearch.text.toString())
    }

    private fun initEngines() {
        val rf = DefaultRenderersFactory(this).setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER).setEnableDecoderFallback(true)
        val lc = DefaultLoadControl.Builder().setBufferDurationsMs(2500, 15000, 1500, 2500).build()
        exoPlayer = ExoPlayer.Builder(this, rf).setLoadControl(lc).build().apply {
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_READY) { cancelWatchdog(); failAttemptsForChannel = 0; showOsdBanner("ExoPlayer") } }
                override fun onPlayerError(error: PlaybackException) {
                    cancelWatchdog()
                    val ch = visibleChannels.getOrNull(currentChannelIndex)
                    if (ch != null && ch.streams.size > 1) {
                        tryNextStream("Link ${currentStreamIndex + 1} failed -> Next")
                    } else if (engineMode == 0 && ch != null) {
                        playWithVLC(ch.streams.getOrNull(currentStreamIndex))
                    } else {
                        tryNextStream("Exo Error")
                    }
                }
            })
        }
        exoPlayerView.player = exoPlayer
        try {
            libVLC = LibVLC(this, arrayListOf("--network-caching=2000", "--rtsp-tcp", "--drop-late-frames", "--skip-frames"))
            vlcPlayer = org.videolan.libvlc.MediaPlayer(libVLC).apply {
                attachViews(vlcVideoLayout, null, false, false)
                setEventListener { ev ->
                    if (ev.type == org.videolan.libvlc.MediaPlayer.Event.Playing) { cancelWatchdog(); runOnUiThread { showOsdBanner("LibVLC") } }
                    else if (ev.type == org.videolan.libvlc.MediaPlayer.Event.EncounteredError) { cancelWatchdog(); runOnUiThread { tryNextStream("VLC Error") } }
                }
            }
        } catch (_: Exception) {}
    }

    private var failAttemptsForChannel = 0
    private var lastFailoverMs = 0L

    private fun tryNextStream(reason: String) {
        cancelWatchdog()
        val ch = visibleChannels.getOrNull(currentChannelIndex) ?: return
        if (ch.streams.isEmpty()) return

        // Manual switch resets attempt counter; automatic failover tries every backup link up to 2 full rounds
        if (reason.contains("Manual", true) || reason.contains("Cursor", true) || reason.contains("Backup", true)) {
            failAttemptsForChannel = 0
        } else {
            val now = System.currentTimeMillis()
            if (now - lastFailoverMs < 150L) {
                uiHandler.postDelayed({ tryNextStream(reason) }, 400L)
                return
            }
            lastFailoverMs = now
            failAttemptsForChannel++
            if (failAttemptsForChannel >= ch.streams.size * 4) {
                tvGuideEpgDetail.text = "All ${ch.streams.size} stream links offline for ${ch.name}"
                return
            }
        }

        if (ch.streams.size > 1) {
            currentStreamIndex = (currentStreamIndex + 1) % ch.streams.size
            tvGuideEpgDetail.text = "Failover (${currentStreamIndex + 1}/${ch.streams.size}): $reason"
            playCurrentStream(isFailover = true)
        } else {
            // Single link: retry once after 2s
            uiHandler.postDelayed({ playCurrentStream(isFailover = true) }, 2000L)
        }
    }


    private var playGeneration = 0

    private suspend fun isStreamUrlAlive(stream: StreamLink): Boolean {
        val u = stream.url.trim()
        if (u.isEmpty()) return false
        val low = u.lowercase(Locale.ROOT)
        if (low.contains("youtube.com") || low.contains("youtu.be") || low.startsWith("rtmp") || low.startsWith("rtsp") || low.startsWith("udp")) {
            return true
        }
        return try {
            val conn = URL(u).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 2000
            conn.readTimeout = 2000
            conn.setRequestProperty("User-Agent", stream.userAgent.ifBlank { "VLC/3.0.18 LibVLC/3.0.18" })
            val code = conn.responseCode
            conn.disconnect()
            code in 200..399 || code == 405
        } catch (_: Exception) {
            false
        }
    }

    private fun playCurrentStream(isFailover: Boolean = false) {
        if (!isFailover) failAttemptsForChannel = 0
        val ch = visibleChannels.getOrNull(currentChannelIndex) ?: return
        playGeneration++
        val gen = playGeneration
        if (ch.streams.size > 1 && !isFailover) {
            tvGuideEpgDetail.text = "Checking ${ch.streams.size} servers for ${ch.name}..."
            lifecycleScope.launch(Dispatchers.IO) {
                var chosenIdx = -1
                for (offset in ch.streams.indices) {
                    val idx = (currentStreamIndex + offset) % ch.streams.size
                    withContext(Dispatchers.Main) {
                        if (gen == playGeneration) {
                            tvGuideEpgDetail.text = "Testing link ${idx + 1}/${ch.streams.size} for ${ch.name}..."
                        }
                    }
                    if (isStreamUrlAlive(ch.streams[idx])) {
                        chosenIdx = idx
                        break
                    }
                }
                withContext(Dispatchers.Main) {
                    if (gen != playGeneration) return@withContext
                    if (chosenIdx >= 0) {
                        currentStreamIndex = chosenIdx
                        playCurrentStream(isFailover = true)
                    } else {
                        // Even if HTTP probe was blocked by IPTV token protection, still try playing through links sequentially
                        playCurrentStream(isFailover = true)
                    }
                }
            }
            return
        }
        val stream = ch.streams.getOrNull(currentStreamIndex) ?: return
        prefs().edit().putString("last_channel_name", ch.name).putString("last_media_type", ch.mediaType).commit()
        saveVodProgress()
        stopAllPlayback(); findViewById<View>(R.id.ivGuideWatermark)?.visibility = View.GONE; startWatchdog(); updateGuideHeader(ch)
        val useVlc = when (engineMode) { 1 -> false; 2 -> true; else -> stream.format in listOf("rtmp", "rtsp", "udp") || stream.url.startsWith("rtmp", true) || stream.url.startsWith("udp", true) }
        if (stream.format == "youtube") playYouTubeStream(stream) else if (useVlc) playWithVLC(stream) else playWithExo(stream)
    }


    private var newPipeInitialized = false

    private fun ensureNewPipe() {
        if (newPipeInitialized) return
        NewPipe.init(object : Downloader() {
            override fun execute(request: Request): Response {
                val conn = URL(request.url()).openConnection() as HttpURLConnection
                conn.requestMethod = request.httpMethod()
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                for ((k, vList) in request.headers()) {
                    if (vList.isNotEmpty()) conn.setRequestProperty(k, vList.joinToString(","))
                }
                request.dataToSend()?.let { data ->
                    conn.doOutput = true
                    conn.outputStream.use { it.write(data) }
                }
                val code = conn.responseCode
                val body = try { conn.inputStream.bufferedReader().readText() } catch (_: Exception) {
                    conn.errorStream?.bufferedReader()?.readText() ?: ""
                }
                return Response(code, conn.responseMessage ?: "", conn.headerFields, body, conn.url.toString())
            }
        })
        newPipeInitialized = true
    }

    private fun extractYouTubeVideoId(rawUrl: String): String? {
        val clean = rawUrl.trim()
        val low = clean.lowercase(Locale.ROOT)
        // 1. Direct watch?v=, youtu.be/, /embed/, or /live/<id>
        val directMatch = Regex("""(?:v=|youtu\.be/|/embed/|/live/)([a-zA-Z0-9_-]{11})""").find(clean)
        if (directMatch != null) return directMatch.groupValues[1]

        // 2. Channel URL (/channel/UC..., /@handle, /c/...) -> resolve via NewPipe ChannelInfo & Tabs
        if (low.contains("/channel/") || low.contains("/@") || low.contains("/c/")) {
            try {
                ensureNewPipe()
                val chInfo = ChannelInfo.getInfo(ServiceList.YouTube, clean)
                // Prefer Live tab first, then Videos tab
                val sortedTabs = chInfo.tabs.sortedBy { if (it.contentFilters.any { f -> f.contains("live", true) }) 0 else 1 }
                for (tabLink in sortedTabs) {
                    try {
                        val tabInfo = ChannelTabInfo.getInfo(ServiceList.YouTube, tabLink)
                        val firstStream = tabInfo.relatedItems.filterIsInstance<StreamInfoItem>().firstOrNull()
                        if (firstStream != null) {
                            val m = Regex("""(?:v=|youtu\.be/)([a-zA-Z0-9_-]{11})""").find(firstStream.url)
                            if (m != null) return m.groupValues[1]
                        }
                    } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}

            // 3. Fallback: YouTube XML RSS feed for /channel/UC...
            val ucMatch = Regex("""/channel/(UC[a-zA-Z0-9_-]{20,26})""").find(clean)
            if (ucMatch != null) {
                try {
                    val rssUrl = "https://www.youtube.com" + "/feeds/videos.xml?channel_id=" + ucMatch.groupValues[1]
                    val conn = URL(rssUrl).openConnection() as HttpURLConnection
                    conn.connectTimeout = 6000
                    val xml = conn.inputStream.bufferedReader().readText()
                    val mVid = Regex("""<yt:videoId>([a-zA-Z0-9_-]{11})</yt:videoId>""").find(xml)
                    if (mVid != null) return mVid.groupValues[1]
                } catch (_: Throwable) {}
            }
        }
        return null
    }

    private fun playYouTubeInWebView(videoId: String) {
        try {
            exoPlayerView.visibility = View.GONE
            vlcVideoLayout.visibility = View.GONE
            val wv = findViewById<WebView>(R.id.youtubeWebView) ?: return
            wv.visibility = View.VISIBLE
            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                loadWithOverviewMode = true
                useWideViewPort = true
                cacheMode = WebSettings.LOAD_DEFAULT
                userAgentString = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
            }
            wv.webChromeClient = WebChromeClient()
            wv.webViewClient = WebViewClient()
            val ytHost = "https://youtube.com"
            val embedSrc = ytHost + "/embed/" + videoId + "?autoplay=1&playsinline=1&controls=0&rel=0&modestbranding=1"
            val html = "<!DOCTYPE html><html><body style='margin:0;padding:0;background:#000;overflow:hidden;'>" +
                       "<iframe width='100%' height='100%' style='position:fixed;top:0;left:0;width:100%;height:100%;border:0;' " +
                       "src='" + embedSrc + "' allow='autoplay; encrypted-media; fullscreen' allowfullscreen></iframe>" +
                       "</body></html>"
            wv.loadDataWithBaseURL(ytHost, html, "text/html", "UTF-8", null)
            cancelWatchdog()
            showOsdBanner("YouTube Live")
        } catch (_: Throwable) {
            tryNextStream("YT WebView Error")
        }
    }

    private fun playYouTubeStream(stream: StreamLink) {
        showOsdBanner("Resolving YouTube...")
        lifecycleScope.launch(Dispatchers.IO) {
            val vidId = try { extractYouTubeVideoId(stream.url) } catch (_: Throwable) { null }
            if (vidId.isNullOrBlank()) {
                withContext(Dispatchers.Main) { tryNextStream("YT ID not found") }
                return@launch
            }
            var directUrl: String? = null
            var fmt = "hls"
            try {
                ensureNewPipe()
                val watchUrl = "https://youtube.com" + "/watch?v=" + vidId
                val info = StreamInfo.getInfo(ServiceList.YouTube, watchUrl)
                when {
                    !info.hlsUrl.isNullOrBlank() -> { directUrl = info.hlsUrl; fmt = "hls" }
                    !info.dashMpdUrl.isNullOrBlank() -> { directUrl = info.dashMpdUrl; fmt = "dash" }
                    info.videoStreams.isNotEmpty() -> {
                        directUrl = info.videoStreams.maxByOrNull { it.resolution?.replace("p", "")?.toIntOrNull() ?: 0 }?.content
                        fmt = "vod"
                    }
                }
            } catch (_: Throwable) {}

            withContext(Dispatchers.Main) {
                if (!directUrl.isNullOrBlank()) {
                    playWithExo(StreamLink(directUrl!!, fmt, stream.userAgent, stream.drmKey))
                } else {
                    // Seamless, crash-proof WebView fallback when NewPipe extraction is blocked
                    playYouTubeInWebView(vidId)
                }
            }
        }
    }

    private fun playWithExo(stream: StreamLink) {
        vlcVideoLayout.visibility = View.GONE; exoPlayerView.visibility = View.VISIBLE; showOsdBanner("Connecting Exo...")
        try {
            val httpFactory = DefaultHttpDataSource.Factory().setUserAgent(stream.userAgent.ifBlank { "VLC/3.0.18 LibVLC/3.0.18" })
                .setConnectTimeoutMs(5000).setReadTimeoutMs(5000).setAllowCrossProtocolRedirects(true)
            val mb = MediaItem.Builder().setUri(Uri.parse(stream.url))
            if (stream.drmKey.contains(":")) mb.setDrmConfiguration(MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID).build())
            val mediaItem = mb.build()
            val mediaSource = when (stream.format) {
                "hls" -> HlsMediaSource.Factory(httpFactory).setAllowChunklessPreparation(true).createMediaSource(mediaItem)
                "dash" -> DashMediaSource.Factory(httpFactory).createMediaSource(mediaItem)
                "ts" -> {
                    val ef = DefaultExtractorsFactory().setTsExtractorFlags(
                        DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                        DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS
                    )
                    ProgressiveMediaSource.Factory(httpFactory, ef).createMediaSource(mediaItem)
                }
                else -> {
                    val ef = DefaultExtractorsFactory().setTsExtractorFlags(
                        DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                        DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS
                    )
                    DefaultMediaSourceFactory(this@MainActivity, ef).setDataSourceFactory(httpFactory).createMediaSource(mediaItem)
                }
            }
            applyClosedCaptionsState()
            exoPlayer?.setMediaSource(mediaSource)
            exoPlayer?.prepare()
            val ch = visibleChannels.getOrNull(currentChannelIndex)
            if (ch != null && ch.mediaType != "LIVE") {
                val savedPos = getSharedPreferences("vod_pos", Context.MODE_PRIVATE).getLong(ch.name, 0L)
                if (savedPos > 5000L) exoPlayer?.seekTo(savedPos)
            }
            exoPlayer?.playWhenReady = true
        } catch (_: Exception) { playWithVLC(stream) }
    }

    private fun playWithVLC(stream: StreamLink?) {
        if (stream == null || libVLC == null || vlcPlayer == null) { tryNextStream("Engine unavailable"); return }
        exoPlayer?.stop(); exoPlayerView.visibility = View.GONE; vlcVideoLayout.visibility = View.VISIBLE; showOsdBanner("Connecting VLC...")
        try {
            val media = Media(libVLC, Uri.parse(stream.url)).apply {
                setHWDecoderEnabled(true, false)
                if (stream.userAgent.isNotBlank()) addOption(":http-user-agent=${stream.userAgent}")
            }
            vlcPlayer?.media = media; media.release(); vlcPlayer?.play()
        } catch (_: Exception) { tryNextStream("VLC Error") }
    }


    private fun applyClosedCaptionsState() {
        val ccOn = prefs().getBoolean("closed_captions", true)
        exoPlayer?.let { p ->
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !ccOn)
                .setPreferredTextLanguage(if (ccOn) "en" else null)
                .build()
        }
        vlcPlayer?.let { vp ->
            if (!ccOn) vp.setSpuTrack(-1)
        }
    }

    private fun toggleClosedCaptions() {
        val next = !prefs().getBoolean("closed_captions", true)
        prefs().edit().putBoolean("closed_captions", next).apply()
        applyClosedCaptionsState()
        Toast.makeText(this, "Closed Captions (CC): ${if (next) "ON" else "OFF"}", Toast.LENGTH_SHORT).show()
    }

    private fun applyControlMode() {
        val cursorMode = prefs().getBoolean("cursor_mode", false)
        findViewById<View>(R.id.virtualCursorPad)?.visibility = if (cursorMode) View.VISIBLE else View.GONE
    }

    private fun applyClockVisibility() {
        val showClock = prefs().getBoolean("show_local_clock", true)
        val vis = if (showClock) View.VISIBLE else View.GONE
        findViewById<View>(R.id.tvLiveClock)?.visibility = vis
        findViewById<View>(R.id.tvFullscreenClock)?.visibility = vis
    }

    private fun startLiveClockTicker() {
        val tvClock = findViewById<TextView>(R.id.tvLiveClock)
        applyClockVisibility()
        val clockRunnable = object : Runnable {
            override fun run() {
                try {
                    val tzId = prefs().getString("custom_timezone", "") ?: ""
                    val tz = if (tzId.isNotEmpty()) TimeZone.getTimeZone(tzId) else TimeZone.getDefault()
                    val fmt = SimpleDateFormat("EEE, MMM d, yyyy • hh:mm:ss a", Locale.getDefault())
                    fmt.timeZone = tz
                    val formatted = fmt.format(Calendar.getInstance(tz).time)
                    tvClock?.text = formatted
                    findViewById<TextView>(R.id.tvFullscreenClock)?.text = formatted
                } catch (_: Exception) {}
                uiHandler.postDelayed(this, 1000L)
            }
        }
        uiHandler.post(clockRunnable)
    }

    private fun showTimezonePickerDialog() {
        val zones = arrayOf(
            "Device Local Time (Auto)",
            "America/New_York",
            "America/Chicago",
            "America/Denver",
            "America/Los_Angeles",
            "Europe/London",
            "Europe/Paris",
            "Africa/Cairo",
            "Asia/Dubai",
            "Asia/Riyadh"
        )
        AlertDialog.Builder(this)
            .setTitle("Select Local Timezone")
            .setItems(zones) { _, which ->
                val chosen = if (which == 0) "" else zones[which]
                prefs().edit().putString("custom_timezone", chosen).apply()
                Toast.makeText(this, "Timezone set: ${zones[which]}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private var typedChannelDigits = ""
    private var digitTuneRunnable: Runnable? = null

    private fun appendChannelDigit(digit: String) {
        if (typedChannelDigits.length >= 4) typedChannelDigits = ""
        typedChannelDigits += digit
        val osd = findViewById<TextView>(R.id.tvChannelNumberOsd)
        osd?.text = "CH $typedChannelDigits"
        osd?.visibility = View.VISIBLE

        digitTuneRunnable?.let { uiHandler.removeCallbacks(it) }
        digitTuneRunnable = Runnable { commitTypedChannelNumber() }
        uiHandler.postDelayed(digitTuneRunnable!!, 1500L)
    }

    private fun commitTypedChannelNumber() {
        digitTuneRunnable?.let { uiHandler.removeCallbacks(it) }
        val osd = findViewById<TextView>(R.id.tvChannelNumberOsd)
        osd?.visibility = View.GONE
        val num = typedChannelDigits.toIntOrNull()
        typedChannelDigits = ""
        if (num == null || num < 1 || visibleChannels.isEmpty()) return
        val targetIdx = num - 1
        if (targetIdx in visibleChannels.indices) {
            val targetCh = visibleChannels[targetIdx]
            val tuneAction: () -> Unit = {
                currentChannelIndex = targetIdx
                currentStreamIndex = 0
                guideOverlay.visibility = View.GONE
                playCurrentStream()
            }
            if (isCategoryLocked(targetCh.category)) {
                requirePin("Parental Control: ${targetCh.category}", tuneAction)
            } else {
                tuneAction()
            }
        } else {
            Toast.makeText(this, "Channel #$num not found", Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyNumberKeypadVisibility() {
        val showPad = prefs().getBoolean("show_number_pad", false)
        findViewById<View>(R.id.numberKeypadOverlay)?.visibility = if (showPad) View.VISIBLE else View.GONE
    }

    private fun showTrackPickerDialog() {
        val player = exoPlayer ?: return
        val groups = player.currentTracks.groups
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()



    }



    private fun saveVodProgress() {
        val ch = visibleChannels.getOrNull(currentChannelIndex) ?: return
        if (ch.mediaType != "LIVE") {
            val pos = exoPlayer?.currentPosition ?: 0L
            if (pos > 0L) getSharedPreferences("vod_pos", Context.MODE_PRIVATE).edit().putLong(ch.name, pos).apply()
        }
    }

    private fun formatDurationMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val m = totalSec / 60
        val s = totalSec % 60
        return String.format(Locale.US, "%02d:%02d", m, s)
    }

    private fun getNowAndNext(ch: Channel): Triple<EpgEntry?, EpgEntry?, Int> {
        val entries = epgMap[ch.epgId.ifBlank { ch.name }.lowercase(Locale.ROOT)] ?: return Triple(null, null, 0)
        val now = System.currentTimeMillis() / 1000L
        val cur = entries.firstOrNull { it.start <= now && it.stop > now }
        val nxt = entries.firstOrNull { it.start >= now }
        val pct = if (cur != null && cur.stop > cur.start) (((now - cur.start).toFloat() / (cur.stop - cur.start).toFloat()) * 100).toInt().coerceIn(0, 100) else 0
        return Triple(cur, nxt, pct)
    }

    private fun formatTime(unixSec: Long): String = if (unixSec <= 0) "" else SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(unixSec * 1000L))

    private fun updateGuideHeader(ch: Channel) {
        tvGuideTitle.text = ch.name
        val (nowEpg, nextEpg, _) = getNowAndNext(ch)
        val nowStr = if (nowEpg != null) "NOW (${formatTime(nowEpg.start)}-${formatTime(nowEpg.stop)}): ${nowEpg.title}" else ch.category
        tvGuideEpgDetail.text = if (nextEpg != null) "$nowStr  |  NEXT: ${nextEpg.title}" else nowStr
    }

    private fun showOsdBanner(engineLabel: String) {
        val ch = visibleChannels.getOrNull(currentChannelIndex) ?: return
        val stream = ch.streams.getOrNull(currentStreamIndex)
        val (nowEpg, nextEpg, pct) = getNowAndNext(ch)
        tvOsdChannel.text = "${currentChannelIndex + 1}. ${ch.name}"
        tvOsdServer.visibility = View.GONE
        tvOsdNow.text = if (nowEpg != null) "NOW: ${nowEpg.title} (${formatTime(nowEpg.start)} - ${formatTime(nowEpg.stop)})" else ch.category
        tvOsdNext.text = if (nextEpg != null) "NEXT: ${nextEpg.title}" else ""
        pbOsd.progress = pct

        val isVod = ch.mediaType != "LIVE"
        vodControlsRow.visibility = if (isVod) View.VISIBLE else View.GONE
        if (isVod) {
            val dur = exoPlayer?.duration?.coerceAtLeast(1L) ?: 1L
            val pos = exoPlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L
            seekVod.progress = ((pos * 100L) / dur).toInt().coerceIn(0, 100)
            tvVodTime.text = "${formatDurationMs(pos)} / ${formatDurationMs(dur)}"
        }

        if (guideOverlay.visibility != View.VISIBLE) {
            bottomOsd.visibility = View.VISIBLE
            hideOsdRunnable?.let { uiHandler.removeCallbacks(it) }
            hideOsdRunnable = Runnable { bottomOsd.visibility = View.GONE }
            uiHandler.postDelayed(hideOsdRunnable!!, 5000)
        }
    }

    private fun stopAllPlayback() {
        findViewById<View>(R.id.ivGuideWatermark)?.visibility = View.VISIBLE
        cancelWatchdog()
        try { exoPlayer?.stop() } catch (_: Exception) {}
        try { vlcPlayer?.stop() } catch (_: Exception) {}
        try { findViewById<WebView>(R.id.youtubeWebView)?.apply { loadUrl("about:blank"); visibility = View.GONE } } catch (_: Throwable) {}
    }
    private fun startWatchdog() { cancelWatchdog(); watchdogRunnable = Runnable { tryNextStream("Timeout (6s)") }; uiHandler.postDelayed(watchdogRunnable!!, 5000) }
    private fun cancelWatchdog() { watchdogRunnable?.let { uiHandler.removeCallbacks(it) } }

    inner class CategoryAdapter(private val cats: List<String>) : RecyclerView.Adapter<CategoryAdapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) { val tv: TextView = v.findViewById(R.id.tvCategoryName) }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(LayoutInflater.from(parent.context).inflate(R.layout.item_category, parent, false))
        override fun onBindViewHolder(holder: VH, position: Int) { val c = cats[position]; holder.tv.text = c; holder.itemView.setOnClickListener { if (isCategoryLocked(c)) requirePin("Parental Control: $c") { applyFilter(c, etSearch.text.toString()) } else applyFilter(c, etSearch.text.toString()) } }
        override fun getItemCount() = cats.size
    }

    inner class ChannelAdapter(private val items: List<Channel>) : RecyclerView.Adapter<ChannelAdapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tvNumber: TextView = v.findViewById(R.id.tvNumber); val ivLogo: ImageView = v.findViewById(R.id.ivLogo)
            val tvName: TextView = v.findViewById(R.id.tvName); val tvServers: TextView = v.findViewById(R.id.tvServers)
            val tvNowEpg: TextView = v.findViewById(R.id.tvNowEpg); val pbChannelEpg: ProgressBar = v.findViewById(R.id.pbChannelEpg)
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(LayoutInflater.from(parent.context).inflate(R.layout.item_channel, parent, false))
        override fun onBindViewHolder(holder: VH, position: Int) {
            val ch = items[position]; val isFav = getFavorites().contains(ch.name); val (nowEpg, _, pct) = getNowAndNext(ch)
            holder.tvNumber.text = "${position + 1}"; holder.tvName.text = if (isFav) "★ ${ch.name}" else ch.name
            holder.tvServers.visibility = View.GONE; holder.tvNowEpg.text = if (nowEpg != null) "${formatTime(nowEpg.start)} ${nowEpg.title}" else ch.category
            holder.pbChannelEpg.progress = pct
            if (ch.logo.isNotBlank()) holder.ivLogo.load(ch.logo, lowRamImageLoader) else holder.ivLogo.setImageDrawable(null)
            holder.itemView.setOnFocusChangeListener { _, hasFocus -> if (hasFocus) updateGuideHeader(ch) }
            holder.itemView.setOnClickListener {
                val lockedCats = prefs().getStringSet("locked_categories", emptySet()) ?: emptySet()
                val hasPin = !(prefs().getString("master_pin", "") ?: "").isEmpty()
                val launchAction: () -> Unit = {
                    if (currentChannelIndex == position && guideOverlay.visibility == View.VISIBLE) { guideOverlay.visibility = View.GONE; showOsdBanner("Live") }
                    else { currentChannelIndex = position; currentStreamIndex = 0; playCurrentStream() }
                }
                if (isCategoryLocked(ch.category)) {
                    requirePin("Parental Control: ${ch.category}", launchAction)
                } else {
                    launchAction()
                }
            }
            holder.itemView.setOnLongClickListener { toggleFavorite(ch.name); true }
        }
        override fun getItemCount() = items.size
    }


    override fun onResume() {
        super.onResume()
        if (currentChannelIndex < 0 && masterChannels.isNotEmpty()) {
            resumeLastWatchedChannel()
        }
    }


    override fun onStop() {
        super.onStop()
        val inPip = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) isInPictureInPictureMode else false
        if (!inPip) {
            saveVodProgress()
            stopAllPlayback()
        }
    }

    override fun onDestroy() { saveVodProgress(); super.onDestroy(); stopAllPlayback(); exoPlayer?.release(); vlcPlayer?.release(); libVLC?.release() }
}
