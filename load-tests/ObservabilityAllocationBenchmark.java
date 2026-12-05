import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.function.IntFunction;
import java.util.regex.Pattern;

/** Run independently of Maven using JDK 21+: java load-tests/ObservabilityAllocationBenchmark.java */
class ObservabilityAllocationBenchmark {
    private static volatile Object sink;
    private static final Pattern TRACE = Pattern.compile("^[0-9a-f]{32}$");
    private static final Pattern CONTROL = Pattern.compile("[\\r\\n\\p{Cntrl}]");
    private static final byte[][] SPANS = new byte[256][8];
    private static final String[] IDS = {"0123456789abcdef0123456789abcdef", "external-request", "ab\r\ncd\u0000ef"};
    private static final ThreadMXBean ALLOC = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static final int OPS = 20_000;

    public static void main(String[] args) {
        for (int i = 0; i < SPANS.length; i++) Arrays.fill(SPANS[i], (byte) i);
        for (byte[] bytes : SPANS) {
            if (!oldHex(bytes).equals(HexFormat.of().formatHex(bytes))) throw new AssertionError("hex");
        }
        for (String id : IDS) {
            if (id.matches("^[0-9a-f]{32}$") != TRACE.matcher(id).matches()) throw new AssertionError("trace");
            if (!id.replaceAll("[\\r\\n\\p{Cntrl}]", "").trim()
                    .equals(CONTROL.matcher(id).replaceAll("").trim())) throw new AssertionError("sanitize");
        }
        System.out.println("warmup=3 measured=5 ops/round=" + OPS + "; median [min,max] allocated bytes/op; volatile sink; excludes random generation");
        run("hex baseline", i -> oldHex(SPANS[i & 255]));
        run("hex optimized", i -> HexFormat.of().formatHex(SPANS[i & 255]));
        run("trace baseline", i -> IDS[i % IDS.length].matches("^[0-9a-f]{32}$"));
        run("trace optimized", i -> TRACE.matcher(IDS[i % IDS.length]).matches());
        run("sanitize baseline", i -> IDS[i % IDS.length].replaceAll("[\\r\\n\\p{Cntrl}]", "").trim());
        run("sanitize optimized", i -> CONTROL.matcher(IDS[i % IDS.length]).replaceAll("").trim());
    }

    private static String oldHex(byte[] bytes) {
        StringBuilder builder = new StringBuilder(16);
        for (byte b : bytes) builder.append(String.format("%02x", b));
        return builder.toString();
    }

    private static void run(String name, IntFunction<Object> operation) {
        double[] samples = new double[5];
        long thread = Thread.currentThread().threadId();
        for (int round = -3; round < samples.length; round++) {
            long before = ALLOC.getThreadAllocatedBytes(thread);
            for (int i = 0; i < OPS; i++) sink = operation.apply(i);
            long allocated = ALLOC.getThreadAllocatedBytes(thread) - before;
            if (round >= 0) samples[round] = (double) allocated / OPS;
        }
        Arrays.sort(samples);
        System.out.printf(Locale.ROOT, "%s: %.1f [%.1f,%.1f]%n", name, samples[2], samples[0], samples[4]);
    }
}
