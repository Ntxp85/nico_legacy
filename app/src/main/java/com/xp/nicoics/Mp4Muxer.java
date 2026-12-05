package com.xp.nicoics;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal CMAF -> MP4 (non-fragmented) muxer for Android 2.x devices.
 *
 * The 2.x media frameworks (OpenCore on 2.1, early Stagefright on 2.2)
 * have no MPEG-TS demuxer, so the TS stream the player is fed on newer
 * devices fails PLAYER_INIT with PVMFErrCorrupt there and playback never
 * starts, however many segments are downloaded. H.264 + AAC in an MP4
 * container is supported by every Android player since 1.0, so on
 * API < 11 the engine writes a plain MP4 instead: ftyp, then the samples
 * as mdat (written while downloading), then the moov box at the end once
 * every sample table is known. The finished file is played locally.
 *
 * Consumes the same parsed samples as TsMuxer (TsMuxer.Sample lists), so
 * the download pipeline is shared; only the writer differs.
 */
public class Mp4Muxer {

    private static class Track {
        final TsMuxer.TrackInfo info;
        final List<Integer> sizes = new ArrayList<Integer>();
        final List<Long> dts = new ArrayList<Long>();
        final List<Long> cto = new ArrayList<Long>();
        final List<Boolean> keys = new ArrayList<Boolean>();
        final List<Long> chunkOffsets = new ArrayList<Long>();
        final List<Integer> chunkCounts = new ArrayList<Integer>();
        // Derived tables, computed once by prepareTables() and reused by
        // both the size pass and the write pass of the streamed moov.
        List<long[]> sttsRuns;
        List<long[]> cttsRuns;
        List<long[]> stscEntries;
        List<Integer> sync;
        Track(TsMuxer.TrackInfo info) { this.info = info; }
        long duration() {
            if (dts.isEmpty()) return 0;
            long last = dts.get(dts.size() - 1).longValue();
            long dur = (dts.size() >= 2)
                    ? last - dts.get(dts.size() - 2).longValue()
                    : info.timescale / 30;
            return last + dur;
        }
        long minCto() {
            long m = Long.MAX_VALUE;
            for (Long v : cto) m = Math.min(m, v.longValue());
            return cto.isEmpty() ? 0 : m;
        }
    }

    private final RandomAccessFile raf;
    private final Track video;
    private final Track audio;
    private final long mdatStart;

    public Mp4Muxer(File file, TsMuxer.TrackInfo videoInfo, TsMuxer.TrackInfo audioInfo)
            throws IOException {
        this.video = new Track(videoInfo);
        this.audio = (audioInfo != null) ? new Track(audioInfo) : null;
        raf = new RandomAccessFile(file, "rw");
        raf.setLength(0);
        // ftyp: 28-byte form proven to play on Android 2.x OpenCore.
        // A/B on the 2.1 emulator (same media, same moov/mdat, only the
        // ftyp changed): the proper 32-byte "ftyp" box (major brand isom,
        // minor 0x200, brands isom/iso2/avc1/mp41) fails setDataSource
        // with PVMFErrNotSupported (1,-4); this 28-byte box -- type
        // "isom", minor 0x200, brands isom/iso2/avc1/mp41, no major
        // brand field -- plays. The earlier comment claimed the opposite
        // (that a real ftyp was required); the file-play test proved it
        // backwards. Emit the proven bytes exactly; do not "fix" them.
        ByteArrayOutputStream ftyp = new ByteArrayOutputStream();
        writeU32(ftyp, 0); // patched by box()
        ftyp.write(new byte[]{'i', 's', 'o', 'm'}, 0, 4);
        writeU32(ftyp, 0x200);
        ftyp.write(new byte[]{'i', 's', 'o', 'm'}, 0, 4);
        ftyp.write(new byte[]{'i', 's', 'o', '2'}, 0, 4);
        ftyp.write(new byte[]{'a', 'v', 'c', '1'}, 0, 4);
        ftyp.write(new byte[]{'m', 'p', '4', '1'}, 0, 4);
        byte[] fb = ftyp.toByteArray();
        putU32(fb, 0, fb.length);
        raf.write(fb);
        // mdat header placeholder; the size is patched in finish().
        mdatStart = raf.getFilePointer();
        writeU32ToRaf(0);
        raf.write(new byte[]{'m', 'd', 'a', 't'}, 0, 4);
    }

