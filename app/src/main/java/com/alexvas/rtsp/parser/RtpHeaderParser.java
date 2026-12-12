package com.alexvas.rtsp.parser;

import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.alexvas.utils.NetUtils;

import java.io.IOException;
import java.io.InputStream;

public class RtpHeaderParser {

    private static final String TAG = RtpHeaderParser.class.getSimpleName();
    private static final boolean DEBUG = false;

    private final static int RTP_HEADER_SIZE = 12;
    private final static int RTCP_SR = 200;
    private final static int MAX_RTCP_PACKET_SIZE = 4096;
    /** NTP 纪元（1900-01-01）与 Unix 纪元之间的秒数。 */
    private final static long NTP_TO_UNIX_SECONDS = 2_208_988_800L;

    public static class RtpHeader {
        public int version;
        public int padding;
        public int extension;
        public int cc;
        public int marker;
        public int payloadType;
        public int sequenceNumber;
        public long timeStamp;
        public long ssrc;
        public int payloadSize;
        /** true 表示这是 RTCP 包，payloadSize 为 0，调用方无需再读负载。 */
        public boolean isRtcp;
        /** 仅 RTCP SR 有效：与 timeStamp 对应的 NTP 墙钟时间（微秒）。 */
        public boolean hasSenderReport;
        public long ntpTimestampUs;

        public long getTimestampMsec() {
            return (long)(timeStamp * 11.111111);
        }

        /**
         * 按该 track 的实际时钟频率把 RTP 时间戳换算为微秒。
         * 视频通常为 90000Hz，音频为采样率（如 44100Hz），不能用固定系数。
         */
        public long getTimestampUs(int clockRateHz) {
            if (clockRateHz <= 0) return 0;
            return (timeStamp & 0xFFFFFFFFL) * 1_000_000L / clockRateHz;
        }

        // If RTP header found, return 4 bytes of the header
        private static boolean searchForNextRtpHeader(@NonNull InputStream inputStream, @NonNull byte[] header /*out*/) throws IOException {
            if (header.length < 4)
                throw new IOException("Invalid allocated buffer size");

            int bytesRemaining = 100000; // 100 KB max to check
            boolean foundFirstByte = false;
            boolean foundSecondByte = false;
            byte[] oneByte = new byte[1];
            // Search for {0x24, channel} where channel is 0..3.
            // SETUP uses 0-1 for video and 2-3 for audio, so only accepting 0
            // silently discards every audio packet.
            do {
                if (bytesRemaining-- < 0)
                    return false;
                // Read 1 byte
                NetUtils.readData(inputStream, oneByte, 0, 1);
                if (foundFirstByte) {
                    // Found 0x24. Checking for 0x00-0x03.
                    if ((oneByte[0] & 0xFF) <= 0x03)
                        foundSecondByte = true;
                    else
                        foundFirstByte = false;
                }
                if (!foundFirstByte && oneByte[0] == 0x24) {
                    // Found 0x24
                    foundFirstByte = true;
                }
            } while (!foundSecondByte);
            header[0] = 0x24;
            header[1] = oneByte[0];
            // Read 2 bytes more (packet size)
            NetUtils.readData(inputStream, header, 2, 2);
            return true;
        }

        @Nullable
        private static RtpHeader parseData(@NonNull byte[] header, int packetSize) {
            RtpHeader rtpHeader = new RtpHeader();
            rtpHeader.version = (header[0] & 0xFF) >> 6;
            if (rtpHeader.version != 2) {
                if (DEBUG)
                    Log.e(TAG,"Not a RTP packet (" + rtpHeader.version + ")");
                return null;
            }

            // 80 60 40 91 fd ab d4 2a
            // 80 c8 00 06
            rtpHeader.padding = (header[0] & 0x20) >> 5; // 0b00100100
            rtpHeader.extension = (header[0] & 0x10) >> 4;
            rtpHeader.marker = (header[1] & 0x80) >> 7;
            rtpHeader.payloadType = header[1] & 0x7F;
            rtpHeader.sequenceNumber = (header[3] & 0xFF) + ((header[2] & 0xFF) << 8);
            rtpHeader.timeStamp = (header[7] & 0xFF) + ((header[6] & 0xFF) << 8) + ((header[5] & 0xFF) << 16) + ((header[4] & 0xFF) << 24) & 0xffffffffL;
            rtpHeader.ssrc = (header[11] & 0xFF) + ((header[10] & 0xFF) << 8) + ((header[9] & 0xFF) << 16) + ((header[8] & 0xFF) << 24) & 0xffffffffL;
            rtpHeader.payloadSize = packetSize - RTP_HEADER_SIZE;
            return rtpHeader;
        }

