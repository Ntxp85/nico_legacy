/* Minimal FFmpeg software-decoding player for nico legacy (experimental).
 *
 * Purpose: proof-of-concept on Android 2.x hardware (Snapdragon S1 class)
 * where the stock MediaPlayer has no MPEG-TS demuxer and rejects some
 * H.264 profiles. Decodes H.264 + AAC from a local file with FFmpeg 3.4
 * (LGPL build: no GPL components), video out as RGB565 into a Java
 * direct ByteBuffer (drawn to a Bitmap), audio out as PCM s16 via
 * byte[] (written to AudioTrack by Java). A/V sync lives in Java,
 * driven by the AudioTrack playback head.
 *
 * One instance at a time is assumed (the handle is an opaque pointer,
 * but the UI never opens two).
 */
#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <pthread.h>
#include <android/log.h>
#define FFLOG(...) __android_log_print(ANDROID_LOG_INFO, "ffplayer", __VA_ARGS__)
#include <libavformat/avformat.h>
#include <libavcodec/avcodec.h>
#include <libavutil/imgutils.h>
#include <libavutil/mem.h>
#include <libswscale/swscale.h>
#include <libswresample/swresample.h>

typedef struct PacketNode {
    AVPacket pkt;
    struct PacketNode *next;
} PacketNode;

typedef struct PacketQueue {
    PacketNode *first, *last;
    int nb_packets;
    int size_bytes;
    pthread_mutex_t mutex;
    pthread_cond_t cond;
    int abort;
} PacketQueue;

typedef struct Player {
    AVFormatContext *fmt;
    int v_idx, a_idx;
    AVCodecContext *vdec, *adec;
    struct SwsContext *sws;
    struct SwrContext *swr;
    PacketQueue vq, aq;
    pthread_t demux_tid;
    int demux_started;
    volatile int eof;          /* demux reached end of file */
    /* video: one decoded frame held ahead */
    AVFrame *next_frame;
    int64_t next_pts_ms;
    int next_valid;
    int video_eof;
    /* audio: decoded PCM pending delivery */
    uint8_t *pcm;
    int pcm_len, pcm_cap, pcm_pos;
    int audio_eof;
    int out_rate;
    int64_t duration_ms;
    /* growing-file (tail-follow) input via custom AVIO */
    FILE *fp;
    AVIOContext *avio;
    char marker[512];       /* while this file exists, EOF means "wait" */
    volatile int stop;
    /* streaming TS reads are rounded down to whole 188-byte packets
     * (a torn packet makes the TS demuxer lose sync); the tail bytes
     * wait here for the rest of the packet to be written */
    uint8_t carry[188];
    int carry_len;
    int ts_align;
    /* light decode (low-spec devices): frame / loop-filter skipping,
     * requested by Java at open time. lowres stays 0: this FFmpeg
     * build's H.264 decoder ignores it (see the light block below). */
    int light;
    int lowres;
    /* output dimensions: the decoded frames' real size, as peeked
     * from the first frame. The Java Bitmap + sws context are built
     * from these, never blindly from the codec context. */
    int out_w, out_h, out_fmt;
    int sws_src_w, sws_src_h, sws_src_fmt;
    int log_fw, log_fh; /* last frame size logged at commit time */
} Player;

/* Blocking read for a file that is still being written by the download
 * engine: when fread hits the current end and the marker file exists,
 * wait and retry instead of reporting EOF. Lets playback start after
 * the first segments instead of after the full download. */
