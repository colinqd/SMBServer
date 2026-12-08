package com.example.smbserver.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.smbserver.databinding.ItemShareBinding
import com.example.smbserver.model.ShareConfig

class SharesAdapter(
    private val onEditClick: (ShareConfig) -> Unit,
    private val onDeleteClick: (ShareConfig) -> Unit
) : ListAdapter<ShareConfig, SharesAdapter.ViewHolder>(DIFF) {

    class ViewHolder(val binding: ItemShareBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder = ViewHolder(
        ItemShareBinding.inflate(LayoutInflater.from(parent.context), parent, false)
    )

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = getItem(position)
        with(holder.binding) {
            tvShareName.text = item.shareName
            tvPath.text = item.path
            val permission = if (item.isReadOnly) "只读" else "读写"
            tvPermission.text = if (item.isEnabled) permission else "$permission · 已禁用"
            btnEdit.setOnClickListener { onEditClick(item) }
            btnDelete.setOnClickListener { onDeleteClick(item) }
        }
    }

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<ShareConfig>() {
            override fun areItemsTheSame(oldItem: ShareConfig, newItem: ShareConfig) =
                oldItem.shareName.equals(newItem.shareName, ignoreCase = true)

            override fun areContentsTheSame(oldItem: ShareConfig, newItem: ShareConfig) =
                oldItem == newItem
        }
    }
}
