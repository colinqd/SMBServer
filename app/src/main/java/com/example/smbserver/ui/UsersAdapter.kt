package com.example.smbserver.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.smbserver.databinding.ItemUserBinding
import com.example.smbserver.model.PermissionLevel
import com.example.smbserver.model.UserConfig

class UsersAdapter(
    private val onEditClick: (UserConfig) -> Unit,
    private val onDeleteClick: (UserConfig) -> Unit
) : ListAdapter<UserConfig, UsersAdapter.ViewHolder>(DIFF) {

    class ViewHolder(val binding: ItemUserBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder = ViewHolder(
        ItemUserBinding.inflate(LayoutInflater.from(parent.context), parent, false)
    )

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = getItem(position)
        with(holder.binding) {
            tvUsername.text = item.username
            tvPermission.text = permissionLabel(item.permissionLevel)
            btnEdit.setOnClickListener { onEditClick(item) }
            btnDelete.setOnClickListener { onDeleteClick(item) }
        }
    }

    companion object {
        fun permissionLabel(level: PermissionLevel): String = when (level) {
            PermissionLevel.READ_ONLY -> "只读"
            PermissionLevel.READ_WRITE -> "读写"
            PermissionLevel.FULL_CONTROL -> "完全控制"
        }

        private val DIFF = object : DiffUtil.ItemCallback<UserConfig>() {
            override fun areItemsTheSame(oldItem: UserConfig, newItem: UserConfig) =
                oldItem.username == newItem.username

            override fun areContentsTheSame(oldItem: UserConfig, newItem: UserConfig) =
                oldItem == newItem
        }
    }
}