static int ff_read_packet(void *opaque, uint8_t *buf, int size) {
    Player *p = (Player *) opaque;
    if (!p->ts_align) {
        for (;;) {
            size_t n = fread(buf, 1, size, p->fp);
            if (n > 0) return (int) n;
            if (p->stop) return AVERROR_EOF;
            if (p->marker[0] && access(p->marker, F_OK) == 0) {
                clearerr(p->fp);
                usleep(200 * 1000);
                continue;
            }
            return AVERROR_EOF;
        }
    }
    /* Streaming TS: never hand the demuxer a torn packet. Assemble
     * carry + fresh bytes and return only whole 188-byte packets;
     * while the marker exists, a short file means "the writer has
     * not caught up yet", never EOF. (Returning a partial packet —
     * or a plain EOF — here is what used to kill playback at the
     * end of the first segment, ~0:04 in.) */
    for (;;) {
        if (p->stop) return AVERROR_EOF;
        int have = p->carry_len;
        if (have > 0) memcpy(buf, p->carry, have);
        size_t n = fread(buf + have, 1, (size_t) (size - have), p->fp);
        int total = have + (int) n;
        int whole = (total / 188) * 188;
        if (whole > 0) {
            p->carry_len = total - whole;
            if (p->carry_len > 0) memcpy(p->carry, buf + whole, (size_t) p->carry_len);
            return whole;
        }
        p->carry_len = total;
        if (total > 0) memcpy(p->carry, buf, (size_t) total);
        if (p->marker[0] && access(p->marker, F_OK) == 0) {
            clearerr(p->fp);
            usleep(200 * 1000);
            continue;
        }
        if (p->stop) return AVERROR_EOF;
        if (total > 0) { /* final partial packet at true EOF */
            p->carry_len = 0;
            return total;
        }
        return AVERROR_EOF;
    }
}

static int64_t ff_seek(void *opaque, int64_t offset, int whence) {
    Player *p = (Player *) opaque;
    int w = whence & ~AVSEEK_FORCE;
    if (w == AVSEEK_SIZE) {
        /* Must not disturb the current position: FFmpeg calls this
         * mid-stream and keeps reading afterwards. */
        off_t cur = ftello(p->fp);
        if (cur < 0) return -1;
        if (fseeko(p->fp, 0, SEEK_END) != 0) return -1;
        off_t sz = ftello(p->fp);
        fseeko(p->fp, cur, SEEK_SET);
        clearerr(p->fp);
        return (int64_t) sz;
    }
    int base = (w == SEEK_SET) ? SEEK_SET : (w == SEEK_CUR) ? SEEK_CUR : SEEK_END;
    if (fseeko(p->fp, (off_t) offset, base) != 0) return -1;
    clearerr(p->fp);
    return (int64_t) ftello(p->fp);
}

static void pq_init(PacketQueue *q) {
    memset(q, 0, sizeof(*q));
    pthread_mutex_init(&q->mutex, NULL);
    pthread_cond_init(&q->cond, NULL);
}

static int pq_put(PacketQueue *q, AVPacket *pkt) {
    PacketNode *n = (PacketNode *) av_malloc(sizeof(PacketNode));
    if (!n) return -1;
    n->pkt = *pkt;
    n->next = NULL;
    pthread_mutex_lock(&q->mutex);
    if (!q->last) q->first = n; else q->last->next = n;
    q->last = n;
    q->nb_packets++;
    q->size_bytes += pkt->size;
    pthread_cond_signal(&q->cond);
    pthread_mutex_unlock(&q->mutex);
    return 0;
}

/* Returns 1 = packet, 0 = timeout/none yet, -1 = abort. */
static int pq_get(PacketQueue *q, AVPacket *pkt, int block_ms) {
    int ret = 0;
    pthread_mutex_lock(&q->mutex);
    for (;;) {
        if (q->abort) { ret = -1; break; }
        if (q->first) {
            PacketNode *n = q->first;
            q->first = n->next;
            if (!q->first) q->last = NULL;
            q->nb_packets--;
            q->size_bytes -= n->pkt.size;
            *pkt = n->pkt;
            av_free(n);
            ret = 1;
            break;
        }
        if (block_ms == 0) { ret = 0; break; }
        struct timespec ts;
        clock_gettime(CLOCK_REALTIME, &ts);
        ts.tv_nsec += block_ms * 1000000L;
        if (ts.tv_nsec >= 1000000000L) { ts.tv_sec++; ts.tv_nsec -= 1000000000L; }
        pthread_cond_timedwait(&q->cond, &q->mutex, &ts);
    }
    pthread_mutex_unlock(&q->mutex);
    return ret;
}

static void pq_flush(PacketQueue *q) {
    pthread_mutex_lock(&q->mutex);
    PacketNode *n = q->first;
    while (n) {
        PacketNode *next = n->next;
        av_packet_unref(&n->pkt);
        av_free(n);
        n = next;
    }
    q->first = q->last = NULL;
    q->nb_packets = 0;
    q->size_bytes = 0;
    pthread_mutex_unlock(&q->mutex);
}

