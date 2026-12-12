package com.vpnaggregator.client.ui

import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.vpnaggregator.client.R
import com.vpnaggregator.client.data.ServerNode

class NodeAdapter(
    private val onClick: (ServerNode) -> Unit,
) : RecyclerView.Adapter<NodeAdapter.NodeViewHolder>() {

    private val items = mutableListOf<ServerNode>()
    private var selectedId: String? = null

    fun submitList(nodes: List<ServerNode>) {
        items.clear()
        items.addAll(nodes)
        notifyDataSetChanged()
    }

    fun setSelected(id: String?) {
        selectedId = id
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): NodeViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_node, parent, false)
        return NodeViewHolder(view, onClick)
    }

    override fun onBindViewHolder(holder: NodeViewHolder, position: Int) {
        holder.bind(items[position], items[position].id == selectedId)
    }

    override fun getItemCount(): Int = items.size

    class NodeViewHolder(
        itemView: View,
        private val onClick: (ServerNode) -> Unit,
    ) : RecyclerView.ViewHolder(itemView) {
        private val viewSelected: View = itemView.findViewById(R.id.viewSelected)
        private val tvName: TextView = itemView.findViewById(R.id.tvNodeName)
        private val tvMeta: TextView = itemView.findViewById(R.id.tvNodeMeta)
        private val tvPing: TextView = itemView.findViewById(R.id.tvNodePing)

        fun bind(node: ServerNode, selected: Boolean) {
            tvName.text = node.displayName()
            tvMeta.text = node.metaLine()
            tvPing.text = node.pingLabel()

            val color = if (selected) Color.parseColor("#2F6FD6") else Color.parseColor("#D0D5DD")
            viewSelected.setBackgroundResource(R.drawable.status_dot)
            viewSelected.background.mutate().setTint(color)

            tvPing.setTextColor(
                when {
                    node.latencyMs == null -> Color.parseColor("#8A909B")
                    node.latencyMs <= 400 -> Color.parseColor("#1F9D63")
                    node.latencyMs <= 1000 -> Color.parseColor("#D08A1F")
                    else -> Color.parseColor("#D9534F")
                }
            )

            itemView.setBackgroundColor(if (selected) Color.parseColor("#EEF4FF") else Color.TRANSPARENT)
            itemView.setOnClickListener { onClick(node) }
        }
    }
}
