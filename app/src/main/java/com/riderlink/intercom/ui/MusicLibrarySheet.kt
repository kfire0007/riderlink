package com.riderlink.intercom.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.riderlink.intercom.R
import com.riderlink.intercom.databinding.ItemLibraryRowBinding
import com.riderlink.intercom.databinding.SheetMusicLibraryBinding
import com.riderlink.intercom.music.LibraryCatalog
import com.riderlink.intercom.music.MusicLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The Host's **Music library** sheet: adds group music from Android's library (MediaStore) by
 * album, artist, playlist or song. Tabs Albums / Artists / Playlists / Songs with a search over
 * the current list; an album, artist or playlist opens its songs with "Add all (N)"; a song row
 * adds that one song. Every add calls [onPick] with the songs' content uris and a label (the
 * album's name, a song's title, "All songs"), shows "Added N songs" and leaves the sheet open for
 * more; Done closes it.
 *
 * Reading music needs [MusicLibrary.requiredPermission]. When it is missing, [show] asks for it
 * through the activity's own `activityResultRegistry` (registered on demand, so the caller wires
 * nothing and may build this sheet at any point in the activity's life); when it is refused the
 * sheet explains why and offers "Open app settings", and picks up the grant when the activity
 * resumes. MediaStore is read on Dispatchers.IO. Main thread only.
 */
