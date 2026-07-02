package isos.isysiesd.tmimpl;

import io.quarkus.runtime.Quarkus;
import io.quarkus.runtime.QuarkusApplication;
import io.quarkus.runtime.annotations.QuarkusMain;

/**
 * Quarkus entry point for the CSerTM (Transaction Manager) service.
 *
 * Start with:
 *   mvn quarkus:run
 *
 * The SOAP endpoint is published at:
 *   http://localhost:8090/tm?wsdl
 *
 * To run a standby (fault-tolerance) TM instance on a different port:
 *   mvn quarkus:run -Dquarkus.http.port=8092
 * Both instances compete for ZooKeeper leadership at /isos/tm/leader.
 */
@QuarkusMain
public class Main {

    public static void main(String... args) {
        Quarkus.run(TMApplication.class, args);
    }

    public static class TMApplication implements QuarkusApplication {
        @Override
        public int run(String... args) throws Exception {
            System.out.println("[TM] Transaction Manager service starting...");
            Quarkus.waitForExit();
            System.out.println("[TM] Service stopped.");
            return 0;
        }
    }
}
