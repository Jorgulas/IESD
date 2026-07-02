package isos.isysiesd.dvcli;

import io.quarkus.runtime.Quarkus;
import io.quarkus.runtime.QuarkusApplication;
import io.quarkus.runtime.annotations.QuarkusMain;
import org.eclipse.microprofile.config.ConfigProvider;

/**
 * Quarkus entry point for the CSerDvectorCli service.
 * <p>
 * Modes of operation (select via system property):
 * <p>
 *   Interactive mode (default):
 *     mvn quarkus:run
 *     Press Enter to run a batch of 10 transactions; 'q'+Enter to quit.
 * <p>
 *   Benchmark mode:
 *     mvn quarkus:run -Dbench.enabled=true -Dbench.threads=5 -Dbench.txPerThread=50
 *     Runs N threads × T transactions, measures TPS, writes benchmark_results.csv.
 * <p>
 * Endpoint configuration (system properties, see DvectorClient for defaults):
 *   -Ddvector.port=8080
 *   -Dtm.port=8090
 *   -Dtplm.port=8091
 */
@QuarkusMain
public class Main {

    public static void main(String... args) {
        Quarkus.run(DvectorClientApp.class, args);
    }

    public static class DvectorClientApp implements QuarkusApplication {

        @Override
        public int run(String... args) throws Exception {
            System.out.println("[Main] Starting DvectorClientApp...");
            
            // Use MicroProfile Config for reliable property detection across all sources
            boolean benchmarkMode = ConfigProvider.getConfig()
                    .getOptionalValue("bench.enabled", Boolean.class)
                    .orElse(false);
            
            // Fallback: check command line arguments for "-Dbench.enabled=true"
            if (!benchmarkMode && args != null) {
                for (String arg : args) {
                    if (arg.contains("bench.enabled=true")) {
                        benchmarkMode = true;
                        break;
                    }
                }
            }
            if (benchmarkMode) {
                System.out.println("[Main] Running in BENCHMARK mode.");
                try {
                    BenchmarkRunner.main(args);
                } catch (Exception e) {
                    System.err.println("[Main] Benchmark failed: " + e.getMessage());
                    e.printStackTrace();
                } finally {
                    Quarkus.asyncExit(0);
                }
            } else {
                System.out.println("[Main] Running in INTERACTIVE mode.");
                System.out.println("[Main] (Tip: use -Dbench.enabled=true to run the benchmark)");
                try {
                    DvectorClient.main(args);
                } catch (Exception e) {
                    System.err.println("[Main] Client error: " + e.getMessage());
                    e.printStackTrace();
                }
            }

            Quarkus.waitForExit();
            return 0;
        }
    }
}