    // OpenCore (Android 2.x) rejects MP4s whose chunks are whole segments
    // (hundreds of KB, ~200 samples each): its parser only accepts the
    // fine-grained interleaved chunk layout every real muxer writes.
    // NOTE (2026-12-02): the re-chunk experiment that "proved" this was
    // confounded -- the re-chunked file also carried the 28-byte isom
    // ftyp, and the ftyp-only A/B later showed the ftyp alone flips the
    // verdict. Small chunks + DTS order are kept (they match every real
    // muxer), but they are no longer claimed as the proven cause.
    private static final int MAX_CHUNK_BYTES = 65536;

    private Track openTrack;
    private long openChunkStart;
    private int openChunkCount;
    private long openChunkBytes;

    // Samples held across segment pairs so the file order stays globally
    // non-decreasing in presentation time. Merging each pair on its own
    // let a pair's trailing video samples overtake the next pair's
    // leading audio samples at every segment boundary (517 inversions in
    // sm9). NOTE (2026-12-02): whether inversions alone reject a file
    // was never isolated -- the inverted file also had the proper ftyp,
    // which the ftyp A/B later proved sufficient to refuse it. The
    // watermark merge is kept (DTS order matches every real muxer), but
    // it is no longer claimed as the proven cause. The held tail is a
    // few samples at most.
    private static class Seg {
        final List<TsMuxer.Sample> samples;
        final byte[] bytes;
        int pos;
        Seg(List<TsMuxer.Sample> s, byte[] b) { samples = s; bytes = b; }
        boolean has() { return pos < samples.size(); }
        TsMuxer.Sample peek() { return samples.get(pos); }
    }
    private final List<Seg> pendV = new ArrayList<Seg>();
    private final List<Seg> pendA = new ArrayList<Seg>();

    /** Append one segment pair's samples (same inputs as TsMuxer).
     *  The two tracks are interleaved by DTS into small chunks. */
    public void writeSegmentPair(byte[] vSeg, TsMuxer.SegmentSamples vSamples,
                                 byte[] aSeg, TsMuxer.SegmentSamples aSamples)
            throws IOException {
        if (vSamples != null && !vSamples.samples.isEmpty()) {
            pendV.add(new Seg(vSamples.samples, vSeg));
        }
        if (audio != null && aSamples != null && !aSamples.samples.isEmpty()) {
            pendA.add(new Seg(aSamples.samples, aSeg));
        }
        mergePending(false);
    }

    private static Seg firstNonEmpty(List<Seg> segs) {
        while (!segs.isEmpty() && !segs.get(0).has()) segs.remove(0);
        return segs.isEmpty() ? null : segs.get(0);
    }

    private static long lastDts(List<Seg> segs) {
        if (segs.isEmpty()) return Long.MIN_VALUE;
        Seg last = segs.get(segs.size() - 1);
        if (last.samples.isEmpty()) return Long.MIN_VALUE;
        return last.samples.get(last.samples.size() - 1).dts;
    }

    /** Merge the pending samples by DTS. When flush is false, only samples
     *  below a watermark are written: the watermark is the lower of the
     *  two tracks' high-water marks, less a 1s safety margin. The margin
     *  covers the segmenter's A/V drift across segment boundaries (the
     *  audio track's first sample of a pair can sit up to ~244ms before
     *  the previous pair's last audio sample in sm9), which the other
     *  track's max alone did not catch. At finish() everything flushes. */
    private void mergePending(boolean flush) throws IOException {
        long maxV = lastDts(pendV);
        long maxA = (audio == null) ? Long.MAX_VALUE : lastDts(pendA);
        long maxVus = (maxV == Long.MIN_VALUE) ? Long.MAX_VALUE
                : maxV * 1000000L / video.info.timescale;
        long maxAus = (maxA == Long.MIN_VALUE || maxA == Long.MAX_VALUE)
                ? Long.MAX_VALUE
                : maxA * 1000000L / audio.info.timescale;
        long watermarkUs = Math.min(maxVus, maxAus) - 1000000L;
        while (true) {
            Seg vs = firstNonEmpty(pendV);
            Seg as = (audio == null) ? null : firstNonEmpty(pendA);
            if (vs == null && as == null) break;
            boolean takeVideo;
            if (as == null) {
                takeVideo = true;
            } else if (vs == null) {
                takeVideo = false;
            } else {
                // Compare DTS across the two timescales without floats.
                long vLeft = vs.peek().dts * (long) audio.info.timescale;
                long aLeft = as.peek().dts * (long) video.info.timescale;
                takeVideo = vLeft <= aLeft;
            }
            if (takeVideo) {
                if (!flush && vs.peek().dts * 1000000L / video.info.timescale
                        > watermarkUs) {
                    break;
                }
                writeSample(video, vs.bytes, vs.peek());
                vs.pos++;
            } else {
                if (!flush && as.peek().dts * 1000000L / audio.info.timescale
                        > watermarkUs) {
                    break;
                }
                writeSample(audio, as.bytes, as.peek());
                as.pos++;
            }
        }
    }

