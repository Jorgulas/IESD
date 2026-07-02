package isos.isysiesd.tmimpl;

import isos.isysiesd.tmapi.TransactionManager;
import isos.isysiesd.tplmapi.LockManager;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.jws.WebService;
import jakarta.xml.ws.Service;
import jakarta.xml.ws.soap.SOAPBinding;
import org.apache.curator.RetryPolicy;
import org.apache.curator.framework.CuratorFramework;
import org.apache.curator.framework.CuratorFrameworkFactory;
import org.apache.curator.framework.recipes.leader.LeaderLatch;
import org.apache.curator.retry.ExponentialBackoffRetry;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import javax.xml.namespace.QName;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Transaction Manager implementation — simplified X/Open DTP model.
 *
 * Responsibilities:
 *  1. Manage transaction lifecycle: begin → commit | abort
 *  2. Delegate lock release to the TPLM service upon commit or abort
 *  3. Use Apache ZooKeeper (via Apache Curator) for leader election:
 *     - Only the elected leader accepts transaction requests.
 *     - If ZooKeeper is unavailable, falls back to single-master mode.
 *
 * Fault Tolerance:
 *   Multiple TM instances can be started pointing at the same ZooKeeper.
 *   The Curator LeaderLatch selects one as leader. If the leader crashes,
 *   ZooKeeper detects the session expiry and a standby TM acquires leadership.
 *
 * Rollback strategy:
 *   Client-side rollback is used. On abort, the client restores the previous
 *   values to the resource service before calling abort(). The TM only
 *   coordinates lock release via the TPLM.
 */
@ApplicationScoped
@WebService(
    endpointInterface = "isos.isysiesd.tmapi.TransactionManager",
    serviceName = "TransactionManager",
    portName = "TransactionManagerPort"
)
public class TransactionManagerImpl implements TransactionManager {

    // ─── Transaction States ────────────────────────────────────────────────
    private enum TxStatus { ACTIVE, COMMITTED, ABORTED }

    // ─── State ────────────────────────────────────────────────────────────
    private final ConcurrentHashMap<String, TxStatus> transactions = new ConcurrentHashMap<>();
    private final AtomicLong txCounter = new AtomicLong(0);

    // ─── Configuration ────────────────────────────────────────────────────
    @ConfigProperty(name = "zookeeper.connect-string", defaultValue = "localhost:2181")
    String zkConnectString;

    @ConfigProperty(name = "zookeeper.session-timeout-ms", defaultValue = "5000")
    int zkSessionTimeoutMs;

    @ConfigProperty(name = "zookeeper.connection-timeout-ms", defaultValue = "3000")
    int zkConnectionTimeoutMs;

    @ConfigProperty(name = "tplm.endpoint", defaultValue = "http://localhost:8091/tplm")
    String tplmEndpoint;

    // ─── ZooKeeper / Curator ───────────────────────────────────────────────
    private CuratorFramework zkClient;
    private LeaderLatch leaderLatch;
    private volatile boolean zkAvailable = false;

    // ─── TPLM Proxy ────────────────────────────────────────────────────────
    private volatile LockManager tplmProxy;

    private static final QName TPLM_SERVICE_QNAME = new QName("http://isos.isysiesd/", "LockManager");
    private static final QName TPLM_PORT_QNAME    = new QName("http://isos.isysiesd/", "LockManagerPort");

    // ─── Lifecycle ─────────────────────────────────────────────────────────

    @PostConstruct
    void init() {
        System.out.println("[TM] Initialising Transaction Manager...");
        initZooKeeper();
        initTplmProxy();
        System.out.println("[TM] Transaction Manager ready. Leader: " + isLeader());
    }

    private void initZooKeeper() {
        try {
            RetryPolicy retryPolicy = new ExponentialBackoffRetry(1000, 3);
            zkClient = CuratorFrameworkFactory.builder()
                    .connectString(zkConnectString)
                    .sessionTimeoutMs(zkSessionTimeoutMs)
                    .connectionTimeoutMs(zkConnectionTimeoutMs)
                    .retryPolicy(retryPolicy)
                    .build();
            zkClient.start();

            boolean connected = zkClient.blockUntilConnected(5, TimeUnit.SECONDS);
            if (!connected) {
                System.err.println("[TM] ZooKeeper not reachable at " + zkConnectString
                        + " within 5s — running in single-master mode.");
                return;
            }

            leaderLatch = new LeaderLatch(zkClient, "/isos/tm/leader");
            leaderLatch.start();
            zkAvailable = true;
            System.out.println("[TM] ZooKeeper connected at " + zkConnectString
                    + " — leader election active (z-node: /isos/tm/leader).");

        } catch (Exception e) {
            System.err.println("[TM] ZooKeeper init failed: " + e.getMessage()
                    + " — running in single-master mode.");
        }
    }

