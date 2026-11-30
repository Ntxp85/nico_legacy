package com.xp.nicoics.test;

import com.xp.nicoics.TsMuxer;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

public class MuxTest {
    static byte[] read(String p) throws Exception { return Files.readAllBytes(Paths.get(p)); }

    static byte[] decrypt(byte[] data, byte[] key, String ivHex) throws Exception {
        byte[] iv = new byte[16];
        for (int i = 0; i < 16; i++) iv[i] = (byte) Integer.parseInt(ivHex.substring(i * 2, i * 2 + 2), 16);
        Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return c.doFinal(data);
    }

    public static void main(String[] args) throws Exception {
        String dir = "/tmp/domand/";
        TsMuxer.TrackInfo vInfo = TsMuxer.parseInit(read(dir + "video_init"), true);
        TsMuxer.TrackInfo aInfo = TsMuxer.parseInit(read(dir + "audio_init"), false);
        System.out.println(
            "video timescale=" + vInfo.timescale +
            " nalLenSize=" + vInfo.nalLengthSize +
            " sps=" + vInfo.sps.length +
            " pps=" + vInfo.pps.length);
        System.out.println(
            "audio timescale=" + aInfo.timescale +
            " aot=" + aInfo.aacObjectType +
            " srIdx=" + aInfo.aacSampleRateIndex +
            " rate=" + aInfo.sampleRate +
            " ch=" + aInfo.aacChannels);
        byte[] vKey = read(dir + "video_key"), aKey = read(dir + "audio_key");
        String vIv = new String(read(dir + "video_iv.txt"), StandardCharsets.UTF_8).trim();
        String aIv = new String(read(dir + "audio_iv.txt"), StandardCharsets.UTF_8).trim();

        OutputStream out = new FileOutputStream("/tmp/out.ts");
        TsMuxer mux = new TsMuxer(out, vInfo, aInfo);
        for (int i = 0; i < 3; i++) {
            byte[] vSeg = decrypt(read(dir + "video_seg" + i), vKey, vIv);
            byte[] aSeg = decrypt(read(dir + "audio_seg" + i), aKey, aIv);
            TsMuxer.SegmentSamples vs = TsMuxer.parseSegment(vSeg);
            TsMuxer.SegmentSamples as = TsMuxer.parseSegment(aSeg);
            System.out.println(
                "seg" + i + ": video samples=" + vs.samples.size() +
                " first dts=" + vs.samples.get(0).dts +
                " key0=" + vs.samples.get(0).key +
                " | audio samples=" + as.samples.size() +
                " first dts=" + as.samples.get(0).dts);
            mux.writeSegmentPair(vSeg, vs, aSeg, as);
        }
        out.close();
        System.out.println("MUX TEST DONE");
    }
}