    private void writeSample(Track t, byte[] seg, TsMuxer.Sample s) throws IOException {
        if (openTrack != t || openChunkBytes >= MAX_CHUNK_BYTES) {
            closeChunk();
            openTrack = t;
            openChunkStart = raf.getFilePointer();
            openChunkCount = 0;
            openChunkBytes = 0;
        }
        raf.write(seg, s.offset, s.size);
        openChunkCount++;
        openChunkBytes += s.size;
        t.sizes.add(Integer.valueOf(s.size));
        t.dts.add(Long.valueOf(s.dts));
        t.cto.add(Long.valueOf(s.cto));
        t.keys.add(Boolean.valueOf(s.key));
        // OpenCore (2.x) accepts only the fine interleave every real muxer
        // writes: one sample per video chunk, at most two per audio chunk.
        // Merging by DTS alone still grouped up to 9 video samples into one
        // chunk wherever the audio track lagged, and the player rejected
        // the file (PVMFErrNotSupported) although the tables were correct.
        if (t.info.video || openChunkCount >= 2) closeChunk();
    }

    private void closeChunk() {
        if (openTrack != null && openChunkCount > 0) {
            openTrack.chunkOffsets.add(Long.valueOf(openChunkStart));
            openTrack.chunkCounts.add(Integer.valueOf(openChunkCount));
        }
        openTrack = null;
        openChunkCount = 0;
        openChunkBytes = 0;
    }

    /** Write the moov box and patch the mdat size. Call once, on success.
     *  The moov is streamed straight to the file through a small buffer:
     *  the old code assembled it as nested ByteArrayOutputStreams and the
     *  copies (moov body + its copy + both traks held as byte arrays)
     *  tipped finish() into OutOfMemoryError on a 16MB Dalvik heap
     *  (crash.txt, 2026-12-02: ByteArrayOutputStream.toByteArray in box()). */
    public void finish() throws IOException {
        mergePending(true);
        closeChunk();
        prepareTables();
        long mdatEnd = raf.getFilePointer();
        Sink s = new Sink(raf);
        writeMoov(s);
        s.flush();
        long end = raf.getFilePointer();
        raf.seek(mdatStart);
        // The mdat box ends where the moov box begins; using the file end
        // here would swallow the moov into mdat and no player would find it.
        writeU32ToRaf(mdatEnd - mdatStart);
        raf.seek(end);
        raf.close();
    }

    /** Compute the per-track derived tables once (stts/ctts RLE runs,
     *  stsc entries, sync-sample list) for the size + write passes. */
    private void prepareTables() {
        prepareTrack(video);
        if (audio != null) prepareTrack(audio);
    }

