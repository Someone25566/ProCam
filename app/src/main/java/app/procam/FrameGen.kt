package app.procam

import android.graphics.Rect
import android.media.*
import java.io.File
import java.nio.ByteBuffer

/**
 * Frame-rate conversion for a recorded clip.
 *
 * The v0.6.0 version blended the two nearest frames for every output frame and, because of a
 * bookkeeping bug, kept blending against the *first* frame of the clip for its whole length.
 * That is the double exposure and the "looks wrong" judder in a generated 60fps clip.
 *
 * Now the interpolation itself lives in Interp.java (motion adaptive, and the same code is
 * measured by the desktop harness), and this class is only the MediaCodec plumbing:
 * decode -> Interp.frame on a uniform 1/fps timeline -> encode -> mux, with the audio track
 * copied through untouched.
 */
object FrameGen {

    private fun toPacked(img: Image, w: Int, h: Int, out: ByteArray) {
        val crop: Rect = img.cropRect
        var o = 0
        for (pi in 0..2) {
            val pl = img.planes[pi]
            val buf = pl.buffer
            val pw = if (pi == 0) w else w / 2
            val ph = if (pi == 0) h else h / 2
            val rs = pl.rowStride
            val ps = pl.pixelStride
            val ox = if (pi == 0) crop.left else crop.left / 2
            val oy = if (pi == 0) crop.top else crop.top / 2
            for (y in 0 until ph) {
                val base = (y + oy) * rs + ox * ps
                if (ps == 1) { buf.position(base); buf.get(out, o, pw); o += pw }
                else for (x in 0 until pw) { out[o++] = buf.get(base + x * ps) }
            }
        }
    }

    private fun fromPacked(img: Image, w: Int, h: Int, src: ByteArray) {
        val crop = img.cropRect
        var o = 0
        for (pi in 0..2) {
            val pl = img.planes[pi]
            val buf = pl.buffer
            val pw = if (pi == 0) w else w / 2
            val ph = if (pi == 0) h else h / 2
            val rs = pl.rowStride
            val ps = pl.pixelStride
            val ox = if (pi == 0) crop.left else crop.left / 2
            val oy = if (pi == 0) crop.top else crop.top / 2
            for (y in 0 until ph) {
                val base = (y + oy) * rs + ox * ps
                if (ps == 1) { buf.position(base); buf.put(src, o, pw); o += pw }
                else for (x in 0 until pw) { buf.put(base + x * ps, src[o++]) }
            }
        }
    }

