package com.example.smbserver.camera;

import org.mp4parser.boxes.iso14496.part12.CompositionTimeToSample;
import org.mp4parser.boxes.iso14496.part12.SampleDependencyTypeBox;
import org.mp4parser.boxes.iso14496.part12.SubSampleInformationBox;
import org.mp4parser.boxes.sampleentry.SampleEntry;
import org.mp4parser.boxes.samplegrouping.GroupEntry;
import org.mp4parser.muxer.Edit;
import org.mp4parser.muxer.Sample;
import org.mp4parser.muxer.Track;
import org.mp4parser.muxer.TrackMetaData;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 用真实 RTP 时间戳推导出的逐帧时长覆盖封装库的固定帧率假设，
 * 并通过空编辑（elst）把轨道在时间轴上后移，用于音视频起始对齐。
 */
final class TimedTrack implements Track {

    /** 小于该值的起始偏移不生成编辑列表，避免无意义的 elst。 */
    private static final long MIN_DELAY_US = 5_000L;

    private final Track delegate;
    private final long[] durations;
    private final long delayUs;

    private TimedTrack(Track delegate, long[] durations, long delayUs) {
        this.delegate = delegate;
        this.durations = durations;
        this.delayUs = delayUs;
    }

    /**
     * 时长数组为 null 时回退到原 track 的时长；此时若仍有起始偏移，
     * 也必须保留，否则计算好的轨间对齐会被静默丢弃。
     */
    static Track wrap(Track delegate, long[] durations, long delayUs) {
        if (durations == null) {
            if (delayUs < MIN_DELAY_US) return delegate;
            return new TimedTrack(delegate, delegate.getSampleDurations(), delayUs);
        }
        if (delegate.getSamples().size() != durations.length) return null;
        return new TimedTrack(delegate, durations, delayUs);
    }

    @Override
    public List<SampleEntry> getSampleEntries() {
        return delegate.getSampleEntries();
    }

    @Override
    public long[] getSampleDurations() {
        return durations;
    }

    @Override
    public long getDuration() {
        long total = 0;
        for (long d : durations) total += d;
        return total;
    }

    @Override
    public List<CompositionTimeToSample.Entry> getCompositionTimeEntries() {
        return delegate.getCompositionTimeEntries();
    }

    @Override
    public long[] getSyncSamples() {
        return delegate.getSyncSamples();
    }

    @Override
    public List<SampleDependencyTypeBox.Entry> getSampleDependencies() {
        return delegate.getSampleDependencies();
    }

    @Override
    public TrackMetaData getTrackMetaData() {
        return delegate.getTrackMetaData();
    }

    @Override
    public String getHandler() {
        return delegate.getHandler();
    }

    @Override
    public List<Sample> getSamples() {
        return delegate.getSamples();
    }

    @Override
    public SubSampleInformationBox getSubsampleInformationBox() {
        return delegate.getSubsampleInformationBox();
    }

    @Override
    public String getName() {
        return delegate.getName();
    }

    @Override
    public List<Edit> getEdits() {
        if (delayUs < MIN_DELAY_US) {
            return delegate.getEdits();
        }
        // 空编辑（mediaTime=-1）把整条轨道在时间轴上后移，用于对齐两轨起始时间。
        long timescale = delegate.getTrackMetaData().getTimescale();
        double durationSec = getDuration() / (double) timescale;
        List<Edit> edits = new ArrayList<>(2);
        edits.add(new Edit(-1, timescale, 1.0, delayUs / 1_000_000.0));
        edits.add(new Edit(0, timescale, 1.0, durationSec));
        return edits;
    }

    @Override
    public Map<GroupEntry, long[]> getSampleGroups() {
        return delegate.getSampleGroups();
    }

    @Override
    public void close() throws IOException {
        delegate.close();
    }
}