    private void prepareTrack(Track t) {
        // stts runs
        List<long[]> runs = new ArrayList<long[]>();
        int n = t.dts.size();
        for (int i = 0; i < n; i++) {
            long dur;
            if (i + 1 < n) dur = t.dts.get(i + 1).longValue() - t.dts.get(i).longValue();
            else if (n >= 2) dur = t.dts.get(i).longValue() - t.dts.get(i - 1).longValue();
            else dur = t.info.timescale / 30;
            if (dur < 0) dur = 0;
            if (!runs.isEmpty() && runs.get(runs.size() - 1)[1] == dur) {
                runs.get(runs.size() - 1)[0]++;
            } else {
                runs.add(new long[]{1, dur});
            }
        }
        t.sttsRuns = runs;
        // ctts runs (video only; null when every offset is zero)
        if (t.info.video) {
            long min = t.minCto();
            List<long[]> cruns = new ArrayList<long[]>();
            boolean anyNonZero = false;
            for (int i = 0; i < t.cto.size(); i++) {
                long off = t.cto.get(i).longValue() - min;
                if (off != 0) anyNonZero = true;
                if (!cruns.isEmpty() && cruns.get(cruns.size() - 1)[1] == off) {
                    cruns.get(cruns.size() - 1)[0]++;
                } else {
                    cruns.add(new long[]{1, off});
                }
            }
            t.cttsRuns = anyNonZero ? cruns : null;
        } else {
            t.cttsRuns = null;
        }
        // stsc entries
        List<long[]> entries = new ArrayList<long[]>();
        for (int i = 0; i < t.chunkCounts.size(); i++) {
            long spc = t.chunkCounts.get(i).intValue();
            if (!entries.isEmpty() && entries.get(entries.size() - 1)[1] == spc) continue;
            entries.add(new long[]{i + 1, spc});
        }
        t.stscEntries = entries;
        // sync samples (video only; null when all samples are key)
        if (t.info.video) {
            List<Integer> sync = new ArrayList<Integer>();
            for (int i = 0; i < t.keys.size(); i++) {
                if (t.keys.get(i).booleanValue()) sync.add(Integer.valueOf(i + 1));
            }
            t.sync = (sync.isEmpty() || sync.size() == t.keys.size()) ? null : sync;
        } else {
            t.sync = null;
        }
    }

    /** Close without finishing (failed/cancelled download). */
    public void abort() {
        try { raf.close(); } catch (IOException ignored) {}
    }

    // ---------- moov construction ----------

    private long trackDurationMovie(Track t) {
        if (t.info.timescale <= 0) return 0;
        return (long) Math.round(t.duration() * 1000.0 / t.info.timescale);
    }

    // ---------- moov construction (streamed) ----------
    // Every box is written straight to the file through the Sink's 8KB
    // buffer; no box body is ever held as a byte array. Box sizes are
    // computed first (see the *Size methods), so each header can be
    // written before its body. Field order and values are unchanged
    // from the old byte-array builders.

    private void writeMoov(Sink s) throws IOException {
        long movieDur = trackDurationMovie(video);
        if (audio != null) movieDur = Math.max(movieDur, trackDurationMovie(audio));
        s.boxHeader("moov", moovBodySize(movieDur));
        writeMvhd(s, movieDur);
        writeTrak(s, video, 1, movieDur);
        if (audio != null) writeTrak(s, audio, 2, movieDur);
    }

    private long moovBodySize(long movieDur) {
        long n = 8 + 100; // mvhd box
        n += 8 + trakBodySize(video, movieDur);
        if (audio != null) n += 8 + trakBodySize(audio, movieDur);
        return n;
    }

    private long trakBodySize(Track t, long movieDur) {
        long n = 8 + 84; // tkhd box
        long minCto = t.minCto();
        if (t.info.video && minCto > 0) n += 8 + 28; // edts box
        n += 8 + mdiaBodySize(t);
        return n;
    }

    private long mdiaBodySize(Track t) {
        return (8 + 24) + (8 + 37) + (8 + minfBodySize(t));
    }

    private long minfBodySize(Track t) {
        long n = 8 + (t.info.video ? 12 : 8); // vmhd / smhd box
        n += 8 + 28; // dinf box
        n += 8 + stblBodySize(t);
        return n;
    }

    private long stblBodySize(Track t) {
        long n = 8 + stsdBodySize(t);
        n += 8 + (8 + 8L * t.sttsRuns.size());
        if (t.info.video) {
            if (t.sync != null) n += 8 + (8 + 4L * t.sync.size());
            if (t.cttsRuns != null) n += 8 + (8 + 8L * t.cttsRuns.size());
        }
        n += 8 + (8 + 12L * t.stscEntries.size());
        n += 8 + (12 + 4L * t.sizes.size());
        n += 8 + (8 + 4L * t.chunkOffsets.size());
        return n;
    }

    private long stsdBodySize(Track t) {
        if (t.info.video) {
            long avcC = 11L + t.info.sps.length + t.info.pps.length;
            return 8 + (8 + 78 + (8 + avcC));
        } else {
            return 8 + (8 + 28 + (8 + 31)); // esds body is 31 bytes
        }
    }

