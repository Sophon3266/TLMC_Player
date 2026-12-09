package com.tlmc.player.ui.browser

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.tlmc.player.R
import com.tlmc.player.data.model.WebDavFile
import com.tlmc.player.util.FileUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class FileAdapter(
    private val folderCoverLoader: FolderCoverLoader,
    private val coroutineScope: CoroutineScope,
    private val onFileClick: (WebDavFile) -> Unit,
    private val onFileLongClick: (WebDavFile) -> Boolean
) : ListAdapter<WebDavFile, FileAdapter.FileViewHolder>(FileDiffCallback()) {

    companion object {
        private const val VIEW_TYPE_LIST = 0
        private const val VIEW_TYPE_GRID = 1
    }

    var isGridMode: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

    // 当前目录中匹配的专辑封面图片路径与大小（folder/album/cover 等），供同目录音频文件复用缩略图
    private var directoryCoverPath: String? = null
    private var directoryCoverSize: Long = -1L

    /**
     * 快速滚动时设为 true，暂停发起新的网络封面拉取（已命中本地缓存的仍立即展示）。
     */
    var isScrollThrottled: Boolean = false

    fun loadVisibleCovers(recyclerView: RecyclerView) {
        for (i in 0 until recyclerView.childCount) {
            val child = recyclerView.getChildAt(i) ?: continue
            val holder = recyclerView.getChildViewHolder(child) as? FileViewHolder ?: continue
            holder.triggerCoverLoadIfNeeded()
        }
    }

    override fun submitList(list: List<WebDavFile>?) {
        val preferred = list?.let { FolderCoverLoader.findPreferredCover(it) }
        directoryCoverPath = preferred?.path
        directoryCoverSize = preferred?.size ?: -1L
        super.submitList(list)
    }

    override fun submitList(list: List<WebDavFile>?, commitCallback: Runnable?) {
        val preferred = list?.let { FolderCoverLoader.findPreferredCover(it) }
        directoryCoverPath = preferred?.path
        directoryCoverSize = preferred?.size ?: -1L
        super.submitList(list, commitCallback)
    }

    override fun getItemViewType(position: Int): Int {
        return if (isGridMode) VIEW_TYPE_GRID else VIEW_TYPE_LIST
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FileViewHolder {
        val layoutRes = if (viewType == VIEW_TYPE_GRID) {
            R.layout.item_file_grid
        } else {
            R.layout.item_file
        }
        val view = LayoutInflater.from(parent.context).inflate(layoutRes, parent, false)
        return FileViewHolder(view)
    }

    override fun onBindViewHolder(holder: FileViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    override fun onViewRecycled(holder: FileViewHolder) {
        super.onViewRecycled(holder)
        holder.cancelCoverJob()
    }

    inner class FileViewHolder(
        itemView: View
    ) : RecyclerView.ViewHolder(itemView) {

        private val fileIcon: ImageView = itemView.findViewById(R.id.fileIcon)
        private val folderCover: ImageView? = itemView.findViewById(R.id.folderCover)
        private val fileName: TextView = itemView.findViewById(R.id.fileName)
        private val fileSize: TextView = itemView.findViewById(R.id.fileSize)
        private var coverJob: Job? = null
        private var boundPath: String? = null
        private var boundFile: WebDavFile? = null
        private var coverLoaded: Boolean = false

        fun cancelCoverJob() {
            coverJob?.cancel()
            coverJob = null
        }

        fun bind(file: WebDavFile) {
            cancelCoverJob()
            boundPath = file.path
            boundFile = file
            coverLoaded = false

            fileName.text = file.name
            fileIcon.scaleType = ImageView.ScaleType.FIT_CENTER
            fileIcon.setImageResource(FileUtils.getFileIcon(file))
            fileIcon.visibility = View.VISIBLE
            folderCover?.visibility = View.GONE

            val typedValue = android.util.TypedValue()
            itemView.context.theme.resolveAttribute(
                com.google.android.material.R.attr.colorPrimary,
                typedValue,
                true
            )
            fileIcon.imageTintList = android.content.res.ColorStateList.valueOf(typedValue.data)

            // 在列表模式下也支持清除之前的 tint/图片残留
            if (folderCover == null) {
                Glide.with(fileIcon).clear(fileIcon)
            } else {
                Glide.with(folderCover).clear(folderCover)
            }

            fileSize.text = if (file.isDirectory) {
                "文件夹"
            } else {
                FileUtils.formatFileSize(file.size)
            }

            itemView.setOnClickListener { onFileClick(file) }
            itemView.setOnLongClickListener { onFileLongClick(file) }

            val expectedPath = file.path
            val audioCoverPath = if (file.isAudio) directoryCoverPath else null
            if (file.isDirectory || file.isImage || audioCoverPath != null) {
                val cachedThumb = when {
                    file.isDirectory -> folderCoverLoader.getCachedCoverIfReady(expectedPath)
                    file.isImage -> folderCoverLoader.getCachedImageThumbnailIfReady(expectedPath)
                    audioCoverPath != null -> folderCoverLoader.getCachedImageThumbnailIfReady(audioCoverPath)
                    else -> null
                }
                if (cachedThumb != null) {
                    applyThumbFile(cachedThumb)
                    coverLoaded = true
                } else if (!isScrollThrottled) {
                    startCoverLoad(file, audioCoverPath)
                }
            }
        }

        fun triggerCoverLoadIfNeeded() {
            if (coverLoaded || coverJob?.isActive == true) return
            val file = boundFile ?: return
            val audioCoverPath = if (file.isAudio) directoryCoverPath else null
            if (file.isDirectory || file.isImage || audioCoverPath != null) {
                startCoverLoad(file, audioCoverPath)
            }
        }

        private fun startCoverLoad(file: WebDavFile, audioCoverPath: String?) {
            val expectedPath = file.path
            coverJob = coroutineScope.launch {
                val thumbFile = when {
                    file.isDirectory -> folderCoverLoader.getCoverFile(expectedPath)
                    file.isImage -> folderCoverLoader.getImageThumbnailFile(expectedPath, file.size)
                    audioCoverPath != null -> folderCoverLoader.getImageThumbnailFile(audioCoverPath, directoryCoverSize)
                    else -> null
                } ?: return@launch

                if (boundPath != expectedPath || bindingAdapterPosition == RecyclerView.NO_POSITION) {
                    return@launch
                }
                applyThumbFile(thumbFile)
                coverLoaded = true
            }
        }

        private fun applyThumbFile(thumbFile: java.io.File) {
            if (folderCover != null) {
                folderCover.visibility = View.VISIBLE
                fileIcon.visibility = View.GONE
                Glide.with(folderCover)
                    .load(thumbFile)
                    .centerCrop()
                    .into(folderCover)
            } else {
                fileIcon.imageTintList = null
                fileIcon.scaleType = ImageView.ScaleType.CENTER_CROP
                Glide.with(fileIcon)
                    .load(thumbFile)
                    .centerCrop()
                    .into(fileIcon)
            }
        }
    }

    class FileDiffCallback : DiffUtil.ItemCallback<WebDavFile>() {
        override fun areItemsTheSame(oldItem: WebDavFile, newItem: WebDavFile): Boolean {
            return oldItem.path == newItem.path
        }

        override fun areContentsTheSame(oldItem: WebDavFile, newItem: WebDavFile): Boolean {
            return oldItem == newItem
        }
    }
}
