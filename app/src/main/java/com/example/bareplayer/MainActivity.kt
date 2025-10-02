package com.example.bareplayer

import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import coil.size.Scale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.max
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File

data class Channel(val name: String, val logo: String?, val group: String?, val url: String)

class MainActivity : ComponentActivity() {

private val LOCAL_DIR = File("/sdcard/webui")
private val PREFERRED_M3U = listOf("playlist.m3u", "channels.m3u", "index.m3u")

private fun pickLocalM3U(): File? {
    if (!LOCAL_DIR.exists() || !LOCAL_DIR.isDirectory) return null
    val all = LOCAL_DIR.listFiles { f -> f.isFile && (f.name.endsWith(".m3u", true) || f.name.endsWith(".m3u8", true)) }?.toList() ?: return null
    val preferred = all.firstOrNull { f -> PREFERRED_M3U.any { pref -> f.name.equals(pref, true) } }
    return preferred ?: all.sortedBy { it.name.lowercase() }.firstOrNull()
}

private fun maybeRequestStoragePermission() {
    val need = android.os.Build.VERSION.SDK_INT <= 32 &&
        ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
    if (need) {
        ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 2001)
    }
}

private suspend fun loadPlaylistText(): String? = withContext(Dispatchers.IO) {
    val local = pickLocalM3U()
    if (local != null) {
        try { return@withContext local.readText() } catch (_: Exception) { }
    }
    return@withContext fetchTextWithCache(m3uUrl)
}


    private val m3uUrl = "http://127.0.0.1/index.m3u"

    private lateinit var rvAll: RecyclerView
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var tabAll: Button
    private lateinit var tabGroups: Button
    private lateinit var rvGroups: RecyclerView
    private lateinit var rvGroupGrid: RecyclerView
    private lateinit var groupContainer: View

    private var allChannels: List<Channel> = emptyList()
    private var groups: Map<String, List<Channel>> = emptyMap()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        maybeRequestStoragePermission()
        setContentView(R.layout.activity_main)

        rvAll = findViewById(R.id.rvAll)
        progress = findViewById(R.id.progress)
        status = findViewById(R.id.status)
        tabAll = findViewById(R.id.tabAll)
        tabGroups = findViewById(R.id.tabGroups)
        rvGroups = findViewById(R.id.rvGroups)
        rvGroupGrid = findViewById(R.id.rvGroupGrid)
        groupContainer = findViewById(R.id.groupContainer)

        setupLists()
        setupTabs()

        onBackPressedDispatcher.addCallback(this) {
            if (groupContainer.visibility == View.VISIBLE) {
                showAll()
            } else {
                moveTaskToBack(true)
            }
        }

        loadChannels()
    }

    private fun setupLists() {
        rvAll.setHasFixedSize(true)
        rvAll.layoutManager = GridLayoutManager(this, spanCount())
        rvAll.addItemDecoration(Spaces(8))

        rvGroups.layoutManager = LinearLayoutManager(this)
        rvGroupGrid.setHasFixedSize(true)
        rvGroupGrid.layoutManager = GridLayoutManager(this, max(2, spanCount()))
        rvGroupGrid.addItemDecoration(Spaces(8))
    }

    private fun spanCount(): Int = 4

    private fun setupTabs() {
        tabAll.setOnClickListener { showAll() }
        tabGroups.setOnClickListener { showGroups() }
        tabAll.requestFocus()
    }

    private fun showAll() {
        rvAll.visibility = View.VISIBLE
        groupContainer.visibility = View.GONE
        tabAll.isSelected = true
        tabGroups.isSelected = false
        rvAll.requestFocus()
    }

    private fun showGroups() {
        rvAll.visibility = View.GONE
        groupContainer.visibility = View.VISIBLE
        tabGroups.isSelected = true
        tabAll.isSelected = false
        rvGroups.requestFocus()
    }

    private fun loadChannels() {
        progress.visibility = View.VISIBLE
        val localPick = pickLocalM3U(); status.text = if (localPick != null) "Loading local playlist: ${localPick.name}" else "Loading playlist…"
        MainScope().launch {
            val text = loadPlaylistText()
            if (text.isNullOrBlank()) {
                progress.visibility = View.GONE
                status.text = "Failed to load playlist"
                Toast.makeText(this@MainActivity, "Network error", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val channels = parseM3U(text)
                .asSequence()
                
                .distinctBy { it.url }
                .toList()

            allChannels = channels
            groups = channels.groupBy { it.group ?: "Other" }.toSortedMap(String.CASE_INSENSITIVE_ORDER)

            rvAll.adapter = ChannelTileAdapter(channels) { ch -> play(ch.url) }
            rvGroups.adapter = GroupAdapter(groups.keys.toList()) { g ->
                val list = groups[g] ?: emptyList()
                rvGroupGrid.adapter = ChannelTileAdapter(list) { ch -> play(ch.url) }
            }

            progress.visibility = View.GONE
            status.text = "Channels: ${channels.size}"
            showAll()
        }
    }

    private fun fetchTextWithCache(urlStr: String): String? {
        val prefs = getSharedPreferences("iptv_cache", MODE_PRIVATE)
        val key = "m3u_" + urlStr
        val tsKey = key + "_ts"
        val now = System.currentTimeMillis()
        val ttl = 60L * 60L * 1000L // 1 hour
        val cached = prefs.getString(key, null)
        val ts = prefs.getLong(tsKey, 0L)
        if (cached != null && (now - ts) < ttl) return cached

        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 25000
                readTimeout = 60000
                requestMethod = "GET"
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("User-Agent", "IPTVBare/1.0")
            }
            conn.connect()
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (text.isNotBlank()) {
                prefs.edit().putString(key, text).putLong(tsKey, now).apply()
            }
            text
        } catch (e: Exception) { cached }
    }

    private fun parseM3U(text: String): List<Channel> {
        val out = ArrayList<Channel>(4096)
        var curName: String? = null
        var curLogo: String? = null
        var curGroup: String? = null

        val lines = text.split("\r?\n".toRegex())
        val kvRegex = Regex("([A-Za-z0-9-]+)=\"([^\"]*)\"")

        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXTINF")) {
                curName = null; curLogo = null; curGroup = null

                val nameIdx = line.indexOf(',')
                curName = if (nameIdx >= 0 && nameIdx + 1 < line.length) line.substring(nameIdx + 1).trim() else "Channel"

                val attrs = mutableMapOf<String, String>()
                for (m in kvRegex.findAll(line)) {
                    attrs[m.groupValues[1].lowercase()] = m.groupValues[2]
                }
                curLogo = attrs["tvg-logo"]
                curGroup = attrs["group-title"] ?: "Other"

            } else if (!line.startsWith("#")) {
                val url = line
                val name = curName ?: "Channel"
                out.add(Channel(name, curLogo, curGroup, url))
                curName = null; curLogo = null; curGroup = null
            }
        }
        return out
    }

    private fun play(url: String) {
        val i = Intent(this, PlayerActivity::class.java).apply {
            putExtra("url", url)
            data = Uri.parse(url)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(i)
    }

    private class Spaces(private val space: Int) : RecyclerView.ItemDecoration() {
        override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
            outRect.set(space, space, space, space)
        }
    }

    private inner class ChannelTileAdapter(
        private val items: List<Channel>,
        private val onClick: (Channel) -> Unit
    ) : RecyclerView.Adapter<TileVH>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TileVH {
            val v = layoutInflater.inflate(R.layout.item_channel_tile, parent, false)
            v.isFocusable = true
            v.isFocusableInTouchMode = true
            v.setOnFocusChangeListener { view, hasFocus ->
                view.animate()
                    .scaleX(if (hasFocus) 1.06f else 1f)
                    .scaleY(if (hasFocus) 1.06f else 1f)
                    .setDuration(120)
                    .setInterpolator(AccelerateDecelerateInterpolator())
                    .withStartAction { view.translationZ = if (hasFocus) 16f else 0f }
                    .start()
            }
            return TileVH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: TileVH, position: Int) {
            val ch = items[position]
            val target = ch.logo?.takeIf { it.startsWith("http") } ?: ""
            holder.logo.load(target) {
                crossfade(true)
                placeholder(R.drawable.ic_placeholder)
                error(R.drawable.ic_placeholder)
                scale(Scale.FILL)
            }
            holder.title.text = ch.name

            holder.itemView.setOnClickListener { onClick(ch) }
            holder.itemView.setOnKeyListener { _, keyCode, event ->
                if (event.action == android.view.KeyEvent.ACTION_DOWN &&
                    (keyCode == android.view.KeyEvent.KEYCODE_DPAD_CENTER || keyCode == android.view.KeyEvent.KEYCODE_ENTER)) {
                    onClick(ch); true
                } else false
            }
        }
    }

    private class TileVH(v: View) : RecyclerView.ViewHolder(v) {
        val logo = v.findViewById<android.widget.ImageView>(R.id.logo)
        val title = v.findViewById<android.widget.TextView>(R.id.title)
    }

    private inner class GroupAdapter(
        private val groups: List<String>,
        private val onClick: (String) -> Unit
    ) : RecyclerView.Adapter<GroupVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GroupVH {
            val v = layoutInflater.inflate(R.layout.item_group, parent, false)
            v.isFocusable = true
            v.isFocusableInTouchMode = true
            return GroupVH(v as TextView)
        }
        override fun getItemCount(): Int = groups.size
        override fun onBindViewHolder(holder: GroupVH, position: Int) {
            val g = groups[position]
            holder.tv.text = g
            holder.itemView.setOnClickListener { onClick(g) }
            holder.itemView.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)) {
                    onClick(g); true
                } else false
            }
        }
    }
    private class GroupVH(val tv: TextView) : RecyclerView.ViewHolder(tv)


    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra("toast")?.let {
            Toast.makeText(this, it, Toast.LENGTH_SHORT).show()
        }
    }
}