    private void writeMvhd(Sink s, long duration) throws IOException {
        s.boxHeader("mvhd", 100);
        s.u32(0); // version/flags
        s.u32(nowMp4());
        s.u32(nowMp4());
        s.u32(1000); // movie timescale
        s.u32(duration);
        s.u32(0x00010000); // rate 1.0
        s.u16(0x0100); // volume 1.0
        s.u16(0);
        s.u32(0); s.u32(0);
        // unity matrix
        s.u32(0x00010000); s.u32(0); s.u32(0);
        s.u32(0); s.u32(0x00010000); s.u32(0);
        s.u32(0); s.u32(0); s.u32(0x40000000);
        for (int i = 0; i < 6; i++) s.u32(0);
        s.u32(3); // next track id
    }

    private void writeTrak(Sink s, Track t, int trackId, long movieDur) throws IOException {
        s.boxHeader("trak", trakBodySize(t, movieDur));
        writeTkhd(s, t, trackId);
        long minCto = t.minCto();
        if (t.info.video && minCto > 0) {
            s.boxHeader("edts", 28);
            s.boxHeader("elst", 20);
            s.u32(0); // version/flags
            s.u32(1); // entry count
            s.u32(trackDurationMovie(t)); // segment duration (movie timescale)
            s.u32(minCto); // media time (track timescale)
            s.u16(1); // media rate integer
            s.u16(0); // reserved
        }
        writeMdia(s, t);
    }

    private void writeTkhd(Sink s, Track t, int trackId) throws IOException {
        s.boxHeader("tkhd", 84);
        s.u32(0x00000007); // version 0, flags: enabled | in_use | in_preview
        s.u32(nowMp4());
        s.u32(nowMp4());
        s.u32(trackId);
        s.u32(0); // reserved
        s.u32(trackDurationMovie(t));
        s.u32(0); s.u32(0); // reserved
        s.u16(0); // layer
        s.u16(0); // alternate group
        s.u16(t.info.video ? 0 : 0x0100); // volume (audio 1.0)
        s.u16(0); // reserved
        s.u32(0x00010000); s.u32(0); s.u32(0);
        s.u32(0); s.u32(0x00010000); s.u32(0);
        s.u32(0); s.u32(0); s.u32(0x40000000);
        if (t.info.video) {
            s.u32((long) t.info.width << 16);
            s.u32((long) t.info.height << 16);
        } else {
            s.u32(0);
            s.u32(0);
        }
    }

    private void writeMdia(Sink s, Track t) throws IOException {
        s.boxHeader("mdia", mdiaBodySize(t));
        writeMdhd(s, t);
        writeHdlr(s, t);
        writeMinf(s, t);
    }

    private void writeMdhd(Sink s, Track t) throws IOException {
        s.boxHeader("mdhd", 24);
        s.u32(0); // version/flags
        s.u32(nowMp4());
        s.u32(nowMp4());
        s.u32(t.info.timescale);
        s.u32(t.duration());
        s.u16(0x55C4); // language 'und'
        s.u16(0);
    }

    private void writeHdlr(Sink s, Track t) throws IOException {
        s.boxHeader("hdlr", 37);
        s.u32(0); // version/flags
        s.u32(0); // pre_defined
        s.ascii(t.info.video ? "vide" : "soun");
        s.u32(0); s.u32(0); s.u32(0);
        s.ascii(t.info.video ? "VideoHandler" : "SoundHandler");
        s.b(0);
    }

    private void writeMinf(Sink s, Track t) throws IOException {
        s.boxHeader("minf", minfBodySize(t));
        if (t.info.video) {
            s.boxHeader("vmhd", 12);
            s.u32(1); // version 0, flags 1
            s.u16(0); // graphicsmode
            s.u16(0); s.u16(0); s.u16(0); // opcolor
        } else {
            s.boxHeader("smhd", 8);
            s.u32(0);
            s.u16(0); // balance
            s.u16(0); // reserved
        }
        s.boxHeader("dinf", 28);
        s.boxHeader("dref", 20);
        s.u32(0);
        s.u32(1); // entry count
        s.boxHeader("url ", 4);
        s.u32(1); // version 0, flags 1 = self-contained
        writeStbl(s, t);
    }