        private static int getPacketSize(@NonNull byte[] header) {
            int packetSize = ((header[2] & 0xFF) << 8) | (header[3] & 0xFF);
            if (DEBUG)
                Log.d(TAG, "Packet size: " + packetSize);
            return packetSize;
        }

        public void dumpHeader() {
            Log.d("RTP","\t\tRTP header version: " + version
                    + ", padding: " + padding
                    + ", ext: " + extension
                    + ", cc: " + cc
                    + ", marker: " + marker
                    + ", payload type: " + payloadType
                    + ", seq num: " + sequenceNumber
                    + ", ts: " + timeStamp
                    + ", ssrc: " + ssrc
                    + ", payload size: " + payloadSize);
        }
    }

    @Nullable
    public static RtpHeader readHeader(@NonNull InputStream inputStream) throws IOException {
        // 24 01 00 1c 80 c8 00 06  7f 1d d2 c4
        // 24 01 00 1c 80 c8 00 06  13 9b cf 60
        // 24 02 01 12 80 e1 01 d2  00 07 43 f0
        byte[] header = new byte[RTP_HEADER_SIZE];
        // Skip 4 bytes (TCP only). No those bytes in UDP.
        NetUtils.readData(inputStream, header, 0, 4);
        if (DEBUG && header[0] == 0x24)
            Log.d(TAG, header[1] == 0 ? "RTP packet" : "RTCP packet");

        int packetSize = RtpHeader.getPacketSize(header);
        if (DEBUG)
            Log.d(TAG, "Packet size: " + packetSize);

        // interleaved 通道：0/1 为视频 RTP/RTCP，2/3 为音频 RTP/RTCP。
        // 奇数通道是 RTCP，必须整包读掉，不能当成 RTP 解析。
        if ((header[1] & 0x01) == 1)
            return readRtcpPacket(inputStream, packetSize);

        if (NetUtils.readData(inputStream, header, 0, header.length) == header.length) {
            RtpHeader rtpHeader = RtpHeader.parseData(header, packetSize);
            if (rtpHeader == null) {
                // Header not found. Possible keep-alive response. Search for another RTP header.
                boolean foundHeader = RtpHeader.searchForNextRtpHeader(inputStream, header);
                if (foundHeader) {
                    packetSize = RtpHeader.getPacketSize(header);
                    if ((header[1] & 0x01) == 1)
                        return readRtcpPacket(inputStream, packetSize);
                    if (NetUtils.readData(inputStream, header, 0, header.length) == header.length)
                        return RtpHeader.parseData(header, packetSize);
                }
            } else {
                return rtpHeader;
            }
        }
        return null;
    }

    /**
     * 读取一个 RTCP 包。只有 SR（发送者报告）带 NTP 时间与对应 RTP 时间戳，
     * 其余类型（RR/SDES/BYE）读掉即可，返回的 header 里 isRtcp 为 true。
     */
    @NonNull
    private static RtpHeader readRtcpPacket(@NonNull InputStream inputStream, int packetSize) throws IOException {
        if (packetSize <= 0 || packetSize > MAX_RTCP_PACKET_SIZE)
            throw new IOException("Invalid RTCP packet size " + packetSize);
        byte[] packet = new byte[packetSize];
        NetUtils.readData(inputStream, packet, 0, packetSize);
        RtpHeader header = new RtpHeader();
        header.isRtcp = true;
        header.payloadSize = 0;
        header.version = (packet[0] & 0xFF) >> 6;
        fillSenderReport(packet, packetSize, header);
        return header;
    }

    /**
     * 解析首个 SR 的 SSRC / NTP 时间 / RTP 时间戳。
     * 复合包首包不是 SR、长度不足或 NTP 值无效时返回 false，不改动 header。
     */
    static boolean fillSenderReport(@NonNull byte[] packet, int packetSize, @NonNull RtpHeader header) {
        if (packetSize < 28) return false;
        if ((packet[1] & 0xFF) != RTCP_SR) return false;
        long ssrc = readU32(packet, 4);
        long ntpSeconds = readU32(packet, 8);
        long ntpFraction = readU32(packet, 12);
        if (ntpSeconds < NTP_TO_UNIX_SECONDS) return false;
        header.ssrc = ssrc;
        header.timeStamp = readU32(packet, 16);
        header.ntpTimestampUs = (ntpSeconds - NTP_TO_UNIX_SECONDS) * 1_000_000L
                + ((ntpFraction * 1_000_000L) >> 32);
        header.hasSenderReport = true;
        return true;
    }

    private static long readU32(@NonNull byte[] data, int offset) {
        return ((data[offset] & 0xFFL) << 24)
                | ((data[offset + 1] & 0xFFL) << 16)
                | ((data[offset + 2] & 0xFFL) << 8)
                | (data[offset + 3] & 0xFFL);
    }
}
