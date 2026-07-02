package isos.isysiesd.tplmapi;

import jakarta.jws.WebMethod;
import jakarta.jws.WebParam;
import jakarta.jws.WebService;

/**
 * Two-Phase Lock Manager (TPLM) Service Interface.
 *
 * Implements strict two-phase locking (Strict 2PL) to guarantee serializability
 * in the presence of concurrent transactions on shared data resources.
 *
 * Protocol:
 *  - Growing phase: transactions acquire locks (readLock / writeLock) before accessing data.
 *    Lock order must be consistent across clients to prevent deadlocks.
 *  - Shrinking phase: all locks are released atomically via unlock(), called by the TM
 *    on commit or abort. No new locks may be acquired after release.
 *
 * Lock compatibility:
 *  - Read lock (shared):  compatible with other read locks from any transaction.
 *  - Write lock (exclusive): incompatible with any lock from a different transaction.
 */
@WebService(targetNamespace = "http://isos.isysiesd/")
public interface LockManager {

    /**
     * Acquire a shared (read) lock on resourceId for transaction txId.
     * Fails if a write lock is held by a different transaction (conflict).
     *
     * @param txId       unique transaction identifier
     * @param resourceId unique resource identifier (e.g. "dvector:8080/pos/0")
     * @return true if the lock was granted; false if denied (client should retry)
     */
    @WebMethod
    boolean readLock(@WebParam(name = "txId") String txId,
                     @WebParam(name = "resourceId") String resourceId);

    /**
     * Acquire an exclusive (write) lock on resourceId for transaction txId.
     * Fails if any lock is held by a different transaction on the same resource.
     * If the same transaction holds a read lock, it is upgraded to a write lock.
     *
     * @param txId       unique transaction identifier
     * @param resourceId unique resource identifier (e.g. "dvector:8080/pos/0")
     * @return true if the lock was granted; false if denied (client should retry)
     */
    @WebMethod
    boolean writeLock(@WebParam(name = "txId") String txId,
                      @WebParam(name = "resourceId") String resourceId);

    /**
     * Release all locks held by transaction txId (shrinking phase).
     * Must be called by the Transaction Manager upon commit or abort.
     *
     * @param txId unique transaction identifier
     */
    @WebMethod
    void unlock(@WebParam(name = "txId") String txId);

}
