package isos.isysiesd.tplmimpl;

import isos.isysiesd.tplmapi.LockManager;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.jws.WebService;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Two-Phase Lock Manager implementation — Strict 2PL protocol.
 *
 * Maintains two tables:
 *   resourceLocks: resourceId → list of LockEntry (txId, LockType)
 *   txResources:   txId → set of resourceIds held
 *
 * All public methods are synchronized on this instance to ensure atomicity
 * of lock operations in a concurrent multi-client environment.
 *
 * Deadlock prevention: clients must always acquire locks in a globally
 * consistent order (e.g. always lock resource A before resource B).
 * This prevents circular wait conditions between transactions.
 *
 * Non-blocking semantics: writeLock/readLock return false instead of blocking
 * when a lock cannot be granted. Clients are expected to retry with back-off
 * until the lock is granted or a timeout is reached, then abort the transaction.
 */
@ApplicationScoped
@WebService(
    endpointInterface = "isos.isysiesd.tplmapi.LockManager",
    serviceName = "LockManager",
    portName = "LockManagerPort"
)
public class LockManagerImpl implements LockManager {

    /** Lock type for two-phase locking. */
    private enum LockType { READ, WRITE }

    /** Entry in the resource lock table. */
    private static class LockEntry {
        final String txId;
        final LockType type;

        LockEntry(String txId, LockType type) {
            this.txId = txId;
            this.type = type;
        }

        @Override
        public String toString() {
            return txId + ":" + type;
        }
    }

    // resource → list of current lock entries
    private final Map<String, List<LockEntry>> resourceLocks = new HashMap<>();
    // txId → set of locked resources (for efficient unlock on commit/abort)
    private final Map<String, Set<String>> txResources = new HashMap<>();

    @PostConstruct
    void init() {
        System.out.println("[TPLM] Two-Phase Lock Manager initialised (Strict 2PL).");
    }

    /**
     * {@inheritDoc}
     *
     * Read lock is granted when no write lock is held by a different transaction.
     * Multiple transactions may hold read locks on the same resource simultaneously.
     */
    @Override
    public synchronized boolean readLock(String txId, String resourceId) {
        List<LockEntry> entries = resourceLocks.computeIfAbsent(resourceId, k -> new ArrayList<>());

        // Conflict: write lock held by a different transaction
        for (LockEntry e : entries) {
            if (e.type == LockType.WRITE && !e.txId.equals(txId)) {
                System.out.printf("[TPLM] readLock DENIED  : tx=%s resource=%s (write lock by %s)%n",
                        txId, resourceId, e.txId);
                return false;
            }
        }

        // Idempotent: this tx already holds any lock on this resource
        boolean alreadyLocked = entries.stream().anyMatch(e -> e.txId.equals(txId));
        if (!alreadyLocked) {
            entries.add(new LockEntry(txId, LockType.READ));
            txResources.computeIfAbsent(txId, k -> new HashSet<>()).add(resourceId);
        }

        System.out.printf("[TPLM] readLock GRANTED : tx=%s resource=%s%n", txId, resourceId);
        return true;
    }

    /**
     * {@inheritDoc}
     *
     * Write lock requires exclusive access: no other transaction may hold
     * any lock (read or write) on the resource.
     * If the same transaction holds a read lock, it is upgraded to a write lock.
     */
    @Override
    public synchronized boolean writeLock(String txId, String resourceId) {
        List<LockEntry> entries = resourceLocks.computeIfAbsent(resourceId, k -> new ArrayList<>());

        // Conflict: any lock held by a different transaction
        for (LockEntry e : entries) {
            if (!e.txId.equals(txId)) {
                System.out.printf("[TPLM] writeLock DENIED : tx=%s resource=%s (lock by %s type=%s)%n",
                        txId, resourceId, e.txId, e.type);
                return false;
            }
        }

        // Idempotent: this tx already holds a write lock
        boolean alreadyWriteLocked = entries.stream()
                .anyMatch(e -> e.txId.equals(txId) && e.type == LockType.WRITE);
        if (alreadyWriteLocked) {
            System.out.printf("[TPLM] writeLock ALREADY: tx=%s resource=%s%n", txId, resourceId);
            return true;
        }

        // Upgrade read lock → write lock (remove any existing read lock from this tx)
        boolean upgraded = entries.removeIf(e -> e.txId.equals(txId) && e.type == LockType.READ);
        entries.add(new LockEntry(txId, LockType.WRITE));
        txResources.computeIfAbsent(txId, k -> new HashSet<>()).add(resourceId);

        if (upgraded) {
            System.out.printf("[TPLM] writeLock UPGRADE: tx=%s resource=%s (read→write)%n", txId, resourceId);
        } else {
            System.out.printf("[TPLM] writeLock GRANTED: tx=%s resource=%s%n", txId, resourceId);
        }
        return true;
    }

    /**
     * {@inheritDoc}
     *
     * Releases all locks held by the given transaction atomically.
     * This implements the shrinking phase of strict 2PL: once unlock() is called,
     * no new locks should be acquired (enforced by the TM protocol).
     */
    @Override
    public synchronized void unlock(String txId) {
        Set<String> resources = txResources.remove(txId);
        if (resources == null || resources.isEmpty()) {
            System.out.printf("[TPLM] unlock: no locks found for tx=%s%n", txId);
            return;
        }

        for (String resourceId : resources) {
            List<LockEntry> entries = resourceLocks.get(resourceId);
            if (entries != null) {
                entries.removeIf(e -> e.txId.equals(txId));
                if (entries.isEmpty()) {
                    resourceLocks.remove(resourceId);
                }
            }
        }
        System.out.printf("[TPLM] unlock: tx=%s released %d resource(s): %s%n",
                txId, resources.size(), resources);
    }

}