    private void writeStbl(Sink s, Track t) throws IOException {
        s.boxHeader("stbl", stblBodySize(t));
        writeStsd(s, t);
        // stts
        s.boxHeader("stts", 8 + 8L * t.sttsRuns.size());
        s.u32(0);
        s.u32(t.sttsRuns.size());
        for (long[] r : t.sttsRuns) {
            s.u32(r[0]);
            s.u32(r[1]);
        }
        if (t.info.video) {
            if (t.sync != null) {
                s.boxHeader("stss", 8 + 4L * t.sync.size());
                s.u32(0);
                s.u32(t.sync.size());
                for (Integer i : t.sync) s.u32(i.intValue());
            }
            if (t.cttsRuns != null) {
                s.boxHeader("ctts", 8 + 8L * t.cttsRuns.size());
                s.u32(0); // version 0 (unsigned offsets; shifted so the minimum is 0)
                s.u32(t.cttsRuns.size());
                for (long[] r : t.cttsRuns) {
                    s.u32(r[0]);
                    s.u32(r[1]);
                }
            }
        }
        // stsc
        s.boxHeader("stsc", 8 + 12L * t.stscEntries.size());
        s.u32(0);
        s.u32(t.stscEntries.size());
        for (long[] e : t.stscEntries) {
            s.u32(e[0]); // first chunk
            s.u32(e[1]); // samples per chunk
            s.u32(1); // sample description index
        }
        // stsz
        s.boxHeader("stsz", 12 + 4L * t.sizes.size());
        s.u32(0);
        s.u32(0); // sample size (0 = per-sample table follows)
        s.u32(t.sizes.size());
        for (Integer sz : t.sizes) s.u32(sz.intValue());
        // stco
        s.boxHeader("stco", 8 + 4L * t.chunkOffsets.size());
        s.u32(0);
        s.u32(t.chunkOffsets.size());
        for (Long o : t.chunkOffsets) s.u32(o.longValue());
    }

    private void writeStsd(Sink s, Track t) throws IOException {
        s.boxHeader("stsd", stsdBodySize(t));
        s.u32(0); // version/flags
        s.u32(1); // entry count
        if (t.info.video) {
            long avcC = 11L + t.info.sps.length + t.info.pps.length;
            s.boxHeader("avc1", 78 + (8 + avcC));
            for (int i = 0; i < 6; i++) s.b(0);
            s.u16(1); // data reference index
            s.u16(0); s.u16(0); // version, revision
            s.u32(0); // vendor
            s.u32(0); // temporal quality
            s.u32(0); // spatial quality
            s.u16(t.info.width);
            s.u16(t.info.height);
            s.u32(0x00480000); // horiz resolution 72 dpi
            s.u32(0x00480000); // vert resolution
            s.u32(0); // data size
            s.u16(1); // frame count
            for (int i = 0; i < 32; i++) s.b(0); // compressor name
            s.u16(0x0018); // depth
            s.u16(0xFFFF); // pre_defined
            s.boxHeader("avcC", avcC);
            s.b(1); // configuration version
            s.b(t.info.sps[1]);
            s.b(t.info.sps[2]);
            s.b(t.info.sps[3]);
            s.b(0xFC | (t.info.nalLengthSize - 1));
            s.b(0xE0 | 1); // one SPS
            s.u16(t.info.sps.length);
            s.bytes(t.info.sps);
            s.b(1); // one PPS
            s.u16(t.info.pps.length);
            s.bytes(t.info.pps);
        } else {
            s.boxHeader("mp4a", 28 + (8 + 31));
            for (int i = 0; i < 6; i++) s.b(0);
            s.u16(1); // data reference index
            s.u16(0); s.u16(0); // version, revision
            s.u32(0); // vendor
            s.u16(t.info.aacChannels);
            s.u16(16); // sample size
            s.u16(0); // compression id
            s.u16(0); // packet size
            s.u32(((long) t.info.sampleRate) << 16);
            s.boxHeader("esds", 31);
            writeEsds(s, t);
        }
    }

    private void writeEsds(Sink s, Track t) throws IOException {
        // AudioSpecificConfig: object type (5 bits), rate index (4), channels (4)
        int asc = (t.info.aacObjectType << 11)
                | (t.info.aacSampleRateIndex << 7)
                | (t.info.aacChannels << 3);
        s.u32(0); // version/flags
        s.b(0x03); // ES_Descriptor
        s.b(3 + 15 + 4 + 3); // descriptor length
        s.u16(0); // ES_ID
        s.b(0); // flags
        s.b(0x04); // DecoderConfigDescriptor
        s.b(13);
        s.b(0x40); // objectTypeIndication: MPEG-4 AAC
        s.b(0x15); // streamType 5 (audio), reserved bit set
        s.u24(0); // bufferSizeDB
        s.u32(0); // max bitrate
        s.u32(0); // avg bitrate
        s.b(0x05); // DecoderSpecificInfo
        s.b(2);
        s.u16(asc);
        s.b(0x06); // SLConfigDescriptor
        s.b(1);
        s.b(2); // predefined
    }

