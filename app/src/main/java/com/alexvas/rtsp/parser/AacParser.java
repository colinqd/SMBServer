package com.alexvas.rtsp.parser;

import android.annotation.SuppressLint;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import androidx.media3.common.util.ParsableBitArray;
import androidx.media3.common.util.ParsableByteArray;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

// https://tools.ietf.org/html/rfc3640
//          +---------+-----------+-----------+---------------+
//         | RTP     | AU Header | Auxiliary | Access Unit   |
//         | Header  | Section   | Section   | Data Section  |
//         +---------+-----------+-----------+---------------+
//
//                   <----------RTP Packet Payload----------->
//
// 本地维护版本：相比 5.3.0 上游实现，支持一个 RTP 包内包含多个完整 AAC AU
// （RFC 3640 §3.3.6），否则低码率音频会被整包丢弃。
// 不处理跨包分片（§3.3.5）。
@SuppressLint("UnsafeOptInUsageError")
public class AacParser {

    private static final String TAG = AacParser.class.getSimpleName();
    private static final boolean DEBUG = false;

    private final ParsableBitArray headerScratchBits;
    private final ParsableByteArray headerScratchBytes;

    private static final int MODE_LBR = 0;
    private static final int MODE_HBR = 1;

    // Number of bits for AAC AU sizes, indexed by mode (LBR and HBR)
    private static final int[] NUM_BITS_AU_SIZES = {6, 13};

    // Number of bits for AAC AU index(-delta), indexed by mode (LBR and HBR)
    private static final int[] NUM_BITS_AU_INDEX = {2, 3};

    private final int _aacMode;

    public AacParser(@Nullable String aacMode) {
        // "mode" may be missing in SDP fmtp
        _aacMode = "AAC-lbr".equalsIgnoreCase(aacMode) ? MODE_LBR : MODE_HBR;

        headerScratchBits = new ParsableBitArray();
        headerScratchBytes = new ParsableByteArray();
    }

    @NonNull
    public List<byte[]> processRtpPacketAndGetSamples(@NonNull byte[] data, int length) {
        if (DEBUG)
            Log.v(TAG, "processRtpPacketAndGetSamples(length=" + length + ")");
        int numBitsAuSize = NUM_BITS_AU_SIZES[_aacMode];
        int numBitsAuIndex = NUM_BITS_AU_INDEX[_aacMode];
        int auHeaderBits = numBitsAuSize + numBitsAuIndex;

        ParsableByteArray packet = new ParsableByteArray(data, length);

        int auHeadersLength = packet.readShort();
        int auHeadersLengthBytes = (auHeadersLength + 7) / 8;

        if (auHeadersLength < auHeaderBits || auHeadersLengthBytes > packet.bytesLeft()) {
            if (DEBUG)
                Log.w(TAG, "Malformed AU header section (auHeadersLength=" + auHeadersLength + ")");
            return Collections.emptyList();
        }

        int auHeadersCount = auHeadersLength / auHeaderBits;

        headerScratchBytes.reset(auHeadersLengthBytes);
        packet.readBytes(headerScratchBytes.getData(), 0, auHeadersLengthBytes);
        headerScratchBits.reset(headerScratchBytes.getData());

        int[] auSizes = new int[auHeadersCount];
        for (int i = 0; i < auHeadersCount; i++) {
            auSizes[i] = headerScratchBits.readBits(numBitsAuSize);
            // AU-index / AU-index-delta 仅用于保持位对齐。
            headerScratchBits.readBits(numBitsAuIndex);
        }

        List<byte[]> samples = new ArrayList<>(auHeadersCount);
        for (int i = 0; i < auHeadersCount; i++) {
            int auSize = auSizes[i];
            if (auSize <= 0 || auSize > packet.bytesLeft()) {
                if (DEBUG)
                    Log.w(TAG, "AU " + i + "/" + auHeadersCount + " size " + auSize
                            + " exceeds remaining payload " + packet.bytesLeft());
                break;
            }
            byte[] sample = new byte[auSize];
            System.arraycopy(packet.getData(), packet.getPosition(), sample, 0, auSize);
            packet.skipBytes(auSize);
            samples.add(sample);
        }
        return samples;
    }
}