    /** Returns true on success. progress gets 0..100. */
    fun run(input: File, output: File, targetFps: Int, progress: (Int) -> Unit): Boolean {
        val ex = MediaExtractor()
        ex.setDataSource(input.absolutePath)
        var vIdx = -1
        var aIdx = -1
        for (i in 0 until ex.trackCount) {
            val m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (m.startsWith("video/") && vIdx < 0) vIdx = i
            if (m.startsWith("audio/") && aIdx < 0) aIdx = i
        }
        if (vIdx < 0) return false
        val vf = ex.getTrackFormat(vIdx)
        val w = vf.getInteger(MediaFormat.KEY_WIDTH)
        val h = vf.getInteger(MediaFormat.KEY_HEIGHT)
        if (w % 2 != 0 || h % 2 != 0) return false
        val durUs = if (vf.containsKey(MediaFormat.KEY_DURATION)) vf.getLong(MediaFormat.KEY_DURATION) else 0L
        val rot = try {
            MediaMetadataRetriever().run {
                setDataSource(input.absolutePath)
                val r = extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toInt() ?: 0
                release(); r
            }
        } catch (_: Exception) { 0 }
        val srcBitrate = if (vf.containsKey(MediaFormat.KEY_BIT_RATE)) vf.getInteger(MediaFormat.KEY_BIT_RATE)
        else (input.length() * 8 * 1_000_000L / durUs.coerceAtLeast(1)).toInt()
        val mime = vf.getString(MediaFormat.KEY_MIME)!!

        ex.selectTrack(vIdx)
        val dec = MediaCodec.createDecoderByType(mime)
        vf.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        dec.configure(vf, null, null, 0)
        dec.start()

        val encMime = if (mime == "video/hevc") "video/hevc" else "video/avc"
        val ef = MediaFormat.createVideoFormat(encMime, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, (srcBitrate.toLong() * targetFps / 30).coerceIn(4_000_000L, 200_000_000L).toInt())
            setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val enc = MediaCodec.createEncoderByType(encMime)
        enc.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        enc.start()

        val mux = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        mux.setOrientationHint(rot)
        var muxV = -1
        var muxA = -1
        var started = false
        val aex = MediaExtractor()
        if (aIdx >= 0) {
            aex.setDataSource(input.absolutePath)
            aex.selectTrack(aIdx)
            muxA = mux.addTrack(aex.getTrackFormat(aIdx))
        }

        val frameSize = w * h * 3 / 2
        val prev = ByteArray(frameSize)
        val cur = ByteArray(frameSize)
        val outFrame = ByteArray(frameSize)
        // Timestamps come from the frame index and the target rate, never from a running sum: an
        // accumulated 1_000_000/60 truncates to 16666 us, and 60 of those are 40 us short of a
        // second, so the track slowly runs fast against its own declared rate. The output also
        // starts at zero rather than inheriting the source's first timestamp, which some players
        // show as a frozen opening frame.
        val clock = FrameClock(targetFps)
        var nextOut = 0L
        var vBase = -1L
        val info = MediaCodec.BufferInfo()
        var decEos = false
        var inEos = false
        var encDone = false
        var lastProg = -1
        var haveCur = false
        var prevT = 0L
        var curT = 0L
        var emitted = 0
        var lastSourcePts = 0L

        fun drainEnc(wait: Boolean) {
            while (true) {
                val i = enc.dequeueOutputBuffer(info, if (wait) 10_000 else 0)
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    muxV = mux.addTrack(enc.outputFormat)
                    mux.start()
                    started = true
                } else if (i >= 0) {
                    val ob = enc.getOutputBuffer(i)!!
                    if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && started) {
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        mux.writeSampleData(muxV, ob, info)
                    }
                    enc.releaseOutputBuffer(i, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) { encDone = true; return }
                } else return
            }
        }

        fun emit(src: ByteArray, tUs: Long) {
            while (true) {
                val ii = enc.dequeueInputBuffer(10_000)
                if (ii >= 0) {
                    val image = enc.getInputImage(ii)!!
                    fromPacked(image, w, h, src)
                    enc.queueInputBuffer(ii, 0, frameSize, tUs, 0)
                    emitted++
                    break
                }
                drainEnc(false)
            }
            drainEnc(false)
        }

        try {
            while (!decEos) {
                if (!inEos) {
                    val ii = dec.dequeueInputBuffer(5_000)
                    if (ii >= 0) {
                        val n = ex.readSampleData(dec.getInputBuffer(ii)!!, 0)
                        if (n < 0) { dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEos = true }
                        else { dec.queueInputBuffer(ii, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val oi = dec.dequeueOutputBuffer(info, 5_000)
                if (oi >= 0) {
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) decEos = true
                    if (info.size > 0) {
                        val img = dec.getOutputImage(oi)
                        if (img != null) {
                            val pts = info.presentationTimeUs
                            if (!haveCur) {
                                toPacked(img, w, h, cur)
                                vBase = pts
                                curT = 0
                                nextOut = clock.next()
                                haveCur = true
                                emit(cur, nextOut)
                            } else {
                                System.arraycopy(cur, 0, prev, 0, frameSize)
                                prevT = curT
                                toPacked(img, w, h, cur)
                                curT = pts - vBase
                                lastSourcePts = curT
                                val span = (curT - prevT).coerceAtLeast(1)
                                // One motion search for the pair, reused by every frame generated
                                // from it; searching per output frame was most of the cost.
                                val mv = Interp.motion(prev, cur, w, h)
                                var t2 = clock.nextBefore(curT)
                                while (t2 >= 0) {
                                    val t = ((t2 - prevT).toFloat() / span).coerceIn(0f, 1f)
                                    Interp.framePacked(prev, cur, w, h, t, outFrame, mv)
                                    emit(outFrame, t2)
                                    nextOut = t2
                                    t2 = clock.nextBefore(curT)
                                }
                            }
                            img.close()
                        }
                    }
                    dec.releaseOutputBuffer(oi, false)
                }
                if (durUs > 0) {
                    val pr = (curT * 100 / durUs).toInt().coerceIn(0, 99)
                    if (pr != lastProg) { lastProg = pr; progress(pr) }
                }
            }
            // Emit the remaining grid points up to the last source frame, so the tail is not cut.
            if (haveCur) {
                var t3 = clock.gridTime(clock.emitted())
                while (t3 <= curT) {
                    emit(cur, t3)
                    nextOut = clock.next()
                    t3 = clock.gridTime(clock.emitted())
                }
            }
            while (true) {
                val ii = enc.dequeueInputBuffer(10_000)
                if (ii >= 0) { enc.queueInputBuffer(ii, 0, 0, nextOut, MediaCodec.BUFFER_FLAG_END_OF_STREAM); break }
                drainEnc(false)
            }
            while (!encDone) drainEnc(true)
            if (aIdx >= 0 && started) {
                val buf = ByteBuffer.allocate(1 shl 20)
                val ai = MediaCodec.BufferInfo()
                while (true) {
                    val n = aex.readSampleData(buf, 0)
                    if (n < 0) break
                    // Same zero point as the video, or the two tracks drift apart by the source's
                    // first timestamp.
                    val shift = if (vBase > 0) vBase else 0L
                    val at = (aex.sampleTime - shift).coerceAtLeast(0L)
                    ai.set(0, n, at, if ((aex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    mux.writeSampleData(muxA, buf, ai)
                    aex.advance()
                }
            }
            progress(100)
            return started && emitted > 0
        } finally {
            try { dec.stop(); dec.release() } catch (_: Exception) {}
            try { enc.stop(); enc.release() } catch (_: Exception) {}
            try { if (started) mux.stop(); mux.release() } catch (_: Exception) {}
            ex.release(); aex.release()
        }
    }
}