    private byte[] avcC(Track t) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(1); // configuration version
        b.write(t.info.sps[1]);
        b.write(t.info.sps[2]);
        b.write(t.info.sps[3]);
        b.write(0xFC | (t.info.nalLengthSize - 1));
        b.write(0xE0 | 1); // one SPS
        writeU16(b, t.info.sps.length);
        b.write(t.info.sps, 0, t.info.sps.length);
        b.write(1); // one PPS
        writeU16(b, t.info.pps.length);
        b.write(t.info.pps, 0, t.info.pps.length);
        return b.toByteArray();
    }

    private byte[] esds(Track t) {
        // AudioSpecificConfig: object type (5 bits), rate index (4), channels (4)
        int asc = (t.info.aacObjectType << 11)
                | (t.info.aacSampleRateIndex << 7)
                | (t.info.aacChannels << 3);
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        writeU32(b, 0); // version/flags
        b.write(0x03); // ES_Descriptor
        b.write(3 + 15 + 4 + 3); // descriptor length
        writeU16(b, 0); // ES_ID
        b.write(0); // flags
        b.write(0x04); // DecoderConfigDescriptor
        b.write(13);
        b.write(0x40); // objectTypeIndication: MPEG-4 AAC
        b.write(0x15); // streamType 5 (audio), reserved bit set
        writeU24(b, 0); // bufferSizeDB
        writeU32(b, 0); // max bitrate
        writeU32(b, 0); // avg bitrate
        b.write(0x05); // DecoderSpecificInfo
        b.write(2);
        writeU16(b, asc);
        b.write(0x06); // SLConfigDescriptor
        b.write(1);
        b.write(2); // predefined
        return b.toByteArray();
    }

    private byte[] stts(Track t) throws IOException {
        // Run-length encode the per-sample durations (dts deltas).
        List<long[]> runs = new ArrayList<long[]>();
        int n = t.dts.size();
        for (int i = 0; i < n; i++) {
            long dur;
            if (i + 1 < n) dur = t.dts.get(i + 1).longValue() - t.dts.get(i).longValue();
            else if (n >= 2) dur = t.dts.get(i).longValue() - t.dts.get(i - 1).longValue();
            else dur = t.info.timescale / 30;
            if (dur < 0) dur = 0;
            if (!runs.isEmpty() && runs.get(runs.size() - 1)[1] == dur) {
                runs.get(runs.size() - 1)[0]++;
            } else {
                runs.add(new long[]{1, dur});
            }
        }
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        writeU32(b, 0);
        writeU32(b, runs.size());
        for (long[] r : runs) {
            writeU32(b, r[0]);
            writeU32(b, r[1]);
        }
        return b.toByteArray();
    }

    private byte[] stss(Track t) throws IOException {
        List<Integer> sync = new ArrayList<Integer>();
        for (int i = 0; i < t.keys.size(); i++) {
            if (t.keys.get(i).booleanValue()) sync.add(Integer.valueOf(i + 1));
        }
        if (sync.isEmpty() || sync.size() == t.keys.size()) return null; // all sync
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        writeU32(b, 0);
        writeU32(b, sync.size());
        for (Integer i : sync) writeU32(b, i.intValue());
        return b.toByteArray();
    }

    private byte[] ctts(Track t) throws IOException {
        long min = t.minCto();
        List<long[]> runs = new ArrayList<long[]>();
        boolean anyNonZero = false;
        for (int i = 0; i < t.cto.size(); i++) {
            long off = t.cto.get(i).longValue() - min;
            if (off != 0) anyNonZero = true;
            if (!runs.isEmpty() && runs.get(runs.size() - 1)[1] == off) {
                runs.get(runs.size() - 1)[0]++;
            } else {
                runs.add(new long[]{1, off});
            }
        }
        if (!anyNonZero) return null;
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        writeU32(b, 0); // version 0 (unsigned offsets; shifted so the minimum is 0)
        writeU32(b, runs.size());
        for (long[] r : runs) {
            writeU32(b, r[0]);
            writeU32(b, r[1]);
        }
        return b.toByteArray();
    }

    private byte[] stsc(Track t) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        List<long[]> entries = new ArrayList<long[]>();
        for (int i = 0; i < t.chunkCounts.size(); i++) {
            long spc = t.chunkCounts.get(i).intValue();
            if (!entries.isEmpty() && entries.get(entries.size() - 1)[1] == spc) continue;
            entries.add(new long[]{i + 1, spc});
        }
        writeU32(b, 0);
        writeU32(b, entries.size());
        for (long[] e : entries) {
            writeU32(b, e[0]); // first chunk
            writeU32(b, e[1]); // samples per chunk
            writeU32(b, 1); // sample description index
        }
        return b.toByteArray();
    }

    private byte[] stsz(Track t) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        writeU32(b, 0);
        writeU32(b, 0); // sample size (0 = per-sample table follows)
        writeU32(b, t.sizes.size());
        for (Integer s : t.sizes) writeU32(b, s.intValue());
        return b.toByteArray();
    }

    private byte[] stco(Track t) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        writeU32(b, 0);
        writeU32(b, t.chunkOffsets.size());
        for (Long o : t.chunkOffsets) writeU32(b, o.longValue());
        return b.toByteArray();
    }

    /** Buffered writer streaming straight to the RAF: the moov box is
     *  written through an 8KB buffer, so finish() holds no copy of it. */
    private static class Sink {
        private final RandomAccessFile raf;
        private final byte[] buf = new byte[8192];
        private int pos;
        Sink(RandomAccessFile raf) { this.raf = raf; }
        void flush() throws IOException {
            if (pos > 0) { raf.write(buf, 0, pos); pos = 0; }
        }
        void b(int v) throws IOException {
            if (pos == buf.length) flush();
            buf[pos++] = (byte) v;
        }
        void bytes(byte[] a) throws IOException { bytes(a, 0, a.length); }
        void bytes(byte[] a, int off, int len) throws IOException {
            while (len > 0) {
                int n = Math.min(len, buf.length - pos);
                if (n == 0) { flush(); continue; }
                System.arraycopy(a, off, buf, pos, n);
                pos += n; off += n; len -= n;
            }
        }
        void u32(long v) throws IOException {
            b((int) (v >> 24)); b((int) (v >> 16)); b((int) (v >> 8)); b((int) v);
        }
        void u16(int v) throws IOException { b(v >> 8); b(v); }
        void u24(int v) throws IOException { b(v >> 16); b(v >> 8); b(v); }
        void ascii(String s) throws IOException { bytes(s.getBytes("US-ASCII")); }
        void boxHeader(String type, long bodySize) throws IOException {
            u32(bodySize + 8);
            ascii(type);
        }
    }

    // ---------- byte helpers ----------

    private static long nowMp4() {
        return System.currentTimeMillis() / 1000L + 2082844800L; // 1904 epoch
    }

    private static byte[] box(String type, byte[] body) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        writeU32(b, body.length + 8);
        b.write(type.getBytes("US-ASCII"));
        b.write(body);
        return b.toByteArray();
    }

    private static void putU32(byte[] b, int off, long v) {
        b[off] = (byte) (v >> 24);
        b[off + 1] = (byte) (v >> 16);
        b[off + 2] = (byte) (v >> 8);
        b[off + 3] = (byte) v;
    }

    private static void writeU32(ByteArrayOutputStream b, long v) {
        b.write((byte) (v >> 24));
        b.write((byte) (v >> 16));
        b.write((byte) (v >> 8));
        b.write((byte) v);
    }

    private static void writeU24(ByteArrayOutputStream b, int v) {
        b.write((byte) (v >> 16));
        b.write((byte) (v >> 8));
        b.write((byte) v);
    }

    private static void writeU16(ByteArrayOutputStream b, int v) {
        b.write((byte) (v >> 8));
        b.write((byte) v);
    }

    private void writeU32ToRaf(long v) throws IOException {
        raf.write((byte) (v >> 24));
        raf.write((byte) (v >> 16));
        raf.write((byte) (v >> 8));
        raf.write((byte) v);
    }
}
