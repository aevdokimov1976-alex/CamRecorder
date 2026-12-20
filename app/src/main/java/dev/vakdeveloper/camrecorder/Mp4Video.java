package dev.vakdeveloper.camrecorder;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** ISO BMFF video initialization segment for the recorder's single SDR AVC/HEVC track. */
final class Mp4Video {
    static final class InvalidSample extends IOException {
        InvalidSample(String reason) { super("MP4 · "+reason); }
    }

    static final int SCALE=1_000_000;
    private final ByteBuffer b=ByteBuffer.allocate(65536);
    private final boolean hevc;
    private final int width,height;
    private final List<byte[]> params=new ArrayList<>();

    Mp4Video(boolean hevc,int width,int height,ByteBuffer... csd) throws IOException {
        this.hevc=hevc;
        this.width=width;
        this.height=height;
        for (ByteBuffer data:csd) {
            if (data==null) continue;
            byte[] bytes=new byte[data.remaining()];
            data.duplicate().get(bytes);
            split(bytes,(start,n) -> params.add(Arrays.copyOfRange(bytes,start,start+n)));
        }
    }

    interface Unit { void add(int start,int size) throws IOException; }

    // A 256-511 byte length looks like a three-byte Annex B start code.
    private static boolean lengthChain(byte[] a) {
        ByteBuffer b=ByteBuffer.wrap(a);
        while (b.hasRemaining()) {
            if (b.remaining()<4) return false;
            int len=b.getInt();
            if (len<=0 || len>b.remaining()) return false;
            b.position(b.position()+len);
        }
        return true;
    }

    // MediaCodec emits Annex B. Some vendor codecs return 4-byte lengths instead.
    static void split(byte[] a,Unit unit) throws IOException {
        int n=a.length;
        if (n<4) throw new InvalidSample("NAL");
        if (!(a[0]==0 && a[1]==0 && ((a[2]==1 && !lengthChain(a)) || (a[2]==0 && a[3]==1)))) {
            ByteBuffer lens=ByteBuffer.wrap(a);
            for (int pos=0;pos<n;) {
                if (n-pos<4) throw new InvalidSample("NAL length");
                int len=lens.getInt(pos);
                pos+=4;
                if (len<=0 || len>n-pos) throw new InvalidSample("NAL length");
                unit.add(pos,len);
                pos+=len;
            }
            return;
        }
        int start=-1;
        for (int i=2;i<n;i++) {
            if (a[i]!=1 || a[i-1]!=0 || a[i-2]!=0) continue;
            int end=i>=3 && a[i-3]==0?i-3:i-2;
            if (start>=0 && end>start) unit.add(start,end-start);
            start=i+1;
        }
        if (start<0 || start>=n) throw new InvalidSample("NAL start");
        unit.add(start,n-start);
    }

    private byte[] param(int type) throws IOException {
        for (byte[] unit:params)
            if ((hevc ? (unit[0]>>1)&63 : unit[0]&31)==type) return unit;
        throw new InvalidSample("CSD "+type);
    }

    private void put(int... words) { for (int w:words) b.putInt(w); }
    private void u16(int i) { b.putShort((short)i); }
    private void u8(int i) { b.put((byte)i); }
    private void tag(String name) { b.put(name.getBytes(StandardCharsets.US_ASCII)); }
    private int box(String name) {
        int at=b.position();
        put(0); tag(name);
        return at;
    }
    private void end(int at) { b.putInt(at,b.position()-at); }
    private void matrix() { put(65536,0,0, 0,65536,0, 0,0,0x40000000); }

    private void config() throws IOException {
        int config=box(hevc?"hvcC":"avcC");
        u8(1);
        if (!hevc) {
            byte[] sps=param(7),pps=param(8);
            if (sps.length<4) throw new IOException("AVC SPS");
            b.put(sps,1,3);
            u8(255); u8(225); u16(sps.length); b.put(sps);
            u8(1); u16(pps.length); b.put(pps);
        } else {
            // profile_tier_level follows the 2-byte NAL header and first SPS byte.
            byte[] sps=param(33);
            if (sps.length<15) throw new IOException("HEVC SPS");
            int count=0,zeros=0;
            for (int i=3;i<sps.length && count<12;i++) {
                int value=sps[i]&255;
                if (zeros>=2 && value==3) { zeros=0; continue; }
                u8(value); count++;
                zeros=value==0 ? zeros+1 : 0;
            }
            if (count!=12) throw new IOException("HEVC profile");
            u16(0xf000); u8(0xfc); u8(0xfd); u8(0xf8); u8(0xf8); u16(0);
            int layers=1+((sps[2]>>1)&7);
            u8((layers<<3)|((sps[2]&1)<<2)|3);
            u8(3);
            for (int t=32;t<=34;t++) {
                byte[] unit=param(t);
                u8(128|t); u16(1); u16(unit.length); b.put(unit);
            }
        }
        end(config);
    }

    byte[] header(String name) throws IOException {
        b.clear();
        int ftyp=box("ftyp"); tag("iso6"); put(512); tag("iso6isommp41"); end(ftyp);
        int id=box("free"); tag("CAM1"); tag(name); end(id);
        int moov=box("moov");
        int mvhd=box("mvhd");
        put(0,0,0,SCALE,0,65536,0x01000000,0,0); matrix(); put(0,0,0,0,0,0,2);
        end(mvhd);
        int trak=box("trak");
        int tkhd=box("tkhd");
        put(7,0,0,1,0,0,0,0,0,0); matrix(); put(width<<16,height<<16); end(tkhd);
        int mdia=box("mdia");
        int mdhd=box("mdhd"); put(0,0,0,SCALE,0,0x55c40000); end(mdhd);
        int hdlr=box("hdlr"); put(0,0); tag("vide"); put(0,0,0); tag("Video"); u8(0); end(hdlr);
        int minf=box("minf");
        int vmhd=box("vmhd"); put(1,0,0); end(vmhd);
        int dinf=box("dinf"),dref=box("dref"); put(0,1);
        int url=box("url "); put(1); end(url); end(dref); end(dinf);
        int stbl=box("stbl"),stsd=box("stsd"); put(0,1);
        int entry=box(hevc?"hvc1":"avc1");
        put(0,1,0,0,0,0); u16(width); u16(height); put(0x480000,0x480000,0); u16(1);
        b.put(new byte[32]); u16(24); u16(65535);
        config(); end(entry); end(stsd);
        for (String type:new String[]{"stts","stsc","stsz","stco"}) {
            int at=box(type); put(0,0); if ("stsz".equals(type)) put(0); end(at);
        }
        end(stbl); end(minf); end(mdia); end(trak);
        int mvex=box("mvex"),trex=box("trex"); put(0,1,1,0,0,0); end(trex); end(mvex);
        end(moov);
        return Arrays.copyOf(b.array(),b.position());
    }
}