static void pq_abort(PacketQueue *q) {
    pthread_mutex_lock(&q->mutex);
    q->abort = 1;
    pthread_cond_signal(&q->cond);
    pthread_mutex_unlock(&q->mutex);
}

static void *demux_thread(void *arg) {
    Player *p = (Player *) arg;
    int err_count = 0;
    for (;;) {
        /* crude flow control: don't run more than ~8MB ahead per queue
         * (doubled from 4MB: on the 1-core target the download arrives
         * in bursts, and a deeper cushion means fewer visible stalls
         * while chasing a growing file) */
        if (p->vq.size_bytes > 8 * 1024 * 1024 || p->aq.size_bytes > 4 * 1024 * 1024) {
            struct timespec ts = {0, 10 * 1000 * 1000};
            nanosleep(&ts, NULL);
            if (p->vq.abort || p->aq.abort) break;
            continue;
        }
        AVPacket pkt;
        int r = av_read_frame(p->fmt, &pkt);
        if (r < 0) {
            /* While the download marker exists, an error/EOF from the
             * demuxer is transient (writer gap, sync slip): the old
             * code declared EOF on the first one and playback froze
             * at the end of the buffered data (~0:04). Retry for a
             * while instead; only a finished download makes it final. */
            if (p->marker[0] && !p->stop && !p->vq.abort && !p->aq.abort
                    && access(p->marker, F_OK) == 0 && ++err_count <= 50) {
                struct timespec ts2 = {0, 300 * 1000 * 1000};
                nanosleep(&ts2, NULL);
                continue;
            }
            p->eof = 1;
            /* wake any waiters so they can drain */
            pthread_mutex_lock(&p->vq.mutex);
            pthread_cond_signal(&p->vq.cond);
            pthread_mutex_unlock(&p->vq.mutex);
            pthread_mutex_lock(&p->aq.mutex);
            pthread_cond_signal(&p->aq.cond);
            pthread_mutex_unlock(&p->aq.mutex);
            break;
        }
        err_count = 0;
        if (pkt.stream_index == p->v_idx) {
            if (pq_put(&p->vq, &pkt) < 0) av_packet_unref(&pkt);
        } else if (pkt.stream_index == p->a_idx) {
            if (pq_put(&p->aq, &pkt) < 0) av_packet_unref(&pkt);
        } else {
            av_packet_unref(&pkt);
        }
        if (p->vq.abort || p->aq.abort) break;
    }
    return NULL;
}

static int64_t frame_pts_ms(Player *p, AVFrame *f, int idx) {
    int64_t ts = f->best_effort_timestamp;
    if (ts == AV_NOPTS_VALUE) ts = f->pts;
    if (ts == AV_NOPTS_VALUE) return 0;
    AVStream *st = p->fmt->streams[idx];
    return (int64_t) (ts * av_q2d(st->time_base) * 1000.0);
}

