package isos.isysiesd.tplmimpl;

import io.quarkus.runtime.Quarkus;
import io.quarkus.runtime.QuarkusApplication;
import io.quarkus.runtime.annotations.QuarkusMain;

/**
 * Quarkus entry point for the CSerTPLM service.
 * <p>
 * Start with:
 *   mvn quarkus:run
 * <p>
 * The SOAP endpoint is published at:
 *   <a href="http://localhost:8091/tplm?wsdl">TPLM</a>
 */
@QuarkusMain
public class Main {

    public static void main(String... args) {
        Quarkus.run(TPLMApplication.class, args);
    }

    public static class TPLMApplication implements QuarkusApplication {
        @Override
        public int run(String... args) throws Exception {
            System.out.println("[TPLM] Two-Phase Lock Manager service starting...");
            Quarkus.waitForExit();
            System.out.println("[TPLM] Service stopped.");
            return 0;
        }
    }
}
