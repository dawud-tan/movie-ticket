// Standalone only. Never add the JDK 28 preview classes to a Maven source root.
// From this directory, with JDK 28 on PATH and a temporary output directory in $OUT:
// javac --enable-preview --release 28 -d "$OUT" *.java && java --enable-preview -cp "$OUT" ValueClasses
import java.lang.management.ManagementFactory;
import java.util.IdentityHashMap;

public class ValueClasses {
    record IdentityLimits(int perHold, int perDay) {}
    value record Limits(int perHold, int perDay) {}
    record Original(IdentityLimits limits) {}
    record Candidate(Limits limits) {}

    // Let holders escape, as a list of booking policies would. Their fields may flatten.
    static final Object[] retained = new Object[4096];
    static final com.sun.management.ThreadMXBean threads =
        (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

    static double allocated(boolean preview) {
        long before = threads.getCurrentThreadAllocatedBytes();
        int count = 500_000;
        for (int i = 0; i < count; i++) {
            int perHold = i & 15;
            retained[i & 4095] = preview
                ? new Candidate(new Limits(perHold, perHold + 2))
                : new Original(new IdentityLimits(perHold, perHold + 2));
        }
        return (threads.getCurrentThreadAllocatedBytes() - before) / (double) count;
    }

    public static void main(String[] args) {
        Object first = new Limits(8, 10), second = new Limits(8, 10);
        if (!Limits.class.isValue() || first != second || first == new Limits(8, 11))
            throw new AssertionError("value comparison");
        var map = new IdentityHashMap<Object, Boolean>();
        map.put(first, true);
        map.put(second, true);
        if (map.size() != 1 || System.identityHashCode(first) != System.identityHashCode(second))
            throw new AssertionError("identity operations");
        try {
            synchronized (first) { throw new AssertionError("unexpected monitor"); }
        } catch (IdentityException expected) { }
        Object a = Integer.valueOf(1000), b = Integer.valueOf(1000);
        System.out.printf("Integer.isValue=%s, boxed == %s%n", Integer.class.isValue(), a == b);
        allocated(false);
        allocated(true);
        System.out.printf("Bytes/holder including limits, identity %.2f, value %.2f%n",
                          allocated(false), allocated(true));
    }
}