JNIEXPORT jlong JNICALL
Java_com_xp_nicoics_FFPlayer_nativeOpen(JNIEnv *env, jclass cls, jstring jpath, jstring jmarker, jint light) {
    FFLOG("nativeOpen enter");
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    if (!path) return 0;
    FFLOG("calling avcodec_register_all");
    avcodec_register_all();
    FFLOG("avcodec_register_all done, calling av_register_all");
    av_register_all();
    FFLOG("av_register_all done");
    Player *p = (Player *) calloc(1, sizeof(Player));
    if (!p) { (*env)->ReleaseStringUTFChars(env, jpath, path); return 0; }
    p->v_idx = -1;
    p->a_idx = -1;
    p->light = light ? 1 : 0;
    p->out_fmt = -1;
    p->sws_src_fmt = -1;
    pq_init(&p->vq);
    pq_init(&p->aq);
    if (jmarker) {
        const char *mk = (*env)->GetStringUTFChars(env, jmarker, NULL);
        if (mk) {
            strncpy(p->marker, mk, sizeof(p->marker) - 1);
            p->marker[sizeof(p->marker) - 1] = '\0';
            (*env)->ReleaseStringUTFChars(env, jmarker, mk);
        }
    }
    p->ts_align = (p->marker[0] != '\0');
    /* All input goes through the custom AVIO (ff_read_packet /
     * ff_seek): for a growing file it waits at the current end
     * instead of reporting EOF, which is what makes tail-follow
     * playback possible at all. (An earlier build defined these
     * callbacks but never wired them up, so the demuxer ran on the
     * plain file, hit EOF at the end of the first segment and
     * playback froze at ~0:04.) */
    p->fp = fopen(path, "rb");
    if (!p->fp) goto fail;
    {
        unsigned char *iobuf = (unsigned char *) av_malloc(32768 + 64);
        if (!iobuf) goto fail;
        p->avio = avio_alloc_context(iobuf, 32768, 0, p,
                                     ff_read_packet, NULL, ff_seek);
        if (!p->avio) { av_free(iobuf); goto fail; }
    }
    p->fmt = avformat_alloc_context();
    if (!p->fmt) goto fail;
    p->fmt->pb = p->avio;
    p->fmt->flags |= AVFMT_FLAG_CUSTOM_IO;
    FFLOG("open input %s (marker=%s)", path, p->marker[0] ? p->marker : "-");
    if (avformat_open_input(&p->fmt, path, NULL, NULL) < 0) goto fail;
    FFLOG("opened, finding stream info");
    if (avformat_find_stream_info(p->fmt, NULL) < 0) goto fail;
    FFLOG("stream info ok, nb_streams=%d", p->fmt->nb_streams);
    p->duration_ms = (p->fmt->duration == AV_NOPTS_VALUE) ? -1
        : (int64_t) (p->fmt->duration / (AV_TIME_BASE / 1000));
    int i;
    for (i = 0; i < (int) p->fmt->nb_streams; i++) {
        AVCodecParameters *par = p->fmt->streams[i]->codecpar;
        if (par->codec_type == AVMEDIA_TYPE_VIDEO && p->v_idx < 0) p->v_idx = i;
        else if (par->codec_type == AVMEDIA_TYPE_AUDIO && p->a_idx < 0) p->a_idx = i;
    }
    if (p->v_idx >= 0) {
        AVCodecParameters *par = p->fmt->streams[p->v_idx]->codecpar;
        AVCodec *codec = avcodec_find_decoder(par->codec_id);
        if (!codec) goto fail;
        p->vdec = avcodec_alloc_context3(codec);
        if (!p->vdec) goto fail;
        if (avcodec_parameters_to_context(p->vdec, par) < 0) goto fail;
        if (p->light) {
            /* Light decode for low-spec devices (the IS03's QSD8250
             * cannot keep up with 360p Main/CABAC at full rate):
             * skip the loop filter entirely and don't decode
             * non-reference frames at all.
             *
             * lowres was tried first (it would halve the frame size)
             * but does not work with this FFmpeg 3.4.8 build: the
             * H.264 decoder reports the lowres size at open, then
             * resets to the coded size on the first SPS and hands
             * out full-size frames anyway (verified on the 2.1
             * emulator: peek/commit frames stayed 480x360 with
             * lowres=1). So it is deliberately NOT set — claiming it
             * in the log while nothing shrinks would be a lie. */
            p->vdec->skip_loop_filter = AVDISCARD_ALL;
            p->vdec->skip_frame = AVDISCARD_NONREF;
            FFLOG("light decode on: skip_frame=NONREF skip_loop_filter=ALL (coded %dx%d)",
                  p->vdec->width, p->vdec->height);
        } else {
            p->vdec->skip_loop_filter = AVDISCARD_NONKEY; /* deblocking is a
            * large slice of H.264 software decode cost; skipping it for
            * non-key frames buys fps on a 1-core CPU for a small quality
            * cost on those frames. */
        }
    p->vdec->thread_count = 1; /* single thread: frame threading can
            deadlock on old bionic; the S1 target is single-core anyway */
        FFLOG("opening video decoder %s", codec->name);
        if (avcodec_open2(p->vdec, codec, NULL) < 0) goto fail;
        FFLOG("video decoder open %dx%d", p->vdec->width, p->vdec->height);
        /* Fallback output size until the first frame is peeked: the
         * coded size. The sws context is created after the peek,
         * from the real frame size. */
        p->out_w = p->vdec->width;
        p->out_h = p->vdec->height;
        p->out_fmt = p->vdec->pix_fmt;
    }
    if (p->a_idx >= 0) {
        AVCodecParameters *par = p->fmt->streams[p->a_idx]->codecpar;
        AVCodec *codec = avcodec_find_decoder(par->codec_id);
        if (!codec) goto fail;
        p->adec = avcodec_alloc_context3(codec);
        if (!p->adec) goto fail;
        if (avcodec_parameters_to_context(p->adec, par) < 0) goto fail;
        FFLOG("opening audio decoder %s", codec->name);
        if (avcodec_open2(p->adec, codec, NULL) < 0) goto fail;
        FFLOG("audio decoder open rate=%d", p->adec->sample_rate);
        p->out_rate = p->adec->sample_rate > 0 ? p->adec->sample_rate : 44100;
        int64_t in_layout = p->adec->channel_layout
            ? (int64_t) p->adec->channel_layout
            : av_get_default_channel_layout(p->adec->channels);
        p->swr = swr_alloc_set_opts(NULL,
                                    AV_CH_LAYOUT_STEREO, AV_SAMPLE_FMT_S16, p->out_rate,
                                    in_layout, p->adec->sample_fmt, p->adec->sample_rate,
                                    0, NULL);
        if (!p->swr || swr_init(p->swr) < 0) goto fail;
    }
    p->next_frame = av_frame_alloc();
    if (!p->next_frame) goto fail;
    if (p->v_idx >= 0 && p->vdec) {
        /* Peek-decode the first video frame so the output dimensions
         * are the decoder's real frame dimensions, not just what the
         * codec context claims (the two disagreed while lowres was
         * being tried: context 240x180, frames 480x360). Building the
         * Java Bitmap or the sws context from the wrong size would
         * scale garbage. The
         * decoded frame is kept as the player's first held frame and
         * audio packets read along the way are queued, not dropped,
         * so nothing is lost by peeking before the demux thread runs. */
        int tries;
        int frames = 0;
        int max_frames = 1;
        for (tries = 0; tries < 400 && frames < max_frames; tries++) {
            AVPacket pkt;
            if (av_read_frame(p->fmt, &pkt) < 0) break;
            if (pkt.stream_index == p->v_idx) {
                avcodec_send_packet(p->vdec, &pkt);
                av_packet_unref(&pkt);
                while (avcodec_receive_frame(p->vdec, p->next_frame) == 0) {
                    frames++;
                    p->next_pts_ms = frame_pts_ms(p, p->next_frame, p->v_idx);
                    p->next_valid = 1;
                    FFLOG("peek frame %d: %dx%d", frames,
                          p->next_frame->width, p->next_frame->height);
                    if (frames >= max_frames) break;
                }
            } else if (pkt.stream_index == p->a_idx) {
                if (pq_put(&p->aq, &pkt) < 0) av_packet_unref(&pkt);
            } else {
                av_packet_unref(&pkt);
            }
        }
        if (p->next_valid) {
            p->out_w = p->next_frame->width;
            p->out_h = p->next_frame->height;
            p->out_fmt = p->next_frame->format;
            FFLOG("first frame %dx%d (coded %dx%d)",
                  p->out_w, p->out_h, p->vdec->width, p->vdec->height);
        } else {
            FFLOG("first frame peek failed; using coded size %dx%d",
                  p->out_w, p->out_h);
        }
        if (p->out_w <= 0 || p->out_h <= 0) goto fail;
        if (p->out_fmt < 0) p->out_fmt = AV_PIX_FMT_YUV420P;
        p->sws = sws_getContext(p->out_w, p->out_h, p->out_fmt,
                                p->out_w, p->out_h, AV_PIX_FMT_RGB565,
                                SWS_FAST_BILINEAR, NULL, NULL, NULL);
        if (!p->sws) goto fail;
        p->sws_src_w = p->out_w;
        p->sws_src_h = p->out_h;
        p->sws_src_fmt = p->out_fmt;
    }
    FFLOG("starting demux thread");
    if (pthread_create(&p->demux_tid, NULL, demux_thread, p) == 0) p->demux_started = 1;
    FFLOG("open done");
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    return (jlong) (intptr_t) p;
fail:
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    if (p->fmt) avformat_close_input(&p->fmt);
    if (p->avio) { av_free(p->avio->buffer); avio_context_free(&p->avio); }
    if (p->fp) fclose(p->fp);
    if (p->vdec) avcodec_free_context(&p->vdec);
    if (p->adec) avcodec_free_context(&p->adec);
    free(p);
    return 0;
}

