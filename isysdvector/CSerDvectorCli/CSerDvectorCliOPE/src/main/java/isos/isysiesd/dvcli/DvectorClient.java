package isos.isysiesd.dvcli;

import isos.isysiesd.dvapi.Dvector;
import isos.isysiesd.tmapi.TransactionManager;
import isos.isysiesd.tplmapi.LockManager;
import jakarta.xml.ws.Service;
import jakarta.xml.ws.soap.SOAPBinding;
import javax.xml.namespace.QName;

/**
 * Dvector Client — coordinated concurrent access via TM and TPLM.
 * <p>
 * Replaces the previous file-based lock mechanism with a proper
 * distributed transaction coordination using:
 *   - Transaction Manager (TM) for begin/commit/abort lifecycle
 *   - Two-Phase Lock Manager (TPLM) for strict 2PL concurrency control
 * <p>
 * Each operation transfers a random quantity x between two positions of
 * the same vector service, preserving the sum invariant:
 *   vector[0] -= x;  vector[2] += x;   (sum remains constant)
 * <p>
 * Client-side rollback:
 *   On any error after reads, the previous values are re-written to the
 *   vector service before calling tm.abort(), so the vector's invariant
 *   is restored. The TM then instructs the TPLM to release all locks.
 * <p>
 * Deadlock prevention:
 *   Locks are always acquired in positional order (pos/0 before pos/2).
 *   This consistent ordering prevents circular wait between transactions.
 * <p>
 * Endpoint configuration (via system properties):
 *   -Ddvector.port=8080        (default)
 *   -Ddvector2.port=8082       (optional second vector)
 *   -Dtm.port=8090             (default)
 *   -Dtplm.port=8091           (default)
 */
public class DvectorClient {

    // ─── Retry parameters for lock acquisition ────────────────────────────
    static final int  MAX_LOCK_RETRIES = 200;
    static final long LOCK_RETRY_MS    = 50;

    // ─── SOAP QNames ──────────────────────────────────────────────────────
    private static final QName TM_SERVICE_QNAME   = new QName("http://isos.isysiesd/", "TransactionManager");
    private static final QName TM_PORT_QNAME      = new QName("http://isos.isysiesd/", "TransactionManagerPort");
    private static final QName TPLM_SERVICE_QNAME = new QName("http://isos.isysiesd/", "LockManager");
    private static final QName TPLM_PORT_QNAME    = new QName("http://isos.isysiesd/", "LockManagerPort");
    private static final QName DV_SERVICE_QNAME   = new QName("http://isos.isysiesd/", "Dvector");
    private static final QName DV_PORT_QNAME      = new QName("http://isos.isysiesd/", "DvectorPort");

    // ─── Entry Point ──────────────────────────────────────────────────────

    public static void main(String[] args) throws Exception {
        String dvPort   = System.getProperty("dvector.port", "8080");
        String tmPort   = System.getProperty("tm.port",      "8090");
        String tplmPort = System.getProperty("tplm.port",    "8091");

        String dvEndpoint   = "http://localhost:" + dvPort   + "/dvector";
        String tmEndpoint   = "http://localhost:" + tmPort   + "/tm";
        String tplmEndpoint = "http://localhost:" + tplmPort + "/tplm";

        System.out.println("[Client] Endpoints:");
        System.out.println("[Client]   Dvector : " + dvEndpoint);
        System.out.println("[Client]   TM      : " + tmEndpoint);
        System.out.println("[Client]   TPLM    : " + tplmEndpoint);

        // Build JAX-WS proxies using addPort() — no WSDL parsing, uses SEI annotations
        Dvector            dvProxy   = createDvectorProxy(dvEndpoint);
        TransactionManager tmProxy   = createTMProxy(tmEndpoint);
        LockManager        tplmProxy = createTPLMProxy(tplmEndpoint);

        // Resource IDs for this vector service's positions (unique across all clients)
        String resourceId0 = "dvector:" + dvPort + "/pos/0";
        String resourceId2 = "dvector:" + dvPort + "/pos/2";

        System.out.println("[Client] Ready. Press Enter to run 10 transactions, 'q'+Enter to quit.");
        int c = 0;
        while (c != 'q') {
            // Drain input buffer (prevents skipping on leftover newlines)
            // Resilience: catch IOException if System.in.available() fails on some Windows setups
            try {
                do {
                    c = System.in.read();
                } while (System.in.available() > 0);
            } catch (Exception e) {
                // Buffer drain failed or reached EOF, proceed with loop
            }

            if (c == 'q') break;

            System.out.println("[Client] Executing 10 transactions...");
            for (int i = 0; i < 10; i++) {
                executeOperation(tmProxy, tplmProxy, dvProxy, resourceId0, resourceId2);
            }
        }
        System.out.println("[Client] Exiting.");
    }

    // ─── Core Transaction Operation ───────────────────────────────────────

