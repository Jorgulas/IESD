package isos.isysiesd.tmapi;

import jakarta.jws.WebMethod;
import jakarta.jws.WebParam;
import jakarta.jws.WebService;

/**
 * Transaction Manager (TM) Service Interface — simplified X/Open DTP model.
 *
 * Coordinates the lifecycle of distributed transactions over multiple
 * resource managers (vector services). The TM integrates with the Two-Phase
 * Lock Manager (TPLM) to release locks on commit or abort.
 *
 * Transaction lifecycle:
 *   beginTransaction() → [client acquires locks, reads, writes] → commit() | abort()
 *
 * Fault tolerance: The TM uses Apache ZooKeeper leader election to provide
 * high-availability. Only the elected leader accepts new transactions; a standby
 * instance assumes leadership if the leader crashes.
 */
@WebService(targetNamespace = "http://isos.isysiesd/")
public interface TransactionManager {

    /**
     * Start a new distributed transaction.
     *
     * @return a unique transaction identifier (txId), or "ERROR:<reason>" if
     *         the TM is not operational (e.g. not elected leader).
     */
    @WebMethod
    String beginTransaction();

    /**
     * Commit the transaction. The TM notifies the TPLM to release all locks
     * held by this transaction.
     *
     * @param txId unique transaction identifier returned by beginTransaction()
     * @return true if the transaction was successfully committed
     */
    @WebMethod
    boolean commit(@WebParam(name = "txId") String txId);

    /**
     * Abort the transaction. The client must have already applied client-side
     * rollback (restoring previous values) before calling abort.
     * The TM notifies the TPLM to release all locks held by this transaction.
     *
     * @param txId unique transaction identifier returned by beginTransaction()
     * @return true if the transaction was successfully aborted
     */
    @WebMethod
    boolean abort(@WebParam(name = "txId") String txId);

}
