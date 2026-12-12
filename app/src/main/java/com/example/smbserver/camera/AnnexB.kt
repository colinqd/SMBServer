package com.example.smbserver.camera

/** 最小 Annex-B 工具：统一起始码并分离 NAL，不修改 NAL 内容。 */
object AnnexB {

    data class Nal(val type: Int, val data: ByteArray)

    fun split(data: ByteArray, offset: Int, length: Int): List<Nal> {
        if (length <= 0 || offset < 0 || offset + length > data.size) return emptyList()
        val limit = offset + length
        val starts = ArrayList<Int>()
        var i = offset
        while (i + 2 < limit) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                when {
                    data[i + 2] == 1.toByte() -> {
                        starts += i + 3
                        i += 3
                        continue
                    }
                    i + 3 < limit && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> {
                        starts += i + 4
                        i += 4
                        continue
                    }
                }
            }
            i++
        }

        if (starts.isEmpty()) {
            val raw = data.copyOfRange(offset, limit)
            val header = raw.firstOrNull()?.toInt() ?: return emptyList()
            return listOf(Nal(header and 0x1F, raw))
        }

        val result = ArrayList<Nal>(starts.size)
        for ((index, start) in starts.withIndex()) {
            val end = if (index + 1 < starts.size) {
                prefixStart(data, starts[index + 1], offset)
            } else {
                limit
            }
            var nalEnd = end
            while (nalEnd > start && data[nalEnd - 1] == 0.toByte()) nalEnd--
            if (nalEnd <= start) continue
            val raw = data.copyOfRange(start, nalEnd)
            result += Nal(raw[0].toInt() and 0x1F, raw)
        }
        return result
    }

    fun withStartCode(nal: ByteArray): ByteArray {
        val (offset, length) = startCodePrefix(nal, 0, nal.size)
        if (offset == 4 && length == nal.size) return nal
        if (offset == 3 && length == nal.size) {
            val result = ByteArray(nal.size + 1)
            result[3] = 1
            System.arraycopy(nal, 3, result, 4, nal.size - 3)
            return result
        }
        val result = ByteArray(4 + nal.size)
        result[3] = 1
        System.arraycopy(nal, 0, result, 4, nal.size)
        return result
    }

    private fun startCodePrefix(data: ByteArray, offset: Int, length: Int): Pair<Int, Int> {
        if (length >= 4 && data[offset] == 0.toByte() && data[offset + 1] == 0.toByte() &&
            data[offset + 2] == 0.toByte() && data[offset + 3] == 1.toByte()
        ) {
            return 4 to length
        }
        if (length >= 3 && data[offset] == 0.toByte() && data[offset + 1] == 0.toByte() &&
            data[offset + 2] == 1.toByte()
        ) {
            return 3 to length
        }
        return 0 to length
    }

    private fun prefixStart(data: ByteArray, nalHeaderPosition: Int, offset: Int): Int {
        val three = nalHeaderPosition - 3
        val four = nalHeaderPosition - 4
        return when {
            four >= offset && data[four] == 0.toByte() && data[four + 1] == 0.toByte() &&
                data[four + 2] == 0.toByte() && data[four + 3] == 1.toByte() -> four
            three >= offset && data[three] == 0.toByte() && data[three + 1] == 0.toByte() &&
                data[three + 2] == 1.toByte() -> three
            else -> nalHeaderPosition
        }
    }
}
