package com.example.smbserver.camera

import org.mp4parser.ParsableBox
import org.mp4parser.boxes.iso14496.part12.EditBox
import org.mp4parser.boxes.iso14496.part12.EditListBox
import org.mp4parser.muxer.Movie
import org.mp4parser.muxer.Track
import org.mp4parser.muxer.builder.DefaultMp4Builder

/**
 * DefaultMp4Builder 写 elst 时用的是 Movie.getTimescale()（首条轨的时间刻度），
 * 而 mvhd 用的是 getTimescale(movie)（各轨 timescale 的最小公倍数）。
 * 两者不一致时空编辑的时长会按错误刻度写入（实测 173ms 被写成 0.09ms），
 * 这里改成与 mvhd 一致的时间刻度。
 */
class AlignedMp4Builder : DefaultMp4Builder() {

    override fun createEdts(track: Track, movie: Movie): ParsableBox? {
        val edits = track.edits
        if (edits.isNullOrEmpty()) return null
        val movieTimescale = getTimescale(movie)
        val trackTimescale = track.trackMetaData.timescale
        val elst = EditListBox()
        elst.version = 0
        elst.entries = edits.map { edit ->
            val scale = if (edit.timeScale > 0L) edit.timeScale else trackTimescale
            EditListBox.Entry(
                elst,
                Math.round(edit.segmentDuration * movieTimescale),
                edit.mediaTime * trackTimescale / scale,
                edit.mediaRate
            )
        }
        val edts = EditBox()
        edts.addBox(elst)
        return edts
    }
}