    private void initTplmProxy() {
        try {
            Service svc = Service.create(TPLM_SERVICE_QNAME);
            svc.addPort(TPLM_PORT_QNAME, SOAPBinding.SOAP11HTTP_BINDING, tplmEndpoint);
            tplmProxy = svc.getPort(TPLM_PORT_QNAME, LockManager.class);
            System.out.println("[TM] TPLM proxy ready at " + tplmEndpoint);
        } catch (Exception e) {
            System.err.println("[TM] TPLM proxy init failed: " + e.getMessage()
                    + " — lock release will be unavailable until TPLM is reachable.");
        }
    }

    @PreDestroy
    void cleanup() {
        System.out.println("[TM] Shutting down...");
        closeQuietly("LeaderLatch",  leaderLatch, LeaderLatch::close);
        closeQuietly("ZooKeeper",    zkClient,    CuratorFramework::close);
    }

    @FunctionalInterface
    private interface CloseAction<T> { void close(T t) throws Exception; }

    private <T> void closeQuietly(String name, T resource, CloseAction<T> action) {
        if (resource == null) return;
        try {
            action.close(resource);
        } catch (Exception e) {
            System.err.println("[TM] Error closing " + name + ": " + e.getMessage());
        }
    }

    // ─── Leader Check ──────────────────────────────────────────────────────

    /**
     * Returns true if this TM instance is the elected leader, or if ZooKeeper
     * is unavailable (single-master fallback).
     */
    private boolean isLeader() {
        if (!zkAvailable) return true;  // single-master fallback
        try {
            return leaderLatch != null && leaderLatch.hasLeadership();
        } catch (Exception e) {
            System.err.println("[TM] Error checking leadership: " + e.getMessage());
            return true;  // fail-open: assume leader to avoid complete unavailability
        }
    }

    // ─── TransactionManager Operations ────────────────────────────────────

    /**
     * {@inheritDoc}
     *
     * Generates a unique transaction ID: TX-<timestamp>-<seq>.
     * Rejected if this TM instance is not the current leader.
     */
    @Override
    public String beginTransaction() {
        if (!isLeader()) {
            System.err.println("[TM] beginTransaction rejected — not the leader.");
            return "ERROR:NOT_LEADER";
        }
        String txId = "TX-" + System.currentTimeMillis() + "-" + txCounter.incrementAndGet();
        transactions.put(txId, TxStatus.ACTIVE);
        System.out.println("[TM] beginTransaction: " + txId);
        return txId;
    }

    /**
     * {@inheritDoc}
     *
     * Releases all TPLM locks for txId, then marks the transaction COMMITTED.
     */
    @Override
    public boolean commit(String txId) {
        TxStatus current = transactions.get(txId);
        if (current != TxStatus.ACTIVE) {
            System.err.printf("[TM] commit rejected: tx=%s status=%s%n", txId, current);
            return false;
        }
        releaseLocks(txId);
        transactions.put(txId, TxStatus.COMMITTED);
        System.out.println("[TM] COMMITTED: " + txId);
        return true;
    }

    /**
     * {@inheritDoc}
     *
     * The client must have already applied client-side rollback before calling abort.
     * Releases all TPLM locks for txId, then marks the transaction ABORTED.
     */
    @Override
    public boolean abort(String txId) {
        TxStatus current = transactions.get(txId);
        if (current != TxStatus.ACTIVE) {
            System.err.printf("[TM] abort rejected: tx=%s status=%s%n", txId, current);
            return false;
        }
        releaseLocks(txId);
        transactions.put(txId, TxStatus.ABORTED);
        System.out.println("[TM] ABORTED: " + txId);
        return true;
    }

    // ─── Internal Helpers ──────────────────────────────────────────────────

    /**
     * Delegates lock release to the TPLM for the given transaction.
     * If the TPLM proxy is unavailable, logs an error but does not throw
     * (the transaction state is still updated to prevent re-use).
     */
    private void releaseLocks(String txId) {
        if (tplmProxy == null) {
            System.err.println("[TM] TPLM proxy unavailable — cannot release locks for " + txId);
            // Attempt lazy reconnect for subsequent calls
            initTplmProxy();
            return;
        }
        try {
            tplmProxy.unlock(txId);
        } catch (Exception e) {
            System.err.println("[TM] TPLM unlock failed for " + txId + ": " + e.getMessage());
            // Invalidate stale proxy — will be recreated on next call
            tplmProxy = null;
        }
    }
}
