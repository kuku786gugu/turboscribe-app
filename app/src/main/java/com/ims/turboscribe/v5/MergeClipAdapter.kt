package com.ims.turboscribe.v5

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import java.util.Locale

class MergeClipAdapter(
    private val onMoveUp: (Int) -> Unit,
    private val onMoveDown: (Int) -> Unit,
    private val onRemove: (Int) -> Unit
) : RecyclerView.Adapter<MergeClipAdapter.ClipViewHolder>() {

    private val items = mutableListOf<MergeClipItem>()

    fun submitList(newItems: List<MergeClipItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ClipViewHolder {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_merge_clip, parent, false)
        return ClipViewHolder(v)
    }

    override fun onBindViewHolder(holder: ClipViewHolder, position: Int) {
        holder.bind(items[position], position)
    }

    override fun getItemCount(): Int = items.size

    inner class ClipViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val tvOrder: TextView = view.findViewById(R.id.tvClipOrder)
        private val tvName: TextView = view.findViewById(R.id.tvClipName)
        private val tvDuration: TextView = view.findViewById(R.id.tvClipDuration)
        private val btnUp: TextView = view.findViewById(R.id.btnClipUp)
        private val btnDown: TextView = view.findViewById(R.id.btnClipDown)
        private val btnRemove: TextView = view.findViewById(R.id.btnClipRemove)

        fun bind(item: MergeClipItem, pos: Int) {
            tvOrder.text = (pos + 1).toString()
            tvName.text = item.displayName
            val durStr = ScriptAlignerEngine.formatSameformatTimestamp(item.durationMs)
                .removeSurrounding("(", ")")
            val chStr = if (item.channelCount == 2) "Stereo" else "Mono"
            val khz = String.format(Locale.US, "%.1fkHz", item.sampleRate / 1000.0)
            tvDuration.text = "$durStr • $khz $chStr"
            btnUp.setOnClickListener { onMoveUp(pos) }
            btnDown.setOnClickListener { onMoveDown(pos) }
            btnRemove.setOnClickListener { onRemove(pos) }
        }
    }
}
