package com.eddyizm.tempus.homemusic

import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.eddyizm.tempus.R
import com.eddyizm.tempus.ui.activity.MainActivity
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.textfield.TextInputEditText
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/** Pure JVM helpers for prompt-based AI recommendations so rules stay unit-tested without Android. */
object PromptMixLogic {
    const val PROMPT_CONTEXT = "assistant:recommend"
    const val LAUNCH_ORIGIN = "prompt_mix"

    fun toQueueItems(mix: HubPromptMix): List<HubTracks.Item> =
        mix.tracks.map { it.item(PROMPT_CONTEXT) }

    fun formatDuration(durationS: Double?): String {
        val total = durationS?.takeIf { it > 0.0 }?.roundToInt() ?: return ""
        val minutes = total / 60
        val seconds = total % 60
        return String.format(Locale.US, "%d:%02d", minutes, seconds)
    }

    fun modelBadge(mix: HubPromptMix, llmLabel: String, fallbackLabel: String): String =
        if (mix.modelStatus == "llm") llmLabel else fallbackLabel

    fun buildMetaText(mix: HubPromptMix, llmLabel: String, fallbackLabel: String): String =
        listOfNotNull(
            modelBadge(mix, llmLabel, fallbackLabel).takeIf { it.isNotBlank() },
            mix.modelNote?.trim()?.takeIf { it.isNotEmpty() },
            mix.comparison?.summary?.trim()?.takeIf { it.isNotEmpty() },
        ).joinToString(" · ")

    fun trackReasonText(track: HubPromptMixTrack, familiarBadge: String): String =
        listOfNotNull(
            familiarBadge.takeIf { track.familiar && it.isNotBlank() },
            track.reason.trim().takeIf { it.isNotEmpty() },
        ).joinToString(" · ")
}

/**
 * Native bottom sheet for «ИИ-подбор по запросу»: calls `POST /api/assistant/recommend`,
 * previews matched tracks with reasons, and launches them in [HubPlayer].
 */
class HomePromptMixSheet : BottomSheetDialogFragment() {
    private val requestSeq = AtomicInteger(0)
    private var currentMix: HubPromptMix? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.homemusic_prompt_mix_sheet, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val input = view.findViewById<TextInputEditText>(R.id.prompt_input)
        val submitButton = view.findViewById<MaterialButton>(R.id.prompt_submit)
        val loadingView = view.findViewById<View>(R.id.prompt_loading)
        val errorView = view.findViewById<TextView>(R.id.prompt_error)
        val resultGroup = view.findViewById<View>(R.id.prompt_result_group)
        val summaryView = view.findViewById<TextView>(R.id.prompt_summary)
        val metaView = view.findViewById<TextView>(R.id.prompt_meta)
        val playAllButton = view.findViewById<MaterialButton>(R.id.prompt_play_all)
        val tracksList = view.findViewById<RecyclerView>(R.id.prompt_tracks)

        lateinit var adapter: PromptTrackAdapter
        adapter = PromptTrackAdapter(getString(R.string.homemusic_prompt_badge_familiar)) { index ->
            playAt(index)
        }
        tracksList.layoutManager = LinearLayoutManager(requireContext())
        tracksList.adapter = adapter

        fun showError(message: String) {
            loadingView.visibility = View.GONE
            errorView.text = message
            errorView.visibility = View.VISIBLE
            submitButton.isEnabled = true
        }

        fun runRecommend(rawPrompt: String) {
            val prompt = rawPrompt.trim()
            if (prompt.isEmpty()) {
                resultGroup.visibility = View.GONE
                showError(getString(R.string.homemusic_prompt_empty_error))
                return
            }
            val seq = requestSeq.incrementAndGet()
            errorView.visibility = View.GONE
            resultGroup.visibility = View.GONE
            loadingView.visibility = View.VISIBLE
            submitButton.isEnabled = false

            HomeMusic.io.execute {
                val result = runCatching { HubClient.recommendByPrompt(prompt) }
                HomeMusic.main.post {
                    if (!isAdded || seq != requestSeq.get()) return@post
                    loadingView.visibility = View.GONE
                    submitButton.isEnabled = true
                    result.onFailure { err ->
                        Log.w(TAG, "recommendByPrompt failed", err)
                        val detail = (err as? HubException)?.message?.takeIf { it.isNotBlank() }
                        showError(detail ?: getString(R.string.homemusic_prompt_error))
                    }.onSuccess { mix ->
                        currentMix = mix
                        val message = mix.message.trim()
                        if (mix.tracks.isEmpty()) {
                            resultGroup.visibility = View.GONE
                            showError(message.ifEmpty { getString(R.string.homemusic_prompt_error) })
                            return@onSuccess
                        }
                        summaryView.text = message
                        summaryView.visibility = if (message.isNotEmpty()) View.VISIBLE else View.GONE
                        val meta = PromptMixLogic.buildMetaText(
                            mix,
                            getString(R.string.homemusic_prompt_model_llm),
                            getString(R.string.homemusic_prompt_model_fallback),
                        )
                        metaView.text = meta
                        metaView.visibility = if (meta.isNotEmpty()) View.VISIBLE else View.GONE
                        playAllButton.text = getString(R.string.homemusic_prompt_play_all, mix.tracks.size)
                        adapter.submit(mix.tracks)
                        resultGroup.visibility = View.VISIBLE
                    }
                }
            }
        }