/* info: [width, height, durationMs, audioRate, audioChannels(2 out),
 * hasVideo, hasAudio, lowres(kept for ABI stability, always 0)].
 * Width/height are the decoded frames'
 * real size (out_w/out_h), which is what the Java Bitmap is made of. */
JNIEXPORT jintArray JNICALL
Java_com_xp_nicoics_FFPlayer_nativeInfo(JNIEnv *env, jclass cls, jlong h) {
    Player *p = (Player *) (intptr_t) h;
    jint vals[8];
    vals[0] = p->vdec ? p->out_w : 0;
    vals[1] = p->vdec ? p->out_h : 0;
    vals[2] = (jint) p->duration_ms;
    vals[3] = p->adec ? p->out_rate : 0;
    vals[4] = p->adec ? 2 : 0;
    vals[5] = p->vdec ? 1 : 0;
    vals[6] = p->adec ? 1 : 0;
    vals[7] = p->lowres;
    jintArray arr = (*env)->NewIntArray(env, 8);
    (*env)->SetIntArrayRegion(env, arr, 0, 8, vals);
    return arr;
}

/* Decode ahead one video frame. Returns its pts in ms, -1 = not yet
 * (call again), -2 = end of stream (all frames delivered). */
JNIEXPORT jlong JNICALL
Java_com_xp_nicoics_FFPlayer_nativeNextFramePts(JNIEnv *env, jclass cls, jlong h) {
    Player *p = (Player *) (intptr_t) h;
    if (!p->vdec) return -2;
    if (p->next_valid) return p->next_pts_ms;
    if (p->video_eof) return -2;
    for (;;) {
        int r = avcodec_receive_frame(p->vdec, p->next_frame);
        if (r == 0) {
            p->next_pts_ms = frame_pts_ms(p, p->next_frame, p->v_idx);
            p->next_valid = 1;
            return p->next_pts_ms;
        }
        if (r == AVERROR_EOF) { p->video_eof = 1; return -2; }
        if (r != AVERROR(EAGAIN)) { p->video_eof = 1; return -2; }
        AVPacket pkt;
        int g = pq_get(&p->vq, &pkt, 30);
        if (g < 0) return -2;
        if (g == 0) {
            if (p->eof) {
                avcodec_send_packet(p->vdec, NULL); /* flush */
                continue;
            }
            return -1;
        }
        avcodec_send_packet(p->vdec, &pkt);
        av_packet_unref(&pkt);
    }
}

