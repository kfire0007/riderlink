package com.riderlink.intercom.ui

import android.annotation.SuppressLint
import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.riderlink.intercom.R
import com.riderlink.intercom.databinding.ItemQueueSongBinding
import com.riderlink.intercom.databinding.SheetMusicQueueBinding
import com.riderlink.intercom.music.HostMusicPlayer
import com.riderlink.intercom.music.MusicState
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The Host's music **queue** sheet: every song in the group queue, so a rider can pick one instead
 * of tapping Next over and over (second road test). Search by title, tap a song to play it, x to
 * remove it, drag the handle to reorder, and Add music / Clear all at the bottom. It follows the
 * player while shown and opens scrolled to the song playing. Main thread only.
 */
class MusicQueueSheet(
    private val activity: AppCompatActivity,
    private val player: HostMusicPlayer,
    private val onAddMusic: () -> Unit
) {
    private val binding = SheetMusicQueueBinding.inflate(activity.layoutInflater)
    private val dialog = BottomSheetDialog(activity).apply {
        setContentView(binding.root)
        behavior.skipCollapsed = true
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        setOnDismissListener { stopFollowing() }
    }
    private val adapter = SongAdapter()
    private val touchHelper = ItemTouchHelper(DragCallback())

    /** Collects [HostMusicPlayer.state] while the sheet is open. */
    private var following: Job? = null
    private var confirmDialog: AlertDialog? = null
    private var latest = MusicState()
    private var query = ""

    /** While a row is dragged the list is reordered locally; the player hears one [HostMusicPlayer.move] at the end. */
    private var dragging = false
    private var dragFrom = -1
    private var dragTo = -1

    val isShowing: Boolean get() = dialog.isShowing

    init {
        binding.listQueue.layoutManager = LinearLayoutManager(activity)
        binding.listQueue.adapter = adapter
        binding.listQueue.setHasFixedSize(true)
        // Numbers change on every edit; rebinding them should not cross-fade 300 rows.
        (binding.listQueue.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        touchHelper.attachToRecyclerView(binding.listQueue)

        binding.editQueueSearch.doAfterTextChanged {
            query = it?.toString().orEmpty().trim()
            render(latest)
        }
        binding.editQueueSearch.setOnEditorActionListener { v, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_SEARCH) return@setOnEditorActionListener false
            activity.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(v.windowToken, 0)
            v.clearFocus()
            true
        }
        binding.btnQueueAdd.setOnClickListener {
            dialog.dismiss()
            onAddMusic()
        }
        binding.btnQueueClear.setOnClickListener { confirmClear() }
    }

    /** Opens on the whole queue (search cleared), scrolled to the song playing. */
    fun show() {
        if (dialog.isShowing) return
        query = ""
        binding.editQueueSearch.setText("")
        binding.root.layoutParams?.let {
            it.height = (activity.resources.displayMetrics.heightPixels * SHEET_HEIGHT_FRACTION).toInt()
            binding.root.layoutParams = it
        }
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        render(player.state.value)
        dialog.show()
        scrollToCurrent()
        following?.cancel()
        following = activity.lifecycleScope.launch { player.state.collect { render(it) } }
    }

    fun dismiss() {
        confirmDialog?.dismiss()
        confirmDialog = null
        dialog.dismiss()
    }

    private fun stopFollowing() {
        following?.cancel()
        following = null
    }

    private fun confirmClear() {
        confirmDialog?.dismiss()
        confirmDialog = AlertDialog.Builder(activity)
            .setTitle(R.string.music_queue_clear_title)
            .setMessage(R.string.music_queue_clear_message)
            .setPositiveButton(R.string.music_queue_clear_confirm) { _, _ ->
                player.clearQueue()
                render(player.state.value)
            }
            .setNegativeButton(R.string.music_queue_cancel, null)
            .show()
    }

    private fun scrollToCurrent() {
        val position = adapter.rows.indexOfFirst { it.current }
        if (position < 0) return
        val list = binding.listQueue
        list.doOnLayout { (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(position, it.height / 3) }
    }

    /** Draws [state] (filtered by the search); while a row is being dragged it waits for the drop. */
    private fun render(state: MusicState) {
        latest = state
        if (dragging) return
        val count = state.queue.size
        binding.txtQueueSheetTitle.text = activity.resources.getQuantityString(R.plurals.music_queue_title, count, count)
        binding.btnQueueClear.isEnabled = count > 0
        // Reordering a filtered list would be ambiguous: drag handles only show for the whole queue.
        val draggable = query.isEmpty() && count > 1
        val seen = HashMap<String, Int>()
        val rows = ArrayList<SongRow>(count)
        state.queue.forEachIndexed { i, track ->
            val uri = track.uri.toString()
            val copy = (seen[uri] ?: 0) + 1 // the same file can be queued twice
            seen[uri] = copy
            if (query.isEmpty() || track.title.contains(query, ignoreCase = true)) {
                val current = i == state.index
                rows += SongRow("$uri#$copy", i, track.title, current, current && state.playing, draggable)
            }
        }
        adapter.submit(rows)
        binding.txtQueueEmpty.isVisible = rows.isEmpty()
        binding.txtQueueEmpty.setText(if (count == 0) R.string.music_queue_empty else R.string.music_queue_no_match)
    }

    private fun finishDrag() {
        if (!dragging) return
        dragging = false
        dialog.behavior.isDraggable = true
        val from = dragFrom
        val to = dragTo
        dragFrom = -1
        dragTo = -1
        if (from >= 0 && to >= 0 && from != to) player.move(from, to)
        render(player.state.value)
    }

    /** One row: [key] stays the same while a song moves; [queueIndex] is where it is in the queue now. */
    private data class SongRow(
        val key: String,
        val queueIndex: Int,
        val title: String,
        val current: Boolean,
        val playing: Boolean,
        val draggable: Boolean
    )

    private inner class SongAdapter : RecyclerView.Adapter<SongHolder>() {
        var rows: MutableList<SongRow> = ArrayList()
            private set

        fun submit(new: List<SongRow>) {
            val old = rows
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = old.size
                override fun getNewListSize() = new.size
                override fun areItemsTheSame(o: Int, n: Int) = old[o].key == new[n].key
                override fun areContentsTheSame(o: Int, n: Int) = old[o] == new[n]
            })
            rows = new.toMutableList()
            diff.dispatchUpdatesTo(this)
        }

        /** A dragged row passing another: moves it in the list shown only. */
        fun moveShown(from: Int, to: Int) {
            rows.add(to, rows.removeAt(from))
            notifyItemMoved(from, to)
        }

        override fun getItemCount() = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            SongHolder(ItemQueueSongBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: SongHolder, position: Int) = holder.bind(rows[position])
    }

    @SuppressLint("ClickableViewAccessibility")
    private inner class SongHolder(private val b: ItemQueueSongBinding) : RecyclerView.ViewHolder(b.root) {
        private var row: SongRow? = null

        init {
            b.root.setOnClickListener {
                val r = rowNow() ?: return@setOnClickListener
                player.playAt(r.queueIndex)
                render(player.state.value)
            }
            b.btnQueueRemove.setOnClickListener {
                val r = rowNow() ?: return@setOnClickListener
                player.removeAt(r.queueIndex)
                render(player.state.value)
            }
            b.imgQueueDrag.setOnTouchListener { _, event ->
                if (event.actionMasked != MotionEvent.ACTION_DOWN || rowNow()?.draggable != true) return@setOnTouchListener false
                touchHelper.startDrag(this)
                true
            }
        }

        /** The row under this holder right now (the list may have changed since it was bound). */
        @Suppress("DEPRECATION") // bindingAdapterPosition needs recyclerview 1.2
        private fun rowNow(): SongRow? = if (dragging) null else adapter.rows.getOrNull(adapterPosition)

        fun bind(r: SongRow) {
            row = r
            val context = itemView.context
            b.txtQueueNumber.text = (r.queueIndex + 1).toString()
            b.txtQueueNumber.isVisible = !r.current
            b.imgQueuePlaying.isVisible = r.current
            b.imgQueuePlaying.imageTintList =
                ContextCompat.getColorStateList(context, if (r.playing) R.color.signal_amber else R.color.ink_dim)
            b.imgQueuePlaying.contentDescription =
                context.getString(if (r.playing) R.string.music_queue_playing else R.string.music_queue_paused)
            b.txtQueueTitle.text = r.title
            b.txtQueueTitle.setTextColor(ContextCompat.getColor(context, if (r.current) R.color.signal_amber else R.color.ink_white))
            b.txtQueueTitle.setTypeface(null, if (r.current) Typeface.BOLD else Typeface.NORMAL)
            b.btnQueueRemove.contentDescription = context.getString(R.string.music_queue_remove, r.title)
            b.imgQueueDrag.isVisible = r.draggable
            b.imgQueueDrag.contentDescription = context.getString(R.string.music_queue_drag, r.title)
            lift(false)
        }

        /** The playing song sits on amber; a dragged row is lifted onto a card. */
        fun lift(lifted: Boolean) {
            val context = itemView.context
            when {
                row?.current == true -> {
                    itemView.setBackgroundResource(R.drawable.bg_status_pill)
                    itemView.backgroundTintList = ContextCompat.getColorStateList(context, R.color.amber_container)
                }
                lifted -> {
                    itemView.setBackgroundResource(R.drawable.bg_card)
                    itemView.backgroundTintList = null
                }
                else -> itemView.background = null
            }
        }
    }

    private inner class DragCallback : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
        override fun isLongPressDragEnabled() = false

        override fun isItemViewSwipeEnabled() = false

        @Suppress("DEPRECATION")
        override fun onMove(rv: RecyclerView, holder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
            val from = holder.adapterPosition
            val to = target.adapterPosition
            if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
            adapter.moveShown(from, to)
            dragTo = to
            return true
        }

        override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) = Unit

        @Suppress("DEPRECATION")
        override fun onSelectedChanged(holder: RecyclerView.ViewHolder?, actionState: Int) {
            super.onSelectedChanged(holder, actionState)
            if (actionState != ItemTouchHelper.ACTION_STATE_DRAG || holder == null) return
            dragging = true
            dragFrom = holder.adapterPosition
            dragTo = dragFrom
            dialog.behavior.isDraggable = false // the finger moves the song, not the sheet
            (holder as? SongHolder)?.lift(true)
        }

        override fun clearView(rv: RecyclerView, holder: RecyclerView.ViewHolder) {
            super.clearView(rv, holder)
            (holder as? SongHolder)?.lift(false)
            finishDrag()
        }
    }

    private companion object {
        /** Most of the screen: room for many songs, with the ride screen still peeking above. */
        const val SHEET_HEIGHT_FRACTION = 0.88f
    }
}
