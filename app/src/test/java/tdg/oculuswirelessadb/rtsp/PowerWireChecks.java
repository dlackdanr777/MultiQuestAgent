package tdg.oculuswirelessadb.rtsp;

import java.io.*;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/** JVM only. No camera, network, device, APK or production data. */
public final class PowerWireChecks {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static byte[] frame(int n, int prefix, Random rng) {
        byte[] data = new byte[n+prefix];
        rng.nextBytes(data);
        for (int i=prefix; i<data.length; i++) if (data[i]==0) data[i]=2;
        data[prefix] = 0x41;
        Arrays.fill(data,0,prefix,(byte)0);
        if (prefix==5) {
            // Caller trims the spare leading byte after preparing AVCC.
            data[3]=(byte)(n>>>8);
            data[4]=(byte)n;
            return Arrays.copyOfRange(data,1,data.length);
        }
        data[prefix-1]=1;
        return data;
    }

    public static void boundary() {
        for (byte[] b : new byte[][] {
            {},{0},{0,0,1},{0,0,0,1},{0,0,1,0x65},{0,0,1,0x67},{0,0,1,0x68},
            {0,0,1,0x41,0,0,1,0x41},{0,0,0,1,0x41,5,0,0,0,1,1},
            {0,0,0,2,0x41,5,0,0,0,1,0x41},{0,0,0,12,0x41},
            {0x41,1,2,3},{127,-1,-1,-1,0x41},{0,0,1,(byte)0x81}
        }) check(SingleAvcNal.payloadOffset(b,false)<0);
        check(SingleAvcNal.payloadOffset(new byte[]{0,0,1,0x41},true)<0);
        check(SingleAvcNal.payloadOffset(frame(322,3,new Random(9)),false)<0);
        check(SingleAvcNal.payloadOffset(frame(321,5,new Random(9)),false)<0);
        check(SingleAvcNal.payloadOffset(new byte[]{0,0,1,0x41,0,0,3,1},false)==3);
        check(SingleAvcNal.payloadOffset(new byte[]{0,0,0,2,0x41,7},false)==4);
    }

    public static void parity() throws IOException {
        int[] sizes={1,2,1198,1199,1200,1201,2397,2398,65535,65536,250000};
        Random random=new Random(606);
        ByteArrayOutputStream a=new ByteArrayOutputStream(), b=new ByteArrayOutputStream();
        InterleavedH264Writer ref=new InterleavedH264Writer(a,0,96,1200,65535,0x12345678);
        InterleavedH264Writer fast=new InterleavedH264Writer(b,0,96,1200,65535,0x12345678);
        for (int i=0;i<10000;i++) {
            int n=i<sizes.length*3?sizes[i/3]:1+random.nextInt(15000);
            int kind=3+i%3;
            if (kind==3 && n==322) kind=4; // tested as a fallback above
            if (kind==5 && (n>65535 || (n>>>8)==1 || (n&255)==0)) kind=4;
            byte[] data=frame(n,kind,random);
            int start=SingleAvcNal.payloadOffset(data,false);
            check(start==data.length-n);
            byte[] before=data.clone();
            long time=random.nextLong();
            boolean marker=random.nextBoolean();
            ref.writeNal(Arrays.copyOfRange(data,start,data.length),time,marker);
            fast.writeSuffix(data,start,time,marker);
            check(ref.nextSequence()==fast.nextSequence());
            check(Arrays.equals(a.toByteArray(),b.toByteArray()) && Arrays.equals(data,before));
            a.reset();
            b.reset();
        }
    }

    private static final class Sink extends OutputStream {
        long packets;
        int seq;
        byte[] first;
        public void write(int value) { throw new AssertionError(); }
        public void write(byte[] b,int offset,int length) {
            if (first==null) first=b;
            check(first==b && offset==0 && b[0]==36 && length==4+((b[2]&255)<<8)+(b[3]&255));
            check((((b[6]&255)<<8)+(b[7]&255))==(seq++&65535));
            packets++;
        }
    }

    private static void run(int minutes,boolean paced) throws Exception {
        int clients=16;
        Sink[] sinks=new Sink[clients];
        InterleavedH264Writer[] writers=new InterleavedH264Writer[clients];
        for (int i=0;i<clients;i++) {
            sinks[i]=new Sink();
            writers[i]=new InterleavedH264Writer(sinks[i],0,96,1200,0,i);
        }
        byte[] data=frame(8750,4,new Random(7));
        long frames=minutes*600L;
        long started=System.nanoTime();
        long bytes=0;
        for (long i=0;i<frames;i++) {
            if (paced) {
                long wait=i*100000000L-(System.nanoTime()-started);
                if (wait>0) TimeUnit.NANOSECONDS.sleep(wait);
            }
            int off=SingleAvcNal.payloadOffset(data,false);
            check(off==4);
            bytes+=data.length-off;
            for (int j=0;j<clients;j++) writers[j].writeSuffix(data,off,i*9000,true);
            if (paced && i%3000==0) {
                Runtime r=Runtime.getRuntime();
                System.out.println("frames="+i+" heapUsed="+(r.totalMemory()-r.freeMemory()));
            }
        }
        for (Sink sink:sinks) check(sink.packets==frames*8);
        long elapsed=System.nanoTime()-started;
        if (paced) check(elapsed>=minutes*60000000000L-500000000L && elapsed<=minutes*60000000000L+30000000000L);
        System.out.println("PASS paced="+paced+" frames="+frames+" clients="+clients+
                " writes="+(frames*clients*8)+" avoidedPayloadBytes="+bytes+" elapsedMs="+elapsed/1000000);
    }
    public static void main(String[] args) throws Exception {
        boundary();
        parity();
        System.out.println("PASS single NAL boundaries and 10000 parity cases");
        if (args.length==0) run(120,false);
        else if (args.length==1 && args[0].equals("--soak")) run(120,true);
        else throw new IllegalArgumentException("expected --soak or no arguments");
    }
}