/* Scale the held frame into the Java direct buffer (RGB565, tight rows). */
JNIEXPORT jboolean JNICALL
Java_com_xp_nicoics_FFPlayer_nativeCommitFrame(JNIEnv *env, jclass cls, jlong h, jobject dst) {
    Player *p = (Player *) (intptr_t) h;
    if (!p->vdec || !p->next_valid) return JNI_FALSE;
    uint8_t *buf = (uint8_t *) (*env)->GetDirectBufferAddress(env, dst);
    if (!buf) return JNI_FALSE;
    jlong cap = (*env)->GetDirectBufferCapacity(env, dst);
    int w = p->out_w, hh = p->out_h;
    if (w <= 0 || hh <= 0 || cap < (jlong) w * hh * 2) return JNI_FALSE;
    if (p->next_frame->width != p->log_fw || p->next_frame->height != p->log_fh) {
        p->log_fw = p->next_frame->width;
        p->log_fh = p->next_frame->height;
        FFLOG("commit frame %dx%d -> bitmap %dx%d", p->log_fw, p->log_fh, w, hh);
    }
    /* The scaler's source must be this frame's real dimensions.
     * Rebuild it if a frame ever shows up with a different
     * size/format than the last one. */
    if (!p->sws || p->next_frame->width != p->sws_src_w
            || p->next_frame->height != p->sws_src_h
            || p->next_frame->format != p->sws_src_fmt) {
        if (p->sws) sws_freeContext(p->sws);
        p->sws = sws_getContext(p->next_frame->width, p->next_frame->height,
                                p->next_frame->format, w, hh, AV_PIX_FMT_RGB565,
                                SWS_FAST_BILINEAR, NULL, NULL, NULL);
        if (!p->sws) return JNI_FALSE;
        p->sws_src_w = p->next_frame->width;
        p->sws_src_h = p->next_frame->height;
        p->sws_src_fmt = p->next_frame->format;
    }
    uint8_t *dst_data[4] = {buf, NULL, NULL, NULL};
    int dst_linesize[4] = {w * 2, 0, 0, 0};
    sws_scale(p->sws, (const uint8_t * const *) p->next_frame->data,
              p->next_frame->linesize, 0, p->next_frame->height,
              dst_data, dst_linesize);
    av_frame_unref(p->next_frame);
    p->next_valid = 0;
    return JNI_TRUE;
}

