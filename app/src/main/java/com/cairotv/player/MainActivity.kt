package com.cairotv.player

import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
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
data class Channel(val name: String, var category: String, var logo: String, var epgId: String, val streams: MutableList<StreamLink> = mutableListOf())

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

    private lateinit var guideOverlay: LinearLayout
    private lateinit var bottomOsd: LinearLayout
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
    private lateinit var pbOsd: ProgressBar
    private lateinit var btnSwitchEngine: Button

    private var exoPlayer: ExoPlayer? = null
    private var libVLC: LibVLC? = null
    private var vlcPlayer: org.videolan.libvlc.MediaPlayer? = null

    private val masterChannels = linkedMapOf<String, Channel>()
    private val epgMap = mutableMapOf<String, MutableList<EpgEntry>>()
    private var visibleChannels: List<Channel> = emptyList()
    private var currentChannelIndex = -1
    private var currentStreamIndex = 0
    private var engineMode = 0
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
        pbOsd = findViewById(R.id.pbOsd)
        btnSwitchEngine = findViewById(R.id.btnSwitchEngine)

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

        findViewById<Button>(R.id.btnAddPlaylist).setOnClickListener { showAddPlaylistDialog() }
        findViewById<Button>(R.id.btnNextBackup).setOnClickListener { tryNextStream("Manual switch") }
        findViewById<Button>(R.id.btnHideGuide).setOnClickListener {
            guideOverlay.visibility = View.GONE
            showOsdBanner("Live")
        }
        btnSwitchEngine.setOnClickListener {
            engineMode = (engineMode + 1) % 3
            btnSwitchEngine.text = when (engineMode) { 1 -> "Exo"; 2 -> "VLC"; else -> "Auto" }
            playCurrentStream()
        }
        etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                applyFilter(selectedCategory, etSearch.text.toString()); true
            } else false
        }
        initEngines()
        loadSavedPlaylistsFromDisk()
    }

    private fun showAddPlaylistDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_add_playlist, null)
        val etM3u = view.findViewById<EditText>(R.id.etM3uUrl)
        val etEpg = view.findViewById<EditText>(R.id.etEpgUrl)
        val etHost = view.findViewById<EditText>(R.id.etXtreamHost)
        val etUser = view.findViewById<EditText>(R.id.etXtreamUser)
        val etPass = view.findViewById<EditText>(R.id.etXtreamPass)

        val dialog = AlertDialog.Builder(this)
            .setView(view)
            .setPositiveButton("Import & Merge") { _, _ ->
                val rawUrl = etM3u.text.toString().trim()
                val epgUrl = etEpg.text.toString().trim()
                val host = etHost.text.toString().trim().trimEnd('/')
                val user = etUser.text.toString().trim()
                val pass = etPass.text.toString().trim()
                if (host.isNotEmpty() && user.isNotEmpty()) {
                    importFromUrl("$host/get.php?username=$user&password=$pass&type=m3u_plus&output=ts",
                        epgUrl.ifEmpty { "$host/xmltv.php?username=$user&password=$pass" })
                } else if (rawUrl.isNotEmpty()) {
                    importFromUrl(rawUrl, epgUrl)
                }
            }
            .setNegativeButton("Cancel", null)
            .create()

        view.findViewById<Button>(R.id.btnPickLocalFile).setOnClickListener {
            dialog.dismiss(); pickLocalM3u.launch(arrayOf("*/*"))
        }
        view.findViewById<Button>(R.id.btnClearAll).setOnClickListener {
            masterChannels.clear(); epgMap.clear()
            File(filesDir, "channels_cache.json").delete()
            refreshCategoriesAndList(); dialog.dismiss()
            Toast.makeText(this, "All playlists cleared", Toast.LENGTH_SHORT).show()
        }
        dialog.show()
    }

    private fun detectFormat(u: String): String {
        val l = u.lowercase(Locale.ROOT)
        return when {
            l.startsWith("rtmp://") || l.startsWith("rtmps://") -> "rtmp"
            l.startsWith("rtsp://") -> "rtsp"
            l.contains(".mpd") -> "dash"
            l.contains(".m3u8") -> "hls"
            l.contains(".ts") -> "ts"
            else -> "auto"
        }
    }

    private fun importFromUrl(playlistUrl: String, epgUrl: String) {
        tvGuideEpgDetail.text = "Downloading & merging streams..."
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val lower = playlistUrl.lowercase(Locale.ROOT)
                if (lower.startsWith("rtmp") || lower.startsWith("rtsp") || lower.contains(".mpd") || lower.contains(".ts")) {
                    val name = Uri.parse(playlistUrl).lastPathSegment ?: "Direct Stream"
                    addStreamToChannel(name, "Direct Streams", "", "", playlistUrl, "", "")
                } else {
                    val conn = URL(playlistUrl).openConnection() as HttpURLConnection
                    conn.setRequestProperty("User-Agent", "VLC/3.0.18 LibVLC/3.0.18")
                    conn.connectTimeout = 10000; conn.readTimeout = 15000
                    conn.inputStream.use { parseM3UStream(it) }
                }
                saveChannelsToDisk()
                if (epgUrl.isNotEmpty()) {
                    withContext(Dispatchers.Main) { tvGuideEpgDetail.text = "Loading XMLTV EPG guide..." }
                    parseXmltvFromUrl(epgUrl)
                }
                withContext(Dispatchers.Main) {
                    refreshCategoriesAndList()
                    tvGuideEpgDetail.text = "Loaded ${masterChannels.size} load-balanced channels"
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
                    tvGuideEpgDetail.text = "Loaded ${masterChannels.size} channels from file"
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { tvGuideEpgDetail.text = "File error: ${e.message}" }
            }
        }
    }

    private fun parseM3UStream(input: InputStream) {
        val reader = BufferedReader(InputStreamReader(input))
        val reLogo = Regex("""tvg-logo="([^"]*)"""")
        val reGroup = Regex("""group-title="([^"]*)"""")
        val reId = Regex("""tvg-id="([^"]*)"""")
        var curName = ""; var curLogo = ""; var curCat = "General"; var curEpg = ""; var curUA = ""; var curDRM = ""

        reader.forEachLine { raw ->
            val line = raw.trim()
            if (line.isEmpty()) return@forEachLine
            when {
                line.startsWith("#EXTINF:") -> {
                    curLogo = reLogo.find(line)?.groupValues?.get(1) ?: ""
                    curCat = reGroup.find(line)?.groupValues?.get(1)?.ifBlank { "General" } ?: "General"
                    curEpg = reId.find(line)?.groupValues?.get(1) ?: ""
                    val comma = line.lastIndexOf(',')
                    if (comma != -1 && comma + 1 < line.length) curName = line.substring(comma + 1).trim()
                }
                line.startsWith("#EXTVLCOPT:http-user-agent=") -> curUA = line.removePrefix("#EXTVLCOPT:http-user-agent=")
                line.startsWith("#KODIPROP:inputstream.adaptive.license_key=") -> curDRM = line.removePrefix("#KODIPROP:inputstream.adaptive.license_key=")
                !line.startsWith("#") -> {
                    val finalName = curName.ifBlank { "Channel ${masterChannels.size + 1}" }
                    addStreamToChannel(finalName, curCat, curLogo, curEpg, line, curUA, curDRM)
                    curName = ""; curLogo = ""; curCat = "General"; curEpg = ""; curUA = ""; curDRM = ""
                }
            }
        }
    }

    private fun addStreamToChannel(name: String, cat: String, logo: String, epgId: String, url: String, ua: String, drm: String) {
        val key = name.lowercase(Locale.ROOT).trim()
        val existing = masterChannels[key]
        if (existing != null) {
            if (existing.logo.isBlank() && logo.isNotBlank()) existing.logo = logo
            if (existing.epgId.isBlank() && epgId.isNotBlank()) existing.epgId = epgId
            if (existing.streams.none { it.url == url }) existing.streams.add(StreamLink(url, detectFormat(url), ua, drm))
        } else {
            masterChannels[key] = Channel(name, cat, logo, epgId, mutableListOf(StreamLink(url, detectFormat(url), ua, drm)))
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

    private fun saveChannelsToDisk() {
        val arr = JSONArray()
        for (ch in masterChannels.values) {
            val obj = JSONObject().apply {
                put("name", ch.name); put("category", ch.category); put("logo", ch.logo); put("epgId", ch.epgId)
                val sArr = JSONArray()
                for (s in ch.streams) {
cat << 'EOF' >> /opt/iptv-app/app/src/main/java/com/cairotv/player/MainActivity.kt

    private fun showAddPlaylistDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_add_playlist, null)
        val etM3u = view.findViewById<EditText>(R.id.etM3uUrl)
        val etEpg = view.findViewById<EditText>(R.id.etEpgUrl)
        val etHost = view.findViewById<EditText>(R.id.etXtreamHost)
        val etUser = view.findViewById<EditText>(R.id.etXtreamUser)
        val etPass = view.findViewById<EditText>(R.id.etXtreamPass)

        val dialog = AlertDialog.Builder(this)
            .setView(view)
            .setPositiveButton("Import & Merge") { _, _ ->
                val rawUrl = etM3u.text.toString().trim()
                val epgUrl = etEpg.text.toString().trim()
                val host = etHost.text.toString().trim().trimEnd('/')
                val user = etUser.text.toString().trim()
                val pass = etPass.text.toString().trim()
                if (host.isNotEmpty() && user.isNotEmpty()) {
                    importFromUrl("$host/get.php?username=$user&password=$pass&type=m3u_plus&output=ts",
                        epgUrl.ifEmpty { "$host/xmltv.php?username=$user&password=$pass" })
                } else if (rawUrl.isNotEmpty()) {
                    importFromUrl(rawUrl, epgUrl)
                }
            }
            .setNegativeButton("Cancel", null)
            .create()

        view.findViewById<Button>(R.id.btnPickLocalFile).setOnClickListener {
            dialog.dismiss(); pickLocalM3u.launch(arrayOf("*/*"))
        }
        view.findViewById<Button>(R.id.btnClearAll).setOnClickListener {
            masterChannels.clear(); epgMap.clear()
            File(filesDir, "channels_cache.json").delete()
            refreshCategoriesAndList(); dialog.dismiss()
            Toast.makeText(this, "All playlists cleared", Toast.LENGTH_SHORT).show()
        }
        dialog.show()
    }

    private fun detectFormat(u: String): String {
        val l = u.lowercase(Locale.ROOT)
        return when {
            l.startsWith("rtmp://") || l.startsWith("rtmps://") -> "rtmp"
            l.startsWith("rtsp://") -> "rtsp"
            l.contains(".mpd") -> "dash"
            l.contains(".m3u8") -> "hls"
            l.contains(".ts") -> "ts"
            else -> "auto"
        }
    }

    private fun importFromUrl(playlistUrl: String, epgUrl: String) {
        tvGuideEpgDetail.text = "Downloading & merging streams..."
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val lower = playlistUrl.lowercase(Locale.ROOT)
                if (lower.startsWith("rtmp") || lower.startsWith("rtsp") || lower.contains(".mpd") || lower.contains(".ts")) {
                    val name = Uri.parse(playlistUrl).lastPathSegment ?: "Direct Stream"
                    addStreamToChannel(name, "Direct Streams", "", "", playlistUrl, "", "")
                } else {
                    val conn = URL(playlistUrl).openConnection() as HttpURLConnection
                    conn.setRequestProperty("User-Agent", "VLC/3.0.18 LibVLC/3.0.18")
                    conn.connectTimeout = 10000; conn.readTimeout = 15000
                    conn.inputStream.use { parseM3UStream(it) }
                }
                saveChannelsToDisk()
                if (epgUrl.isNotEmpty()) {
                    withContext(Dispatchers.Main) { tvGuideEpgDetail.text = "Loading XMLTV EPG guide..." }
                    parseXmltvFromUrl(epgUrl)
                }
                withContext(Dispatchers.Main) {
                    refreshCategoriesAndList()
                    tvGuideEpgDetail.text = "Loaded ${masterChannels.size} load-balanced channels"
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
                    tvGuideEpgDetail.text = "Loaded ${masterChannels.size} channels from file"
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { tvGuideEpgDetail.text = "File error: ${e.message}" }
            }
        }
    }

    private fun parseM3UStream(input: InputStream) {
        val reader = BufferedReader(InputStreamReader(input))
        val reLogo = Regex("""tvg-logo="([^"]*)"""")
        val reGroup = Regex("""group-title="([^"]*)"""")
        val reId = Regex("""tvg-id="([^"]*)"""")
        var curName = ""; var curLogo = ""; var curCat = "General"; var curEpg = ""; var curUA = ""; var curDRM = ""

        reader.forEachLine { raw ->
            val line = raw.trim()
            if (line.isEmpty()) return@forEachLine
            when {
                line.startsWith("#EXTINF:") -> {
                    curLogo = reLogo.find(line)?.groupValues?.get(1) ?: ""
                    curCat = reGroup.find(line)?.groupValues?.get(1)?.ifBlank { "General" } ?: "General"
                    curEpg = reId.find(line)?.groupValues?.get(1) ?: ""
                    val comma = line.lastIndexOf(',')
                    if (comma != -1 && comma + 1 < line.length) curName = line.substring(comma + 1).trim()
                }
                line.startsWith("#EXTVLCOPT:http-user-agent=") -> curUA = line.removePrefix("#EXTVLCOPT:http-user-agent=")
                line.startsWith("#KODIPROP:inputstream.adaptive.license_key=") -> curDRM = line.removePrefix("#KODIPROP:inputstream.adaptive.license_key=")
                !line.startsWith("#") -> {
                    val finalName = curName.ifBlank { "Channel ${masterChannels.size + 1}" }
                    addStreamToChannel(finalName, curCat, curLogo, curEpg, line, curUA, curDRM)
                    curName = ""; curLogo = ""; curCat = "General"; curEpg = ""; curUA = ""; curDRM = ""
                }
            }
        }
    }

    private fun addStreamToChannel(name: String, cat: String, logo: String, epgId: String, url: String, ua: String, drm: String) {
        val key = name.lowercase(Locale.ROOT).trim()
        val existing = masterChannels[key]
        if (existing != null) {
            if (existing.logo.isBlank() && logo.isNotBlank()) existing.logo = logo
            if (existing.epgId.isBlank() && epgId.isNotBlank()) existing.epgId = epgId
            if (existing.streams.none { it.url == url }) existing.streams.add(StreamLink(url, detectFormat(url), ua, drm))
        } else {
            masterChannels[key] = Channel(name, cat, logo, epgId, mutableListOf(StreamLink(url, detectFormat(url), ua, drm)))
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

    private fun saveChannelsToDisk() {
        val arr = JSONArray()
        for (ch in masterChannels.values) {
            val obj = JSONObject().apply {
                put("name", ch.name); put("category", ch.category); put("logo", ch.logo); put("epgId", ch.epgId)
                val sArr = JSONArray()
                for (s in ch.streams) {

cat << 'EOF' >> /opt/iptv-app/app/src/main/java/com/cairotv/player/MainActivity.kt

    private fun refreshCategoriesAndList() {
        val cats = mutableListOf("★ Favorites", "All")
        cats.addAll(masterChannels.values.map { it.category }.distinct().sorted())
        rvCategories.adapter = CategoryAdapter(cats)
        applyFilter(selectedCategory, etSearch.text.toString())
    }

    private fun applyFilter(category: String, query: String) {
        selectedCategory = category
        val favs = getFavorites()
        val q = query.lowercase(Locale.ROOT).trim()
        visibleChannels = masterChannels.values.filter { ch ->
            val catMatch = when (category) {
                "All" -> true
                "★ Favorites" -> favs.contains(ch.name)
                else -> ch.category == category
            }
            catMatch && (q.isEmpty() || ch.name.lowercase(Locale.ROOT).contains(q))
        }
        rvChannels.adapter = ChannelAdapter(visibleChannels)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (guideOverlay.visibility != View.VISIBLE) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_LEFT -> {
                    guideOverlay.visibility = View.VISIBLE
                    bottomOsd.visibility = View.GONE
                    rvChannels.requestFocus()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> { zapChannel(-1); return true }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> { zapChannel(1); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { tryNextStream("Backup switch"); return true }
            }
        } else if (keyCode == KeyEvent.KEYCODE_BACK && visibleChannels.isNotEmpty() && currentChannelIndex >= 0) {
            guideOverlay.visibility = View.GONE
            showOsdBanner("Live")
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun zapChannel(delta: Int) {
        if (visibleChannels.isEmpty()) return
        currentChannelIndex = (currentChannelIndex + delta + visibleChannels.size) % visibleChannels.size
        currentStreamIndex = 0
        playCurrentStream()
    }

    private fun getFavorites(): MutableSet<String> =
        getSharedPreferences("cairotv_prefs", Context.MODE_PRIVATE)
            .getStringSet("favorites", emptySet())?.toMutableSet() ?: mutableSetOf()

    private fun toggleFavorite(channelName: String) {
        val favs = getFavorites()
        val added = if (favs.contains(channelName)) { favs.remove(channelName); false } else { favs.add(channelName); true }
        getSharedPreferences("cairotv_prefs", Context.MODE_PRIVATE).edit().putStringSet("favorites", favs).apply()
        Toast.makeText(this, if (added) "★ Added to Favorites" else "Removed from Favorites", Toast.LENGTH_SHORT).show()
        applyFilter(selectedCategory, etSearch.text.toString())
    }

    private fun initEngines() {
        val rf = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            .setEnableDecoderFallback(true)
        val lc = DefaultLoadControl.Builder().setBufferDurationsMs(2500, 15000, 1500, 2500).build()
        exoPlayer = ExoPlayer.Builder(this, rf).setLoadControl(lc).build().apply {
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_READY) { cancelWatchdog(); showOsdBanner("ExoPlayer") }
                }
                override fun onPlayerError(error: PlaybackException) {
                    cancelWatchdog()
                    val ch = visibleChannels.getOrNull(currentChannelIndex)
                    if (engineMode == 0 && ch != null) playWithVLC(ch.streams.getOrNull(currentStreamIndex))
                    else tryNextStream("Exo Error")
                }
            })
        }
        exoPlayerView.player = exoPlayer

        try {
            libVLC = LibVLC(this, arrayListOf("--network-caching=2000", "--rtsp-tcp", "--drop-late-frames", "--skip-frames"))
            vlcPlayer = org.videolan.libvlc.MediaPlayer(libVLC).apply {
                attachViews(vlcVideoLayout, null, false, false)
                setEventListener { ev ->
                    if (ev.type == org.videolan.libvlc.MediaPlayer.Event.Playing) {
                        cancelWatchdog(); runOnUiThread { showOsdBanner("LibVLC") }
                    } else if (ev.type == org.videolan.libvlc.MediaPlayer.Event.EncounteredError) {
                        cancelWatchdog(); runOnUiThread { tryNextStream("VLC Error") }
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun tryNextStream(reason: String) {
        val ch = visibleChannels.getOrNull(currentChannelIndex) ?: return
        if (ch.streams.isEmpty()) return
        currentStreamIndex = (currentStreamIndex + 1) % ch.streams.size
        showOsdBanner("$reason -> Server ${currentStreamIndex + 1}")
        playCurrentStream()
    }

    private fun playCurrentStream() {
        val ch = visibleChannels.getOrNull(currentChannelIndex) ?: return
        val stream = ch.streams.getOrNull(currentStreamIndex) ?: return
        stopAllPlayback(); startWatchdog(); updateGuideHeader(ch)
        val useVlc = when (engineMode) {
            1 -> false
            2 -> true
            else -> stream.format == "rtmp" || stream.url.startsWith("rtmp", true)
        }
        if (useVlc) playWithVLC(stream) else playWithExo(stream)
    }

    private fun playWithExo(stream: StreamLink) {
        vlcVideoLayout.visibility = View.GONE
        exoPlayerView.visibility = View.VISIBLE
        showOsdBanner("Connecting Exo...")
        try {
            val httpFactory = DefaultHttpDataSource.Factory()
                .setUserAgent(stream.userAgent.ifBlank { "CairoTV/2.0 (Linux; Android)" })
                .setConnectTimeoutMs(5000).setReadTimeoutMs(5000).setAllowCrossProtocolRedirects(true)
            val mb = MediaItem.Builder().setUri(Uri.parse(stream.url))
            if (stream.drmKey.contains(":")) mb.setDrmConfiguration(MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID).build())
            exoPlayer?.setMediaSource(DefaultMediaSourceFactory(this).setDataSourceFactory(httpFactory).createMediaSource(mb.build()))
            exoPlayer?.prepare(); exoPlayer?.playWhenReady = true
        } catch (_: Exception) { playWithVLC(stream) }
    }

    private fun playWithVLC(stream: StreamLink?) {
        if (stream == null || libVLC == null || vlcPlayer == null) { tryNextStream("Engine unavailable"); return }
        exoPlayer?.stop(); exoPlayerView.visibility = View.GONE; vlcVideoLayout.visibility = View.VISIBLE
        showOsdBanner("Connecting VLC...")
        try {
            val media = Media(libVLC, Uri.parse(stream.url)).apply {
                setHWDecoderEnabled(true, false)
                if (stream.userAgent.isNotBlank()) addOption(":http-user-agent=${stream.userAgent}")
            }
            vlcPlayer?.media = media; media.release(); vlcPlayer?.play()
        } catch (_: Exception) { tryNextStream("VLC Error") }
    }

    private fun getNowAndNext(ch: Channel): Triple<EpgEntry?, EpgEntry?, Int> {
        val entries = epgMap[ch.epgId.ifBlank { ch.name }.lowercase(Locale.ROOT)] ?: return Triple(null, null, 0)
        val now = System.currentTimeMillis() / 1000L
        val cur = entries.firstOrNull { it.start <= now && it.stop > now }
        val nxt = entries.firstOrNull { it.start >= now }
        val pct = if (cur != null && cur.stop > cur.start) {
            (((now - cur.start).toFloat() / (cur.stop - cur.start).toFloat()) * 100).toInt().coerceIn(0, 100)
        } else 0
        return Triple(cur, nxt, pct)
    }

    private fun formatTime(unixSec: Long): String =
        if (unixSec <= 0) "" else SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(unixSec * 1000L))

    private fun updateGuideHeader(ch: Channel) {
        tvGuideTitle.text = ch.name
        val (nowEpg, nextEpg, _) = getNowAndNext(ch)
        val nowStr = if (nowEpg != null) "NOW (${formatTime(nowEpg.start)}-${formatTime(nowEpg.stop)}): ${nowEpg.title}" else "${ch.category} • ${ch.streams.size} server(s)"
        tvGuideEpgDetail.text = if (nextEpg != null) "$nowStr  |  NEXT: ${nextEpg.title}" else nowStr
    }

    private fun showOsdBanner(engineLabel: String) {
        val ch = visibleChannels.getOrNull(currentChannelIndex) ?: return
        val stream = ch.streams.getOrNull(currentStreamIndex)
        val (nowEpg, nextEpg, pct) = getNowAndNext(ch)
        tvOsdChannel.text = "${currentChannelIndex + 1}. ${ch.name}"
        tvOsdServer.text = "Server ${currentStreamIndex + 1}/${ch.streams.size} [${stream?.format?.uppercase() ?: ""}] • $engineLabel"
        tvOsdNow.text = if (nowEpg != null) "NOW: ${nowEpg.title} (${formatTime(nowEpg.start)} - ${formatTime(nowEpg.stop)})" else "Live Stream"
        tvOsdNext.text = if (nextEpg != null) "NEXT: ${nextEpg.title}" else ""
        pbOsd.progress = pct
        if (guideOverlay.visibility != View.VISIBLE) {
            bottomOsd.visibility = View.VISIBLE
            hideOsdRunnable?.let { uiHandler.removeCallbacks(it) }
            hideOsdRunnable = Runnable { bottomOsd.visibility = View.GONE }
            uiHandler.postDelayed(hideOsdRunnable!!, 4500)
        }
    }

    private fun stopAllPlayback() {
        cancelWatchdog()
        try { exoPlayer?.stop() } catch (_: Exception) {}
        try { vlcPlayer?.stop() } catch (_: Exception) {}
    }

    private fun startWatchdog() {
        cancelWatchdog()
        watchdogRunnable = Runnable { tryNextStream("Timeout (6s)") }
        uiHandler.postDelayed(watchdogRunnable!!, 6000)
    }

cat << 'EOF' >> /opt/iptv-app/app/src/main/java/com/cairotv/player/MainActivity.kt

    private fun refreshCategoriesAndList() {
        val cats = mutableListOf("★ Favorites", "All")
        cats.addAll(masterChannels.values.map { it.category }.distinct().sorted())
        rvCategories.adapter = CategoryAdapter(cats)
        applyFilter(selectedCategory, etSearch.text.toString())
    }

    private fun applyFilter(category: String, query: String) {
        selectedCategory = category
        val favs = getFavorites()
        val q = query.lowercase(Locale.ROOT).trim()
        visibleChannels = masterChannels.values.filter { ch ->
            val catMatch = when (category) {
                "All" -> true
                "★ Favorites" -> favs.contains(ch.name)
                else -> ch.category == category
            }
            catMatch && (q.isEmpty() || ch.name.lowercase(Locale.ROOT).contains(q))
        }
        rvChannels.adapter = ChannelAdapter(visibleChannels)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (guideOverlay.visibility != View.VISIBLE) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_LEFT -> {
                    guideOverlay.visibility = View.VISIBLE
                    bottomOsd.visibility = View.GONE
                    rvChannels.requestFocus()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> { zapChannel(-1); return true }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> { zapChannel(1); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { tryNextStream("Backup switch"); return true }
            }
        } else if (keyCode == KeyEvent.KEYCODE_BACK && visibleChannels.isNotEmpty() && currentChannelIndex >= 0) {
            guideOverlay.visibility = View.GONE
            showOsdBanner("Live")
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun zapChannel(delta: Int) {
        if (visibleChannels.isEmpty()) return
        currentChannelIndex = (currentChannelIndex + delta + visibleChannels.size) % visibleChannels.size
        currentStreamIndex = 0
        playCurrentStream()
    }

    private fun getFavorites(): MutableSet<String> =
        getSharedPreferences("cairotv_prefs", Context.MODE_PRIVATE)
            .getStringSet("favorites", emptySet())?.toMutableSet() ?: mutableSetOf()

    private fun toggleFavorite(channelName: String) {
        val favs = getFavorites()
        val added = if (favs.contains(channelName)) { favs.remove(channelName); false } else { favs.add(channelName); true }
        getSharedPreferences("cairotv_prefs", Context.MODE_PRIVATE).edit().putStringSet("favorites", favs).apply()
        Toast.makeText(this, if (added) "★ Added to Favorites" else "Removed from Favorites", Toast.LENGTH_SHORT).show()
        applyFilter(selectedCategory, etSearch.text.toString())
    }

    private fun initEngines() {
        val rf = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            .setEnableDecoderFallback(true)
        val lc = DefaultLoadControl.Builder().setBufferDurationsMs(2500, 15000, 1500, 2500).build()
        exoPlayer = ExoPlayer.Builder(this, rf).setLoadControl(lc).build().apply {
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_READY) { cancelWatchdog(); showOsdBanner("ExoPlayer") }
                }
                override fun onPlayerError(error: PlaybackException) {
                    cancelWatchdog()
                    val ch = visibleChannels.getOrNull(currentChannelIndex)
                    if (engineMode == 0 && ch != null) playWithVLC(ch.streams.getOrNull(currentStreamIndex))
                    else tryNextStream("Exo Error")
                }
            })
        }
        exoPlayerView.player = exoPlayer

        try {
            libVLC = LibVLC(this, arrayListOf("--network-caching=2000", "--rtsp-tcp", "--drop-late-frames", "--skip-frames"))
            vlcPlayer = org.videolan.libvlc.MediaPlayer(libVLC).apply {
                attachViews(vlcVideoLayout, null, false, false)
                setEventListener { ev ->
                    if (ev.type == org.videolan.libvlc.MediaPlayer.Event.Playing) {
                        cancelWatchdog(); runOnUiThread { showOsdBanner("LibVLC") }
                    } else if (ev.type == org.videolan.libvlc.MediaPlayer.Event.EncounteredError) {
                        cancelWatchdog(); runOnUiThread { tryNextStream("VLC Error") }
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun tryNextStream(reason: String) {
        val ch = visibleChannels.getOrNull(currentChannelIndex) ?: return
        if (ch.streams.isEmpty()) return
        currentStreamIndex = (currentStreamIndex + 1) % ch.streams.size
        showOsdBanner("$reason -> Server ${currentStreamIndex + 1}")
        playCurrentStream()
    }

    private fun playCurrentStream() {
        val ch = visibleChannels.getOrNull(currentChannelIndex) ?: return
        val stream = ch.streams.getOrNull(currentStreamIndex) ?: return
        stopAllPlayback(); startWatchdog(); updateGuideHeader(ch)
        val useVlc = when (engineMode) {
            1 -> false
            2 -> true
            else -> stream.format == "rtmp" || stream.url.startsWith("rtmp", true)
        }
        if (useVlc) playWithVLC(stream) else playWithExo(stream)
    }

    private fun playWithExo(stream: StreamLink) {
        vlcVideoLayout.visibility = View.GONE
        exoPlayerView.visibility = View.VISIBLE
        showOsdBanner("Connecting Exo...")
        try {
            val httpFactory = DefaultHttpDataSource.Factory()
                .setUserAgent(stream.userAgent.ifBlank { "CairoTV/2.0 (Linux; Android)" })
                .setConnectTimeoutMs(5000).setReadTimeoutMs(5000).setAllowCrossProtocolRedirects(true)
            val mb = MediaItem.Builder().setUri(Uri.parse(stream.url))
            if (stream.drmKey.contains(":")) mb.setDrmConfiguration(MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID).build())
            exoPlayer?.setMediaSource(DefaultMediaSourceFactory(this).setDataSourceFactory(httpFactory).createMediaSource(mb.build()))
            exoPlayer?.prepare(); exoPlayer?.playWhenReady = true
        } catch (_: Exception) { playWithVLC(stream) }
    }

    private fun playWithVLC(stream: StreamLink?) {
        if (stream == null || libVLC == null || vlcPlayer == null) { tryNextStream("Engine unavailable"); return }
        exoPlayer?.stop(); exoPlayerView.visibility = View.GONE; vlcVideoLayout.visibility = View.VISIBLE
        showOsdBanner("Connecting VLC...")
        try {
            val media = Media(libVLC, Uri.parse(stream.url)).apply {
                setHWDecoderEnabled(true, false)
                if (stream.userAgent.isNotBlank()) addOption(":http-user-agent=${stream.userAgent}")
            }
            vlcPlayer?.media = media; media.release(); vlcPlayer?.play()
        } catch (_: Exception) { tryNextStream("VLC Error") }
    }

    private fun getNowAndNext(ch: Channel): Triple<EpgEntry?, EpgEntry?, Int> {
        val entries = epgMap[ch.epgId.ifBlank { ch.name }.lowercase(Locale.ROOT)] ?: return Triple(null, null, 0)
        val now = System.currentTimeMillis() / 1000L
        val cur = entries.firstOrNull { it.start <= now && it.stop > now }
        val nxt = entries.firstOrNull { it.start >= now }
        val pct = if (cur != null && cur.stop > cur.start) {
            (((now - cur.start).toFloat() / (cur.stop - cur.start).toFloat()) * 100).toInt().coerceIn(0, 100)
        } else 0
        return Triple(cur, nxt, pct)
    }

    private fun formatTime(unixSec: Long): String =
        if (unixSec <= 0) "" else SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(unixSec * 1000L))

    private fun updateGuideHeader(ch: Channel) {
        tvGuideTitle.text = ch.name
        val (nowEpg, nextEpg, _) = getNowAndNext(ch)
        val nowStr = if (nowEpg != null) "NOW (${formatTime(nowEpg.start)}-${formatTime(nowEpg.stop)}): ${nowEpg.title}" else "${ch.category} • ${ch.streams.size} server(s)"
        tvGuideEpgDetail.text = if (nextEpg != null) "$nowStr  |  NEXT: ${nextEpg.title}" else nowStr
    }

    private fun showOsdBanner(engineLabel: String) {
        val ch = visibleChannels.getOrNull(currentChannelIndex) ?: return
        val stream = ch.streams.getOrNull(currentStreamIndex)
        val (nowEpg, nextEpg, pct) = getNowAndNext(ch)
        tvOsdChannel.text = "${currentChannelIndex + 1}. ${ch.name}"
        tvOsdServer.text = "Server ${currentStreamIndex + 1}/${ch.streams.size} [${stream?.format?.uppercase() ?: ""}] • $engineLabel"
        tvOsdNow.text = if (nowEpg != null) "NOW: ${nowEpg.title} (${formatTime(nowEpg.start)} - ${formatTime(nowEpg.stop)})" else "Live Stream"
        tvOsdNext.text = if (nextEpg != null) "NEXT: ${nextEpg.title}" else ""
        pbOsd.progress = pct
        if (guideOverlay.visibility != View.VISIBLE) {
            bottomOsd.visibility = View.VISIBLE
            hideOsdRunnable?.let { uiHandler.removeCallbacks(it) }
            hideOsdRunnable = Runnable { bottomOsd.visibility = View.GONE }
            uiHandler.postDelayed(hideOsdRunnable!!, 4500)
        }
    }

    private fun stopAllPlayback() {
        cancelWatchdog()
        try { exoPlayer?.stop() } catch (_: Exception) {}
        try { vlcPlayer?.stop() } catch (_: Exception) {}
    }

    private fun startWatchdog() {
        cancelWatchdog()
        watchdogRunnable = Runnable { tryNextStream("Timeout (6s)") }
        uiHandler.postDelayed(watchdogRunnable!!, 6000)
    }

cat << 'EOF' >> /opt/iptv-app/app/src/main/java/com/cairotv/player/MainActivity.kt

    private fun refreshCategoriesAndList() {
        val cats = mutableListOf("★ Favorites", "All")
        cats.addAll(masterChannels.values.map { it.category }.distinct().sorted())
        rvCategories.adapter = CategoryAdapter(cats)
        applyFilter(selectedCategory, etSearch.text.toString())
    }

    private fun applyFilter(category: String, query: String) {
        selectedCategory = category
        val favs = getFavorites()
        val q = query.lowercase(Locale.ROOT).trim()
        visibleChannels = masterChannels.values.filter { ch ->
            val catMatch = when (category) {
                "All" -> true
                "★ Favorites" -> favs.contains(ch.name)
                else -> ch.category == category
            }
            catMatch && (q.isEmpty() || ch.name.lowercase(Locale.ROOT).contains(q))
        }
        rvChannels.adapter = ChannelAdapter(visibleChannels)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (guideOverlay.visibility != View.VISIBLE) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_LEFT -> {
                    guideOverlay.visibility = View.VISIBLE
                    bottomOsd.visibility = View.GONE
                    rvChannels.requestFocus()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> { zapChannel(-1); return true }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> { zapChannel(1); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { tryNextStream("Backup switch"); return true }
            }
        } else if (keyCode == KeyEvent.KEYCODE_BACK && visibleChannels.isNotEmpty() && currentChannelIndex >= 0) {
            guideOverlay.visibility = View.GONE
            showOsdBanner("Live")
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun zapChannel(delta: Int) {
        if (visibleChannels.isEmpty()) return
        currentChannelIndex = (currentChannelIndex + delta + visibleChannels.size) % visibleChannels.size
        currentStreamIndex = 0
        playCurrentStream()
    }

    private fun getFavorites(): MutableSet<String> =
        getSharedPreferences("cairotv_prefs", Context.MODE_PRIVATE)
            .getStringSet("favorites", emptySet())?.toMutableSet() ?: mutableSetOf()

    private fun toggleFavorite(channelName: String) {
        val favs = getFavorites()
        val added = if (favs.contains(channelName)) { favs.remove(channelName); false } else { favs.add(channelName); true }
        getSharedPreferences("cairotv_prefs", Context.MODE_PRIVATE).edit().putStringSet("favorites", favs).apply()
        Toast.makeText(this, if (added) "★ Added to Favorites" else "Removed from Favorites", Toast.LENGTH_SHORT).show()
        applyFilter(selectedCategory, etSearch.text.toString())
    }

    private fun initEngines() {
        val rf = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            .setEnableDecoderFallback(true)
        val lc = DefaultLoadControl.Builder().setBufferDurationsMs(2500, 15000, 1500, 2500).build()
        exoPlayer = ExoPlayer.Builder(this, rf).setLoadControl(lc).build().apply {
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_READY) { cancelWatchdog(); showOsdBanner("ExoPlayer") }
                }
                override fun onPlayerError(error: PlaybackException) {
                    cancelWatchdog()
                    val ch = visibleChannels.getOrNull(currentChannelIndex)
                    if (engineMode == 0 && ch != null) playWithVLC(ch.streams.getOrNull(currentStreamIndex))
                    else tryNextStream("Exo Error")
                }
            })
        }
        exoPlayerView.player = exoPlayer

        try {
            libVLC = LibVLC(this, arrayListOf("--network-caching=2000", "--rtsp-tcp", "--drop-late-frames", "--skip-frames"))
            vlcPlayer = org.videolan.libvlc.MediaPlayer(libVLC).apply {
                attachViews(vlcVideoLayout, null, false, false)
                setEventListener { ev ->
                    if (ev.type == org.videolan.libvlc.MediaPlayer.Event.Playing) {
                        cancelWatchdog(); runOnUiThread { showOsdBanner("LibVLC") }
                    } else if (ev.type == org.videolan.libvlc.MediaPlayer.Event.EncounteredError) {
                        cancelWatchdog(); runOnUiThread { tryNextStream("VLC Error") }
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun tryNextStream(reason: String) {
        val ch = visibleChannels.getOrNull(currentChannelIndex) ?: return
        if (ch.streams.isEmpty()) return
        currentStreamIndex = (currentStreamIndex + 1) % ch.streams.size
        showOsdBanner("$reason -> Server ${currentStreamIndex + 1}")
        playCurrentStream()
    }

    private fun playCurrentStream() {
        val ch = visibleChannels.getOrNull(currentChannelIndex) ?: return
        val stream = ch.streams.getOrNull(currentStreamIndex) ?: return
        stopAllPlayback(); startWatchdog(); updateGuideHeader(ch)
        val useVlc = when (engineMode) {
            1 -> false
            2 -> true
            else -> stream.format == "rtmp" || stream.url.startsWith("rtmp", true)
        }
        if (useVlc) playWithVLC(stream) else playWithExo(stream)
    }

    private fun playWithExo(stream: StreamLink) {
        vlcVideoLayout.visibility = View.GONE
        exoPlayerView.visibility = View.VISIBLE
        showOsdBanner("Connecting Exo...")
        try {
            val httpFactory = DefaultHttpDataSource.Factory()
                .setUserAgent(stream.userAgent.ifBlank { "CairoTV/2.0 (Linux; Android)" })
                .setConnectTimeoutMs(5000).setReadTimeoutMs(5000).setAllowCrossProtocolRedirects(true)
            val mb = MediaItem.Builder().setUri(Uri.parse(stream.url))
            if (stream.drmKey.contains(":")) mb.setDrmConfiguration(MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID).build())
            exoPlayer?.setMediaSource(DefaultMediaSourceFactory(this).setDataSourceFactory(httpFactory).createMediaSource(mb.build()))
            exoPlayer?.prepare(); exoPlayer?.playWhenReady = true
        } catch (_: Exception) { playWithVLC(stream) }
    }

    private fun playWithVLC(stream: StreamLink?) {
        if (stream == null || libVLC == null || vlcPlayer == null) { tryNextStream("Engine unavailable"); return }
        exoPlayer?.stop(); exoPlayerView.visibility = View.GONE; vlcVideoLayout.visibility = View.VISIBLE
        showOsdBanner("Connecting VLC...")
        try {
            val media = Media(libVLC, Uri.parse(stream.url)).apply {
                setHWDecoderEnabled(true, false)
                if (stream.userAgent.isNotBlank()) addOption(":http-user-agent=${stream.userAgent}")
            }
            vlcPlayer?.media = media; media.release(); vlcPlayer?.play()
        } catch (_: Exception) { tryNextStream("VLC Error") }
    }

    private fun getNowAndNext(ch: Channel): Triple<EpgEntry?, EpgEntry?, Int> {
        val entries = epgMap[ch.epgId.ifBlank { ch.name }.lowercase(Locale.ROOT)] ?: return Triple(null, null, 0)
        val now = System.currentTimeMillis() / 1000L
        val cur = entries.firstOrNull { it.start <= now && it.stop > now }
        val nxt = entries.firstOrNull { it.start >= now }
        val pct = if (cur != null && cur.stop > cur.start) {
            (((now - cur.start).toFloat() / (cur.stop - cur.start).toFloat()) * 100).toInt().coerceIn(0, 100)
        } else 0
        return Triple(cur, nxt, pct)
    }

    private fun formatTime(unixSec: Long): String =
        if (unixSec <= 0) "" else SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(unixSec * 1000L))

    private fun updateGuideHeader(ch: Channel) {
        tvGuideTitle.text = ch.name
        val (nowEpg, nextEpg, _) = getNowAndNext(ch)
        val nowStr = if (nowEpg != null) "NOW (${formatTime(nowEpg.start)}-${formatTime(nowEpg.stop)}): ${nowEpg.title}" else "${ch.category} • ${ch.streams.size} server(s)"
        tvGuideEpgDetail.text = if (nextEpg != null) "$nowStr  |  NEXT: ${nextEpg.title}" else nowStr
    }

    private fun showOsdBanner(engineLabel: String) {
        val ch = visibleChannels.getOrNull(currentChannelIndex) ?: return
        val stream = ch.streams.getOrNull(currentStreamIndex)
        val (nowEpg, nextEpg, pct) = getNowAndNext(ch)
        tvOsdChannel.text = "${currentChannelIndex + 1}. ${ch.name}"
        tvOsdServer.text = "Server ${currentStreamIndex + 1}/${ch.streams.size} [${stream?.format?.uppercase() ?: ""}] • $engineLabel"
        tvOsdNow.text = if (nowEpg != null) "NOW: ${nowEpg.title} (${formatTime(nowEpg.start)} - ${formatTime(nowEpg.stop)})" else "Live Stream"
        tvOsdNext.text = if (nextEpg != null) "NEXT: ${nextEpg.title}" else ""
        pbOsd.progress = pct
        if (guideOverlay.visibility != View.VISIBLE) {
            bottomOsd.visibility = View.VISIBLE
            hideOsdRunnable?.let { uiHandler.removeCallbacks(it) }
            hideOsdRunnable = Runnable { bottomOsd.visibility = View.GONE }
            uiHandler.postDelayed(hideOsdRunnable!!, 4500)
        }
    }

    private fun stopAllPlayback() {
        cancelWatchdog()
        try { exoPlayer?.stop() } catch (_: Exception) {}
        try { vlcPlayer?.stop() } catch (_: Exception) {}
    }

    private fun startWatchdog() {
        cancelWatchdog()
        watchdogRunnable = Runnable { tryNextStream("Timeout (6s)") }
        uiHandler.postDelayed(watchdogRunnable!!, 6000)
    }


      }
    }

    private fun stopAllPlayback() {
        cancelWatchdog()
        try { exoPlayer?.stop() } catch (_: Exception) {}
        try { vlcPlayer?.stop() } catch (_: Exception) {}
    }

    private fun startWatchdog() {
        cancelWatchdog()
        watchdogRunnable = Runnable { tryNextStream("Timeout (6s)") }
        uiHandler.postDelayed(watchdogRunnable!!, 6000)
    }

>    private fun cancelWatchdog() {
        watchdogRunnable?.let { uiHandler.removeCallbacks(it) }
    }

    inner class CategoryAdapter(private val cats: List<String>) : RecyclerView.Adapter<CategoryAdapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tv: TextView = v.findViewById(R.id.tvCategoryName)
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_category, parent, false))
        override fun onBindViewHolder(holder: VH, position: Int) {
            val c = cats[position]
            holder.tv.text = c
            holder.itemView.setOnClickListener { applyFilter(c, etSearch.text.toString()) }
        }
        override fun getItemCount() = cats.size
    }

    inner class ChannelAdapter(private val items: List<Channel>) : RecyclerView.Adapter<ChannelAdapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tvNumber: TextView = v.findViewById(R.id.tvNumber)
            val ivLogo: ImageView = v.findViewById(R.id.ivLogo)
            val tvName: TextView = v.findViewById(R.id.tvName)
            val tvServers: TextView = v.findViewById(R.id.tvServers)
            val tvNowEpg: TextView = v.findViewById(R.id.tvNowEpg)
            val pbChannelEpg: ProgressBar = v.findViewById(R.id.pbChannelEpg)
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_channel, parent, false))
        override fun onBindViewHolder(holder: VH, position: Int) {
            val ch = items[position]
            val isFav = getFavorites().contains(ch.name)
            val (nowEpg, _, pct) = getNowAndNext(ch)
            holder.tvNumber.text = "${position + 1}"
            holder.tvName.text = if (isFav) "★ ${ch.name}" else ch.name
            holder.tvServers.text = "${ch.streams.size} srv"
            holder.tvNowEpg.text = if (nowEpg != null) "${formatTime(nowEpg.start)} ${nowEpg.title}" else ch.category
            holder.pbChannelEpg.progress = pct
            if (ch.logo.isNotBlank()) holder.ivLogo.load(ch.logo, lowRamImageLoader) else holder.ivLogo.setImageDrawable(null)

            holder.itemView.setOnFocusChangeListener { _, hasFocus -> if (hasFocus) updateGuideHeader(ch) }
            holder.itemView.setOnClickListener {
                if (currentChannelIndex == position && guideOverlay.visibility == View.VISIBLE) {
                    guideOverlay.visibility = View.GONE
                    showOsdBanner("Live")
                } else {
                    currentChannelIndex = position
                    currentStreamIndex = 0
                    playCurrentStream()
                }
            }
            holder.itemView.setOnLongClickListener {
                toggleFavorite(ch.name)
                true
            }
        }
        override fun getItemCount() = items.size
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAllPlayback()
        exoPlayer?.release()
        vlcPlayer?.release()
        libVLC?.release()
    }
}