class MusicLibrarySheet(
    private val activity: AppCompatActivity,
    private val onPick: (uris: List<Uri>, label: String) -> Unit,
) {
    private enum class Tab(val icon: Int, val empty: Int) {
        ALBUMS(R.drawable.ic_library_album, R.string.library_empty_albums),
        ARTISTS(R.drawable.ic_library_artist, R.string.library_empty_artists),
        PLAYLISTS(R.drawable.ic_library_playlist, R.string.library_empty_playlists),
        SONGS(R.drawable.ic_library_song, R.string.library_empty_songs),
    }

    /** An album, artist or playlist the Host opened. */
    private data class Opened(val tab: Tab, val group: MusicLibrary.Group)

    private sealed interface Row {
        data class Folder(val tab: Tab, val group: MusicLibrary.Group) : Row
        data class Track(val song: MusicLibrary.Song) : Row
    }

    private val library = MusicLibrary(activity)
    private val binding = SheetMusicLibraryBinding.inflate(activity.layoutInflater)
    private val adapter = RowAdapter()
    private val dialog = BottomSheetDialog(activity).apply {
        val height = (activity.resources.displayMetrics.heightPixels * 0.88f).toInt()
        setContentView(binding.root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height))
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        behavior.skipCollapsed = true
        window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }
    private val backToList = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = closeOpened()
    }

    private var tab = Tab.ALBUMS
    private var opened: Opened? = null
    private var query = ""
    /** What the current tab or opened group holds, before the search. Null while loading. */
    private var rows: List<Row>? = null
    /** Each tab's list for this showing, so switching back and forth is instant. */
    private val tabCache = HashMap<Tab, List<Row>>()
    private var loadJob: Job? = null
    private var permissionLauncher: ActivityResultLauncher<String>? = null
    private var refused = false

    val isShowing: Boolean get() = dialog.isShowing

    init {
        binding.listLibrary.layoutManager = LinearLayoutManager(activity)
        binding.listLibrary.adapter = adapter
        binding.toggleLibraryTab.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            val next = when (id) {
                R.id.btnLibraryArtists -> Tab.ARTISTS
                R.id.btnLibraryPlaylists -> Tab.PLAYLISTS
                R.id.btnLibrarySongs -> Tab.SONGS
                else -> Tab.ALBUMS
            }
            if (next == tab && opened == null) return@addOnButtonCheckedListener
            tab = next
            opened = null
            clearSearch()
            load()
        }
        binding.editLibrarySearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString().orEmpty()
                if (q == query) return
                query = q
                render()
                binding.listLibrary.scrollToPosition(0)
            }
        })
        binding.editLibrarySearch.setOnEditorActionListener { v, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH) hideKeyboard(v)
            action == EditorInfo.IME_ACTION_SEARCH
        }
        binding.btnLibraryBack.setOnClickListener { closeOpened() }
        binding.btnLibraryDone.setOnClickListener { dialog.dismiss() }
        binding.btnLibraryAddAll.setOnClickListener { addAll() }
        binding.btnLibraryAllow.setOnClickListener { askPermission() }
        binding.btnLibrarySettings.setOnClickListener { openAppSettings() }
        dialog.onBackPressedDispatcher.addCallback(backToList)
        dialog.setOnDismissListener {
            loadJob?.cancel()
            hideKeyboard(binding.editLibrarySearch)
        }
        // Back from app settings with the permission now on: fill the list.
        activity.lifecycle.addObserver(LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> if (dialog.isShowing && rows == null && loadJob?.isActive != true &&
                    library.hasPermission()
                ) load()
                Lifecycle.Event.ON_DESTROY -> {
                    permissionLauncher?.unregister()
                    permissionLauncher = null
                    dialog.dismiss()
                }
                else -> Unit
            }
        })
    }

    /** Opens on Albums with a fresh read of the library, asking for the permission if missing. */
    fun show() {
        tab = Tab.ALBUMS
        opened = null
        rows = null
        tabCache.clear()
        refused = false
        binding.toggleLibraryTab.check(R.id.btnLibraryAlbums)
        clearSearch()
        library.refresh()
        dialog.show()
        if (library.hasPermission()) load() else {
            render()
            askPermission()
        }
    }

    fun dismiss() = dialog.dismiss()

    // --- Permission ---

    private fun askPermission() {
        if (permissionLauncher != null) return // already asking
        permissionLauncher = activity.activityResultRegistry.register(
            PERMISSION_KEY, ActivityResultContracts.RequestPermission()
        ) { granted ->
            permissionLauncher?.unregister()
            permissionLauncher = null
            if (!dialog.isShowing) return@register
            refused = !granted
            if (granted) load() else render()
        }
        runCatching { permissionLauncher?.launch(MusicLibrary.requiredPermission()) }.onFailure {
            permissionLauncher?.unregister()
            permissionLauncher = null
            refused = true
            render()
        }
    }

    private fun openAppSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null))
        runCatching { activity.startActivity(intent) }
    }

    // --- Loading ---

    private fun load() {
        loadJob?.cancel()
        val opened = opened
        val tab = tab
        if (opened == null) tabCache[tab]?.let { rows = it; render(); return }
        rows = null
        render()
        loadJob = activity.lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) { runCatching { read(tab, opened) }.getOrDefault(emptyList()) }
            if (this@MusicLibrarySheet.opened != opened || this@MusicLibrarySheet.tab != tab) return@launch
            if (opened == null) tabCache[tab] = loaded
            rows = loaded
            render()
        }
    }

    /** Background thread: the rows for [tab], or for the songs of [opened]. */
    private fun read(tab: Tab, opened: Opened?): List<Row> {
        if (opened != null) {
            val id = opened.group.id
            val songs = when (opened.tab) {
                Tab.ALBUMS -> library.songsOfAlbum(id)
                Tab.ARTISTS -> library.songsOfArtist(id)
                Tab.PLAYLISTS -> library.songsOfPlaylist(id)
                Tab.SONGS -> library.allSongs()
            }
            return songs.map { Row.Track(it) }
        }
        return when (tab) {
            Tab.ALBUMS -> library.albums().map { Row.Folder(tab, it) }
            Tab.ARTISTS -> library.artists().map { Row.Folder(tab, it) }
            Tab.PLAYLISTS -> library.playlists().map { Row.Folder(tab, it) }
            Tab.SONGS -> library.allSongs().map { Row.Track(it) }
        }
    }

    // --- Actions ---

    private fun open(row: Row.Folder) {
        opened = Opened(row.tab, row.group)
        clearSearch()
        load()
        binding.listLibrary.scrollToPosition(0)
    }

    private fun closeOpened() {
        if (opened == null) return
        opened = null
        clearSearch()
        load()
    }

    private fun addAll() {
        val songs = visibleRows().filterIsInstance<Row.Track>().map { it.song }
        if (songs.isEmpty()) return
        val label = opened?.group?.name
            ?: if (query.isBlank()) activity.getString(R.string.library_label_all_songs)
            else activity.getString(R.string.library_label_search, query.trim())
        add(songs, label)
    }

    private fun add(songs: List<MusicLibrary.Song>, label: String) {
        onPick(songs.map { it.uri }, label)
        val text = activity.resources.getQuantityString(R.plurals.library_added, songs.size, songs.size)
        Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
    }

    // --- Drawing ---

    private fun visibleRows(): List<Row> = rows.orEmpty().filter { row ->
        when (row) {
            is Row.Folder -> LibraryCatalog.matches(query, row.group.name, row.group.subtitle)
            is Row.Track -> LibraryCatalog.matches(query, row.song.title, row.song.artist)
        }
    }

    private fun render() {
        val opened = opened
        backToList.isEnabled = opened != null
        binding.btnLibraryBack.visibility = if (opened != null) View.VISIBLE else View.GONE
        binding.toggleLibraryTab.visibility = if (opened == null) View.VISIBLE else View.GONE
        binding.txtLibraryTitle.text = opened?.group?.name ?: activity.getString(R.string.library_title)
        binding.txtLibrarySubtitle.visibility = if (opened != null) View.VISIBLE else View.GONE
        if (opened != null) binding.txtLibrarySubtitle.text = detail(opened.group)

        val allowed = library.hasPermission()
        binding.panelLibraryPermission.visibility = if (allowed) View.GONE else View.VISIBLE
        binding.editLibrarySearch.visibility = if (allowed) View.VISIBLE else View.GONE
        if (!allowed) {
            val canAsk = !refused ||
                ActivityCompat.shouldShowRequestPermissionRationale(activity, MusicLibrary.requiredPermission())
            binding.txtLibraryPermission.setText(if (canAsk) R.string.library_permission_body else R.string.library_permission_denied)
            binding.btnLibraryAllow.visibility = if (canAsk) View.VISIBLE else View.GONE
            binding.panelLibraryLoading.visibility = View.GONE
            binding.txtLibraryEmpty.visibility = View.GONE
            binding.listLibrary.visibility = View.GONE
            binding.btnLibraryAddAll.visibility = View.GONE
            adapter.submit(emptyList())
            return
        }

        val loading = rows == null
        binding.panelLibraryLoading.visibility = if (loading) View.VISIBLE else View.GONE
        val visible = visibleRows()
        adapter.submit(visible)
        binding.listLibrary.visibility = if (loading || visible.isEmpty()) View.INVISIBLE else View.VISIBLE
        binding.txtLibraryEmpty.visibility = if (!loading && visible.isEmpty()) View.VISIBLE else View.GONE
        binding.txtLibraryEmpty.setText(if (query.isNotBlank()) R.string.library_empty_search else (opened?.tab ?: tab).empty)

        val songCount = visible.count { it is Row.Track }
        val showAddAll = !loading && songCount > 0 && (opened != null || tab == Tab.SONGS)
        binding.btnLibraryAddAll.visibility = if (showAddAll) View.VISIBLE else View.GONE
        if (showAddAll) binding.btnLibraryAddAll.text = activity.getString(R.string.library_add_all, songCount)
    }

    /** "Pink Floyd · 10 songs", or just "10 songs" for a playlist. */
    private fun detail(group: MusicLibrary.Group): String {
        val count = activity.resources.getQuantityString(R.plurals.library_song_count, group.songCount, group.songCount)
        return if (group.subtitle.isBlank()) count else activity.getString(R.string.library_row_detail, group.subtitle, count)
    }

    private fun clearSearch() {
        query = ""
        if (binding.editLibrarySearch.text.isNotEmpty()) binding.editLibrarySearch.setText("")
    }

    private fun hideKeyboard(v: View) {
        v.clearFocus()
        ContextCompat.getSystemService(activity, InputMethodManager::class.java)?.hideSoftInputFromWindow(v.windowToken, 0)
    }

    private inner class RowAdapter : RecyclerView.Adapter<RowHolder>() {
        private var items: List<Row> = emptyList()

        @android.annotation.SuppressLint("NotifyDataSetChanged") // a search can change any row
        fun submit(list: List<Row>) {
            items = list
            notifyDataSetChanged()
        }

        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            RowHolder(ItemLibraryRowBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: RowHolder, position: Int) = holder.bind(items[position])
    }

    private inner class RowHolder(private val row: ItemLibraryRowBinding) : RecyclerView.ViewHolder(row.root) {
        fun bind(item: Row) {
            when (item) {
                is Row.Folder -> {
                    row.imgLibraryRowIcon.setImageResource(item.tab.icon)
                    row.txtLibraryRowTitle.text = item.group.name
                    row.txtLibraryRowSubtitle.text = detail(item.group)
                    row.imgLibraryRowAction.setImageResource(R.drawable.ic_chevron_right)
                    row.imgLibraryRowAction.imageTintList = ContextCompat.getColorStateList(activity, R.color.ink_dim)
                    row.root.contentDescription = null
                    row.root.setOnClickListener { open(item) }
                }
                is Row.Track -> {
                    val song = item.song
                    row.imgLibraryRowIcon.setImageResource(Tab.SONGS.icon)
                    row.txtLibraryRowTitle.text = song.title
                    val length = LibraryCatalog.duration(song.durationMs)
                    row.txtLibraryRowSubtitle.text =
                        if (length.isEmpty()) song.artist else activity.getString(R.string.library_row_detail, song.artist, length)
                    row.imgLibraryRowAction.setImageResource(R.drawable.ic_music_add)
                    row.imgLibraryRowAction.imageTintList = ContextCompat.getColorStateList(activity, R.color.signal_amber)
                    row.root.contentDescription = activity.getString(R.string.library_add_song, song.title)
                    row.root.setOnClickListener { add(listOf(song), song.title) }
                }
            }
        }
    }

    private companion object {
        const val PERMISSION_KEY = "riderlink.musicLibrary.permission"
    }
}
