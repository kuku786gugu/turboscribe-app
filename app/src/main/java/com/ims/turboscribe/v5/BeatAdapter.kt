package com.ims.turboscribe.v5

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import java.util.Locale

class BeatAdapter(
    private val onPlayClick: (BeatItem) -> Unit,
    private val onEditClick: (BeatItem) -> Unit
) : RecyclerView.Adapter<BeatAdapter.BeatViewHolder>() {

    private val items = mutableListOf<BeatItem>()

    fun submitList(newItems: List<BeatItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    fun getItems(): List<BeatItem> = items.toList()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): BeatViewHolder {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_beat_card, parent, false)
        return BeatViewHolder(v)
    }

    override fun onBindViewHolder(holder: BeatViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class BeatViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val tvIndex: TextView = view.findViewById(R.id.tvBeatIndex)
        private val tvTimestamp: TextView = view.findViewById(R.id.tvBeatTimestamp)
        private val tvDuration: TextView = view.findViewById(R.id.tvBeatDuration)
        private val tvEmotion: TextView = view.findViewById(R.id.tvBeatEmotion)
        private val btnPlay: TextView = view.findViewById(R.id.btnPlayBeat)
        private val tvText: TextView = view.findViewById(R.id.tvBeatText)

        fun bind(item: BeatItem) {
            tvIndex.text = String.format(Locale.US, "#%02d", item.index)
            val startStr = ScriptAlignerEngine.formatSameformatTimestamp(item.startMs)
            val endStr = ScriptAlignerEngine.formatSameformatTimestamp(item.endMs)
            tvTimestamp.text = "$startStr – $endStr"

            val sec = item.durationSec
            tvDuration.text = String.format(Locale.US, "%.1fs", sec)
            val durColor = when {
                sec <= 6.5 -> R.color.accent_mint
                sec <= 12.0 -> R.color.accent_cyan
                else -> R.color.accent_coral
            }
            tvDuration.setTextColor(ContextCompat.getColor(itemView.context, durColor))

            tvEmotion.text = item.emotionTag
            tvText.text = item.text
            btnPlay.setOnClickListener { onPlayClick(item) }
            tvText.setOnClickListener { onEditClick(item) }
        }
    }
}