/* Fill buf with PCM s16 stereo. Returns bytes written, 0 = nothing yet,
 * -1 = end of stream (drained). */
JNIEXPORT jint JNICALL
Java_com_xp_nicoics_FFPlayer_nativeReadAudio(JNIEnv *env, jclass cls, jlong h, jbyteArray buf, jint len) {
    Player *p = (Player *) (intptr_t) h;
    if (!p->adec) return -1;
    if (p->pcm_pos >= p->pcm_len) {
        p->pcm_pos = 0;
        p->pcm_len = 0;
        if (p->audio_eof) return -1;
        /* decode until we have some PCM or must wait */
        AVFrame *f = av_frame_alloc();
        int got = 0;
        while (!got) {
            int r = avcodec_receive_frame(p->adec, f);
            if (r == 0) {
                int max_out = (int) swr_get_out_samples(p->swr, f->nb_samples) + 1024;
                if (p->pcm_cap < max_out * 4) {
                    p->pcm = (uint8_t *) realloc(p->pcm, max_out * 4);
                    p->pcm_cap = max_out * 4;
                }
                uint8_t *outp = p->pcm;
                int n = swr_convert(p->swr, &outp, max_out,
                                    (const uint8_t **) f->data, f->nb_samples);
                if (n > 0) { p->pcm_len = n * 4; got = 1; }
                av_frame_unref(f);
                continue;
            }
            if (r == AVERROR_EOF) { p->audio_eof = 1; break; }
            if (r != AVERROR(EAGAIN)) { p->audio_eof = 1; break; }
            AVPacket pkt;
            int g = pq_get(&p->aq, &pkt, 30);
            if (g < 0) { p->audio_eof = 1; break; }
            if (g == 0) {
                if (p->eof) { avcodec_send_packet(p->adec, NULL); continue; }
                break; /* nothing yet */
            }
            avcodec_send_packet(p->adec, &pkt);
            av_packet_unref(&pkt);
        }
        av_frame_free(&f);
        if (p->pcm_len == 0) return p->audio_eof ? -1 : 0;
    }
    int avail = p->pcm_len - p->pcm_pos;
    int n = avail < len ? avail : len;
    (*env)->SetByteArrayRegion(env, buf, 0, n, (const jbyte *) (p->pcm + p->pcm_pos));
    p->pcm_pos += n;
    return n;
}

JNIEXPORT void JNICALL
Java_com_xp_nicoics_FFPlayer_nativeClose(JNIEnv *env, jclass cls, jlong h) {
    Player *p = (Player *) (intptr_t) h;
    if (!p) return;
    p->stop = 1; /* unblock a tail-follow read so the demux thread can exit */
    pq_abort(&p->vq);
    pq_abort(&p->aq);
    if (p->demux_started) pthread_join(p->demux_tid, NULL);
    pq_flush(&p->vq);
    pq_flush(&p->aq);
    if (p->next_frame) av_frame_free(&p->next_frame);
    if (p->sws) sws_freeContext(p->sws);
    if (p->swr) swr_free(&p->swr);
    if (p->vdec) avcodec_free_context(&p->vdec);
    if (p->adec) avcodec_free_context(&p->adec);
    if (p->fmt) avformat_close_input(&p->fmt);
    if (p->avio) { av_free(p->avio->buffer); avio_context_free(&p->avio); }
    if (p->fp) fclose(p->fp);
    free(p->pcm);
    free(p);
}
