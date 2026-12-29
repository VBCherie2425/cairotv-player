package com.cairotv.player

import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.*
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
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.util.VLCVideoLayout
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class StreamLink(
    val id: Int,
    val url: String,
    val format: String,
    val status: String,
    val latencyMs: Int,
    val userAgent: String,
    val drmKey: String
)

data class Channel(
    val id: Int,
    val name: String,
    val category: String,
    val logo: String,
    val streams: List<StreamLink>
)

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

    private val serverBaseUrl = "http://23.95.75.140"

    private lateinit var sidebar: LinearLayout
    private lateinit var spinnerCategory: Spinner
    private lateinit var etSearch: EditText
    private lateinit var rvChannels: RecyclerView
    private lateinit var exoPlayerView: PlayerView
    private lateinit var vlcVideoLayout: VLCVideoLayout
    private lateinit var tvStatus: TextView
    private lateinit var btnSwitchEngine: Button

    private var exoPlayer: ExoPlayer? = null
    private var libVLC: LibVLC? = null
    private var vlcPlayer: org.videolan.libvlc.MediaPlayer? = null

    private var currentChannel: Channel? = null
    private var currentStreamIndex = 0
    private var engineMode = 0
    private var isFullscreen = false

    private val watchdogHandler = Handler(Looper.getMainLooper())
    private var watchdogRunnable: Runnable? = null
    private lateinit var lowRamImageLoader: ImageLoader

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        lowRamImageLoader = ImageLoader.Builder(this)
            .memoryCache { MemoryCache.Builder(this).maxSizePercent(0.10).build() }
            .crossfade(false)
            .build()

        sidebar = findViewById(R.id.sidebar)
        spinnerCategory = findViewById(R.id.spinnerCategory)
        etSearch = findViewById(R.id.etSearch)
        rvChannels = findViewById(R.id.rvChannels)
        exoPlayerView = findViewById(R.id.exoPlayerView)
        vlcVideoLayout = findViewById(R.id.vlcVideoLayout)
        tvStatus = findViewById(R.id.tvStatus)
        btnSwitchEngine = findViewById(R.id.btnSwitchEngine)

        rvChannels.layoutManager = LinearLayoutManager(this)

        findViewById<Button>(R.id.btnRefresh).setOnClickListener { loadCategoriesAndChannels() }
        findViewById<Button>(R.id.btnNextBackup).setOnClickListener { tryNextStream("Manual switch") }
        findViewById<Button>(R.id.btnFullscreen).setOnClickListener { toggleFullscreen() }

        btnSwitchEngine.setOnClickListener {
            engineMode = (engineMode + 1) % 3
            btnSwitchEngine.text = when (engineMode) {
                1 -> "Engine: Exo"
                2 -> "Engine: VLC"
                else -> "Engine: Auto"
            }
            playCurrentStream()
        }

        etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                val cat = spinnerCategory.selectedItem?.toString() ?: "All"
                fetchChannels(cat, etSearch.text.toString())
                true
            } else false
        }

        initEngines()
        loadCategoriesAndChannels()
    }

    private fun initEngines() {
        val renderersFactory = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            .setEnableDecoderFallback(true)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(2500, 15000, 1500, 2500)
            .build()

        exoPlayer = ExoPlayer.Builder(this, renderersFactory)
            .setLoadControl(loadControl)
            .build().apply {
                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_READY) {
                            cancelWatchdog()
                            updateStatus("Playing (ExoPlayer)")
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        cancelWatchdog()
                        if (engineMode == 0) {
                            playWithVLC(currentChannel?.streams?.getOrNull(currentStreamIndex))
                        } else {
                            tryNextStream("Exo Error: ${error.errorCodeName}")
                        }
                    }
                })
            }
        exoPlayerView.player = exoPlayer

        try {
            val vlcArgs = arrayListOf("--network-caching=2000", "--rtsp-tcp", "--drop-late-frames", "--skip-frames")
            libVLC = LibVLC(this, vlcArgs)
            vlcPlayer = org.videolan.libvlc.MediaPlayer(libVLC).apply {
                attachViews(vlcVideoLayout, null, false, false)
                setEventListener { event ->
                    when (event.type) {
                        org.videolan.libvlc.MediaPlayer.Event.Playing -> {
                            cancelWatchdog()
                            runOnUiThread { updateStatus("Playing (LibVLC)") }
                        }
                        org.videolan.libvlc.MediaPlayer.Event.EncounteredError -> {
                            cancelWatchdog()
                            runOnUiThread { tryNextStream("VLC Stream Error") }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun startChannel(channel: Channel) {
        if (channel.streams.isEmpty()) {
            tvStatus.text = "${channel.name}: No links available"
            return
        }
        currentChannel = channel
        currentStreamIndex = 0
        playCurrentStream()
    }

    private fun tryNextStream(reason: String) {
        val ch = currentChannel ?: return
        if (ch.streams.isEmpty()) return
        currentStreamIndex = (currentStreamIndex + 1) % ch.streams.size
        tvStatus.text = "${ch.name}: $reason -> Switching to Server ${currentStreamIndex + 1}/${ch.streams.size}..."
        playCurrentStream()
    }

    private fun playCurrentStream() {
        val ch = currentChannel ?: return
        val stream = ch.streams.getOrNull(currentStreamIndex) ?: return

        stopAllPlayback()
        startWatchdog()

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
        updateStatus("Connecting ExoPlayer...")

        try {
            val ua = stream.userAgent.ifBlank { "CairoTV/1.0 (Linux; Android)" }
            val httpFactory = DefaultHttpDataSource.Factory()
                .setUserAgent(ua)
                .setConnectTimeoutMs(5000)
                .setReadTimeoutMs(5000)
                .setAllowCrossProtocolRedirects(true)

            val mediaItemBuilder = MediaItem.Builder().setUri(Uri.parse(stream.url))
            if (stream.drmKey.contains(":")) {
                val parts = stream.drmKey.split(":")
                if (parts.size == 2) {
                    mediaItemBuilder.setDrmConfiguration(
                        MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID).build()
                    )
                }
            }

            val sourceFactory = DefaultMediaSourceFactory(this).setDataSourceFactory(httpFactory)
            exoPlayer?.setMediaSource(sourceFactory.createMediaSource(mediaItemBuilder.build()))
            exoPlayer?.prepare()
            exoPlayer?.playWhenReady = true
        } catch (e: Exception) {
            playWithVLC(stream)
        }
    }

    private fun playWithVLC(stream: StreamLink?) {
        if (stream == null || libVLC == null || vlcPlayer == null) {
            tryNextStream("Engine unavailable")
            return
        }
        exoPlayer?.stop()
        exoPlayerView.visibility = View.GONE
        vlcVideoLayout.visibility = View.VISIBLE
        updateStatus("Connecting LibVLC...")

        try {
            val media = Media(libVLC, Uri.parse(stream.url)).apply {
                setHWDecoderEnabled(true, false)
                if (stream.userAgent.isNotBlank()) {
                    addOption(":http-user-agent=${stream.userAgent}")
                }
            }
            vlcPlayer?.media = media
            media.release()
            vlcPlayer?.play()
        } catch (e: Exception) {
            tryNextStream("VLC Init Error")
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
        watchdogHandler.postDelayed(watchdogRunnable!!, 6000)
    }

    private fun cancelWatchdog() {
        watchdogRunnable?.let { watchdogHandler.removeCallbacks(it) }
    }

    private fun updateStatus(state: String) {
        val ch = currentChannel ?: return
        val total = ch.streams.size
        val idx = currentStreamIndex + 1
        val fmt = ch.streams.getOrNull(currentStreamIndex)?.format?.uppercase() ?: ""
        tvStatus.text = "${ch.name} | Server $idx/$total [$fmt] | $state"
    }

    private fun toggleFullscreen() {
        isFullscreen = !isFullscreen
        sidebar.visibility = if (isFullscreen) View.GONE else View.VISIBLE
    }

    private fun loadCategoriesAndChannels() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val jsonStr = URL("$serverBaseUrl/api/v1/categories").readText()
                val arr = JSONArray(jsonStr)
                val cats = (0 until arr.length()).map { arr.getString(it) }
                withContext(Dispatchers.Main) {
                    val adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, cats)
                    spinnerCategory.adapter = adapter
                    spinnerCategory.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                        override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                            fetchChannels(cats[pos], etSearch.text.toString())
                        }
                        override fun onNothingSelected(p: AdapterView<*>?) {}
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    tvStatus.text = "VPS Connection Error: ${e.message}"
                }
            }
        }
    }

    private fun fetchChannels(category: String, query: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val encCat = URLEncoder.encode(category, "UTF-8")
                val encQ = URLEncoder.encode(query, "UTF-8")
                val conn = URL("$serverBaseUrl/api/v1/channels?category=$encCat&q=$encQ").openConnection() as HttpURLConnection
                conn.connectTimeout = 5000
                val text = conn.inputStream.bufferedReader().readText()
                val arr = JSONArray(text)
                val list = mutableListOf<Channel>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val sArr = obj.optJSONArray("streams") ?: JSONArray()
                    val streams = mutableListOf<StreamLink>()
                    for (j in 0 until sArr.length()) {
                        val sObj = sArr.getJSONObject(j)
                        streams.add(
                            StreamLink(
                                id = sObj.optInt("id"),
                                url = sObj.optString("url"),
                                format = sObj.optString("format"),
                                status = sObj.optString("status"),
                                latencyMs = sObj.optInt("latency_ms"),
                                userAgent = sObj.optString("user_agent"),
                                drmKey = sObj.optString("drm_key")
                            )
                        )
                    }
                    list.add(
                        Channel(
                            id = obj.optInt("id"),
                            name = obj.optString("name"),
                            category = obj.optString("category"),
                            logo = obj.optString("logo"),
                            streams = streams
                        )
                    )
                }
                withContext(Dispatchers.Main) {
                    rvChannels.adapter = ChannelAdapter(list)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {

                   list.add(
                        Channel(
                            id = obj.optInt("id"),
                            name = obj.optString("name"),
                            category = obj.optString("category"),
                            logo = obj.optString("logo"),
                            streams = streams
                        )
                    )
                }
                withContext(Dispatchers.Main) {
                    rvChannels.adapter = ChannelAdapter(list)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
>
                   list.add(
                        Channel(
                            id = obj.optInt("id"),
                            name = obj.optString("name"),
                            category = obj.optString("category"),
                            logo = obj.optString("logo"),
                            streams = streams
                        )
                    )
                }
                withContext(Dispatchers.Main) {
                    rvChannels.adapter = ChannelAdapter(list)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
>                    tvStatus.text = "Failed loading channels: ${e.message}"
                }
            }
        }
    }

    inner class ChannelAdapter(private val items: List<Channel>) :
        RecyclerView.Adapter<ChannelAdapter.VH>() {

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val ivLogo: ImageView = v.findViewById(R.id.ivLogo)
            val tvName: TextView = v.findViewById(R.id.tvName)
            val tvMeta: TextView = v.findViewById(R.id.tvMeta)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_channel, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val ch = items[position]
            holder.tvName.text = ch.name
            holder.tvMeta.text = "${ch.category} • ${ch.streams.size} server(s)"
            if (ch.logo.isNotBlank()) {
                holder.ivLogo.load(ch.logo, lowRamImageLoader)
            } else {
                holder.ivLogo.setImageDrawable(null)
            }
            holder.itemView.setOnClickListener { startChannel(ch) }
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
