package isos.isysiesd.dvcli;

import isos.isysiesd.dvapi.Dvector;
import isos.isysiesd.tmapi.TransactionManager;
import isos.isysiesd.tplmapi.LockManager;
import org.eclipse.microprofile.config.ConfigProvider;

import java.io.FileWriter;
import java.io.PrintWriter;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Performance Benchmark Runner for the distributed vector transaction system.
 * <p>
 * Measures throughput (transactions per second — TPS) under concurrent load
 * by launching N client threads, each executing T transactions against the
 * dvector/TM/TPLM services.
 * <p>
 * Usage via system properties:
 *   -Dbench.enabled=true          (activate from Main.java)
 *   -Dbench.threads=5             (number of concurrent client threads, default: 5)
 *   -Dbench.txPerThread=50        (transactions per thread, default: 50)
 *   -Ddvector.port=8080
 *   -Dtm.port=8090
 *   -Dtplm.port=8091
 * <p>
 * Results are printed to stdout AND appended to benchmark_results.csv.
 * Each benchmark row includes: timestamp, threads, txPerThread, success, fail,
 * total, elapsedMs, tps.
 * <p>
 * Note on shared proxies:
 *   JAX-WS proxies created via Service.create() are thread-safe at the
 *   invocation level (each SOAP call uses its own HTTP connection). All
 *   threads share a single set of proxies to avoid WSDL download overhead.
 */
public class BenchmarkRunner {

    static final String CSV_FILE = "benchmark_results.csv";
    static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public static void main(String[] args) throws Exception {

        int numThreads  = ConfigProvider.getConfig()
                .getOptionalValue("bench.threads", Integer.class)
                .orElse(10);
        int txPerThread = ConfigProvider.getConfig()
                .getOptionalValue("bench.txPerThread", Integer.class)
                .orElse(150);
        String dvPort   = System.getProperty("dvector.port", "30080");
        String tmPort   = System.getProperty("tm.port",      "30090");
        String tplmPort = System.getProperty("tplm.port",    "30091");

        System.out.printf("[Benchmark] Starting — Configuration:%n");
        System.out.printf("  Threads      : %d%n", numThreads);
        System.out.printf("  TX/Thread    : %d%n", txPerThread);
        System.out.printf("  Total TX     : %d%n", numThreads * txPerThread);
        System.out.println();

        String dvEndpoint   = "http://localhost:" + dvPort   + "/dvector";
        String tmEndpoint   = "http://localhost:" + tmPort   + "/tm";
        String tplmEndpoint = "http://localhost:" + tplmPort + "/tplm";

        String resource0 = "dvector:" + dvPort + "/pos/0";
        String resource2 = "dvector:" + dvPort + "/pos/2";

        // ── Create shared proxies (one WSDL download per service) ──────────
        System.out.println("[Benchmark] Creating service proxies...");
        Dvector            sharedDv   = DvectorClient.createDvectorProxy(dvEndpoint);
        TransactionManager sharedTm   = DvectorClient.createTMProxy(tmEndpoint);
        LockManager        sharedTplm = DvectorClient.createTPLMProxy(tplmEndpoint);
        System.out.println("[Benchmark] Proxies ready.");

        // ── Synchronisation latches ─────────────────────────────────────────
        CountDownLatch allReady = new CountDownLatch(numThreads); // threads signal ready
        CountDownLatch startGun = new CountDownLatch(1);          // released to start all
        CountDownLatch allDone  = new CountDownLatch(numThreads); // threads signal done

        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger failCount    = new AtomicInteger(0);

        // ── Launch threads ──────────────────────────────────────────────────
        for (int t = 0; t < numThreads; t++) {
            final int tid = t;
            Thread thread = new Thread(() -> {
                try {
                    allReady.countDown(); // signal ready
                    startGun.await();     // wait for all threads to be ready → simultaneous start

                    for (int i = 0; i < txPerThread; i++) {
                        try {
                            boolean ok = DvectorClient.executeOperation(
                                    sharedTm, sharedTplm, sharedDv, resource0, resource2);
                            if (ok) successCount.incrementAndGet();
                            else    failCount.incrementAndGet();
                        } catch (Exception e) {
                            System.err.printf("[Thread-%d] tx %d failed: %s%n", tid, i, e.getMessage());
                            failCount.incrementAndGet();
                        }
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    System.err.printf("[Thread-%d] interrupted%n", tid);
                } catch (Exception e) {
                    System.err.printf("[Thread-%d] fatal error: %s%n", tid, e.getMessage());
                } finally {
                    allDone.countDown();
                }
            }, "bench-thread-" + t);
            thread.setDaemon(true);
            thread.start();
        }

        // ── Start measurement ────────────────────────────────────────────────
        allReady.await(); // wait until all threads are ready
        System.out.println("[Benchmark] All threads ready — starting measurement...");
        long startMs = System.currentTimeMillis();
        startGun.countDown(); // GO!

        allDone.await(); // wait until all threads complete
        long elapsedMs = System.currentTimeMillis() - startMs;

        // ── Compute results ──────────────────────────────────────────────────
        int totalTx  = successCount.get() + failCount.get();
        double tps   = totalTx * 1000.0 / elapsedMs;

        System.out.println();
        System.out.println("[Benchmark] ══════════════════════ RESULTS ══════════════════════");
        System.out.printf ("[Benchmark]   Threads       : %d%n",      numThreads);
        System.out.printf ("[Benchmark]   TX/Thread     : %d%n",      txPerThread);
        System.out.printf ("[Benchmark]   Successful TX : %d%n",      successCount.get());
        System.out.printf ("[Benchmark]   Failed TX     : %d%n",      failCount.get());
        System.out.printf ("[Benchmark]   Total TX      : %d%n",      totalTx);
        System.out.printf ("[Benchmark]   Elapsed       : %d ms%n",   elapsedMs);
        System.out.printf ("[Benchmark]   Throughput    : %.2f TPS%n", tps);
        System.out.println("[Benchmark] ═══════════════════════════════════════════════════");
        System.out.println();

        // ── Persist results to CSV ───────────────────────────────────────────
        writeCsv(numThreads, txPerThread, successCount.get(), failCount.get(), totalTx, elapsedMs, tps);
    }

    private static void writeCsv(int threads, int txPerThread, int success, int fail,
                                 int total, long elapsedMs, double tps) {
        boolean newFile = !new java.io.File(CSV_FILE).exists();
        try (PrintWriter pw = new PrintWriter(new FileWriter(CSV_FILE, true))) {
            if (newFile) {
                pw.println("timestamp,threads,txPerThread,success,fail,total,elapsedMs,tps");
            }
            pw.printf("%s;%d;%d;%d;%d;%d;%d;%.2f%n",
                    LocalDateTime.now().format(TS_FMT),
                    threads, txPerThread, success, fail, total, elapsedMs, tps);
            System.out.println("[Benchmark] Results appended to " + CSV_FILE);
        } catch (Exception e) {
            System.err.println("[Benchmark] Failed to write CSV: " + e.getMessage());
        }
    }
}
