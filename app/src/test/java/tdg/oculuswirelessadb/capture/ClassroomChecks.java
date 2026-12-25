package tdg.oculuswirelessadb.capture;

public final class ClassroomChecks {
    private static void eq(long actual, long expected) {
        if (actual != expected) throw new AssertionError(actual + " != " + expected);
    }
    static void presets() {
        int hits = 0;
        for (String mode : new String[]{"off","stream","display","auto"})
        for (String power : new String[]{"reference","balanced","eco","hardware","stream"})
        for (String cadence : new String[]{"observe","idr","full"})
        for (int mask = 0; mask < 16; mask++) {
            boolean reduced = ClassroomPolicy.canReduce(mode,power,cadence,
                (mask&1)==0 ? 960 : 1280, (mask&2)==0 ? 540 : 360,
                (mask&4)==0 ? 10 : 6, (mask&8)==0 ? 700000 : 350000);
            boolean expected = mask==0 && (mode.equals("auto") || mode.equals("stream"))
                && power.equals("balanced") && cadence.equals("full");
            eq(reduced ? 1 : 0, expected ? 1 : 0);
            if (reduced) hits++;
        }
        eq(hits,2);
    }
    static void matrix() {
        for (int mask=0;mask<64;mask++) {
            ClassroomPolicy p = new ClassroomPolicy();
            long result = p.sample(50000,1,(mask&1)>0,(mask&2)>0,(mask&4)>0?48000:0,
                (mask&8)>0?1:0,(mask&16)>0?49000:0,(mask&32)>0);
            eq(result,(mask&31)==31?118000:0);
        }
    }
    static void transitions() {
        ClassroomPolicy p = new ClassroomPolicy();
        eq(p.sample(50000,1,true,true,20000,2,50000,false),90000);
        eq(p.sample(50001,1,true,true,20000,1,50001,true),-1);
        eq(p.sample(51000,1,true,true,50500,1,51000,true),119500);
        eq(p.sample(80000,1,true,false,0,0,0,true),-1);
        eq(p.sample(170499,1,true,false,0,0,0,true),-1);
        eq(p.sample(170500,1,true,false,0,0,0,true),0);
        eq(p.sample(180000,1,true,true,180000,0,180000,false),0);
        eq(p.sample(180000,1,true,true,180000,1,180000,false),120000);
        eq(p.sample(180001,2,true,false,0,0,0,true),0);
        eq(p.sample(180002,2,true,true,180001,1,180002,false),119999);
        eq(p.sample(180003,2,false,true,180003,1,180003,true),0);
        eq(p.sample(180004,2,true,true,180004,1,180005,false),0);
        eq(p.sample(180005,2,true,true,180005,1,180005,false),120000);
        eq(p.sample(180006,2,true,false,0,0,0,false),0);
        eq(p.sample(180007,2,true,true,180007,1,180007,false),120000);
        eq(p.sample(3000,2,true,true,3000,1,3000,true),0);
        p.clear();
        eq(p.sample(4000,2,true,false,0,0,0,true),0);
    }
    static void fleet() {
        for (int i=1; i<=16; i++) {
            ClassroomPolicy p=new ClassroomPolicy();
            for (long now=10000;now<=7200000;now+=10000) {
                boolean lost = i%2==0 && now>=300000 && now<480000;
                boolean stop = i%3==0 && now>=900000;
                long ttl = p.sample(now,i,!stop,!lost,lost?0:now-1000,lost?0:1,lost?0:now-300,now>10000);
                eq(ttl,stop?0:lost?(now<410000?-1:0):119000);
            }
        }
    }
    public static void main(String[] args) {
        presets(); matrix(); transitions(); fleet();
        System.out.println("PASS 960 preset cases, 64 eligibility cases, 16 transitions, 11520 synthetic ticks");
    }
}