    /**
     * Execute a single distributed transaction:
     *   1. Begin transaction (TM)
     *   2. Acquire write locks on both positions (TPLM) — growing phase
     *   3. Save old values (enables client-side rollback)
     *   4. Transfer x units from pos0 to pos2 (write operations)
     *   5. Commit (TM → TPLM unlock) — shrinking phase
     *
     * On any failure after reads:
     *   - Restore old values (client-side rollback)
     *   - Abort (TM → TPLM unlock)
     *
     * @return true if the transaction committed successfully, false if aborted
     */
    static boolean executeOperation(TransactionManager tm, LockManager tplm, Dvector dv,
                                    String resource0, String resource2) {
        String txId = null;
        int v0 = 0, v2 = 0;
        boolean readsCompleted = false;

        try {
            // ── 1. BEGIN ──────────────────────────────────────────────────
            txId = tm.beginTransaction();
            if (txId == null || txId.startsWith("ERROR")) {
                System.err.println("[Client] Failed to begin transaction: " + txId);
                return false;
            }
            System.out.println("[Client] BEGIN " + txId);

            // ── 2. ACQUIRE WRITE LOCKS (strict 2PL growing phase) ─────────
            // Always acquire in fixed order (resource0 < resource2) to prevent deadlocks
            acquireWriteLock(tplm, txId, resource0);
            acquireWriteLock(tplm, txId, resource2);

            // ── 3. SAVE OLD VALUES for client-side rollback ───────────────
            v0 = dv.read(0);
            v2 = dv.read(2);
            readsCompleted = true;

            // ── 4. TRANSFER x UNITS (preserves sum invariant) ────────────
            int x = (int) (Math.random() * 1_000_000);
            dv.write(0, v0 - x);
            dv.write(2, v2 + x);

            // ── 5. COMMIT (TM notifies TPLM to release locks) ────────────
            boolean committed = tm.commit(txId);
            System.out.printf("[Client] COMMIT %s %s | x=%d v0: %d→%d  v2: %d→%d%n",
                    txId, committed ? "OK" : "FAILED", x, v0, v0 - x, v2, v2 + x);
            return committed;

        } catch (Exception e) {
            System.err.println("[Client] Error in " + txId + ": " + e.getMessage());

            if (txId != null) {
                // ── CLIENT-SIDE ROLLBACK ──────────────────────────────────
                if (readsCompleted) {
                    System.out.println("[Client] Applying client-side rollback for " + txId);
                    try { dv.write(0, v0); }
                    catch (Exception re) { System.err.println("[Client] Rollback write(0) failed: " + re.getMessage()); }
                    try { dv.write(2, v2); }
                    catch (Exception re) { System.err.println("[Client] Rollback write(2) failed: " + re.getMessage()); }
                }
                // ── ABORT (TM notifies TPLM to release locks) ────────────
                try { tm.abort(txId); System.out.println("[Client] ABORT " + txId); }
                catch (Exception ae) { System.err.println("[Client] TM abort failed: " + ae.getMessage()); }
            }
            return false;
        }
    }

    // ─── Lock Acquisition with Retry ─────────────────────────────────────

    /**
     * Try to acquire a write lock, retrying up to MAX_LOCK_RETRIES times
     * with LOCK_RETRY_MS sleep between attempts.
     *
     * If the lock cannot be acquired within the retry limit, throws a
     * RuntimeException to trigger a transaction abort.
     */
    static void acquireWriteLock(LockManager tplm, String txId, String resource)
            throws InterruptedException {
        for (int attempt = 1; attempt <= MAX_LOCK_RETRIES; attempt++) {
            if (tplm.writeLock(txId, resource)) return;
            if (attempt == 1 || attempt % 20 == 0) {
                System.out.printf("[Client] Lock contention on %s (attempt %d/%d), retrying...%n",
                        resource, attempt, MAX_LOCK_RETRIES);
            }
            Thread.sleep(LOCK_RETRY_MS);
        }
        throw new RuntimeException(
                "Could not acquire write lock on " + resource
                + " after " + MAX_LOCK_RETRIES + " retries ("
                + (MAX_LOCK_RETRIES * LOCK_RETRY_MS / 1000.0) + "s timeout)");
    }

    // ─── JAX-WS Proxy Factories ───────────────────────────────────────────

    /**
     * Create a JAX-WS dynamic proxy for the Dvector service.
     * Uses addPort() instead of WSDL download to avoid namespace mismatch
     * between the SEI targetNamespace and the Quarkus-generated WSDL.
     */
    static Dvector createDvectorProxy(String endpointUrl) {
        Service svc = Service.create(DV_SERVICE_QNAME);
        svc.addPort(DV_PORT_QNAME, SOAPBinding.SOAP11HTTP_BINDING, endpointUrl);
        return svc.getPort(DV_PORT_QNAME, Dvector.class);
    }

    /** Create a JAX-WS dynamic proxy for the Transaction Manager service. */
    static TransactionManager createTMProxy(String endpointUrl) {
        Service svc = Service.create(TM_SERVICE_QNAME);
        svc.addPort(TM_PORT_QNAME, SOAPBinding.SOAP11HTTP_BINDING, endpointUrl);
        return svc.getPort(TM_PORT_QNAME, TransactionManager.class);
    }

    /** Create a JAX-WS dynamic proxy for the Two-Phase Lock Manager service. */
    static LockManager createTPLMProxy(String endpointUrl) {
        Service svc = Service.create(TPLM_SERVICE_QNAME);
        svc.addPort(TPLM_PORT_QNAME, SOAPBinding.SOAP11HTTP_BINDING, endpointUrl);
        return svc.getPort(TPLM_PORT_QNAME, LockManager.class);
    }
}