        fun bindPreset(chipId: Int, queryResId: Int) {
            view.findViewById<Chip>(chipId).setOnClickListener {
                val query = getString(queryResId)
                input.setText(query)
                input.setSelection(query.length)
                runRecommend(query)
            }
        }

        bindPreset(R.id.prompt_preset_night_drive, R.string.homemusic_prompt_preset_night_drive_query)
        bindPreset(R.id.prompt_preset_focus, R.string.homemusic_prompt_preset_focus_query)
        bindPreset(R.id.prompt_preset_energy, R.string.homemusic_prompt_preset_energy_query)

        submitButton.setOnClickListener { runRecommend(input.text?.toString().orEmpty()) }
        playAllButton.setOnClickListener { playAt(0) }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                runRecommend(input.text?.toString().orEmpty())
                true
            } else {
                false
            }
        }
    }

    private fun playAt(index: Int) {
        val act = activity as? MainActivity ?: return
        val mix = currentMix ?: return
        val items = PromptMixLogic.toQueueItems(mix)
        if (items.isEmpty()) return
        HubPlayer.playQueue(act, items, index, PromptMixLogic.LAUNCH_ORIGIN)
        dismissAllowingStateLoss()
    }

    private class PromptTrackAdapter(
        private val familiarBadge: String,
        private val onTrackClick: (Int) -> Unit,
    ) : RecyclerView.Adapter<PromptTrackViewHolder>() {
        private var items: List<HubPromptMixTrack> = emptyList()

        fun submit(next: List<HubPromptMixTrack>) {
            items = next
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PromptTrackViewHolder {
            val itemView = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_homemusic_prompt_track, parent, false)
            return PromptTrackViewHolder(itemView, onTrackClick)
        }

        override fun onBindViewHolder(holder: PromptTrackViewHolder, position: Int) {
            holder.bind(position, items[position], familiarBadge)
        }

        override fun getItemCount(): Int = items.size
    }

    private class PromptTrackViewHolder(
        itemView: View,
        onTrackClick: (Int) -> Unit,
    ) : RecyclerView.ViewHolder(itemView) {
        private val indexView = itemView.findViewById<TextView>(R.id.prompt_track_index)
        private val titleView = itemView.findViewById<TextView>(R.id.prompt_track_title)
        private val artistView = itemView.findViewById<TextView>(R.id.prompt_track_artist)
        private val reasonView = itemView.findViewById<TextView>(R.id.prompt_track_reason)
        private val durationView = itemView.findViewById<TextView>(R.id.prompt_track_duration)

        init {
            itemView.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onTrackClick(pos)
            }
        }

        fun bind(position: Int, track: HubPromptMixTrack, familiarBadge: String) {
            indexView.text = String.format(Locale.US, "%02d", position + 1)
            titleView.text = track.title?.takeIf { it.isNotBlank() } ?: "—"
            artistView.text = track.artist?.takeIf { it.isNotBlank() } ?: "—"
            val reason = PromptMixLogic.trackReasonText(track, familiarBadge)
            reasonView.text = reason
            reasonView.visibility = if (reason.isNotEmpty()) View.VISIBLE else View.GONE
            durationView.text = PromptMixLogic.formatDuration(track.durationS)
        }
    }

    companion object {
        private const val TAG = "HomePromptMixSheet"
        private const val SHEET_TAG = "homemusic_prompt_mix_sheet"

        @JvmStatic
        fun show(fragment: Fragment) {
            val fm = fragment.parentFragmentManager
            if (fm.isStateSaved || fm.findFragmentByTag(SHEET_TAG) != null) return
            HomePromptMixSheet().show(fm, SHEET_TAG)
        }
    }
}
