package tdg.oculuswirelessadb.agent;

public final class StoppedLockChecks {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static int step(StoppedLockPolicy p, long t, long gen, String profile, int bad) {
        return p.decide(t, gen, profile, (bad & 1)==0, (bad & 2)==0, (bad & 4)==0 ? 0 : 1,
                (bad & 8)!=0, (bad & 16)!=0, (bad & 32)==0, (bad & 64)!=0, (bad & 128)!=0);
    }

    public static void matrix() {
        for (String profile : new String[]{"reference","stream","hardware","balanced","eco","invalid"}) {
            for (int bad = 0; bad < 256; bad++) {
                StoppedLockPolicy p = new StoppedLockPolicy();
                for (long t = 0; t <= 150000; t+=10000) {
                    int expected = t < 120000 || bad != 0 ? 0 :
                            profile.equals("eco") ? 2 : profile.equals("balanced") ? 1 : 0;
                    check(step(p,t,1,profile,bad)==expected);
                }
            }
        }
    }

    public static void transitions() {
        StoppedLockPolicy p = new StoppedLockPolicy();
        for (int t=0; t<120000; t+=10000) check(step(p,t,1,"balanced",0)==0);
        check(step(p,120000,2,"balanced",0)==0);
        for (int t=130000; t<=240000; t+=10000)
            check(step(p,t,2,"balanced",0)==(t==240000?1:0));
        check(step(p,250000,2,"balanced",4)==0);
        check(step(p,260000,2,"balanced",0)==0);
        check(step(p,500000,2,"balanced",0)==0);
        check(step(p,100,2,"balanced",0)==0);
        p.pin(2);
        for (int t=0;t<=150000;t+=10000) check(step(p,t,2,"eco",0)==0);
        p.clear();
        for (int t=0;t<=120000;t+=10000) check(step(p,t,2,"eco",0)==(t==120000?2:0));
        check(step(p,130000,2,"eco",8)==0);
        for (int t=0;t<=7200000;t+=10000) check(step(p,t,3,"eco",15)==0);
    }

    public static void main(String[] args) {
        matrix();
        transitions();
        System.out.println("PASS 1536 policy combinations; stop revision, pin, gap, clock, 120m active");
    }
}
