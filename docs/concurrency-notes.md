# Concurrency Notes

## Reservation and work-order state changes

LabFlow has two business paths that touch both equipment rows and reservation rows:

- reservation state changes such as approval, cancellation, and completion
- fault work-order creation, which may cancel open reservations for the same equipment

The original implementation acquired the same database row locks in opposite orders:

- reservation state changes: `Reservation -> Equipment`
- work-order creation: `Equipment -> Reservation`

When the two paths run concurrently against the same equipment and related reservation rows, this creates an ABBA lock-ordering risk at the database layer. InnoDB can detect the deadlock and roll back one transaction, but the request still fails and the ordering is avoidable.

### Fix

Reservation and work-order transactions lock the equipment row first.

`Equipment -> Reservation`

Reservation approval, cancellation, and completion first resolve the equipment id, acquire the equipment row with a pessimistic write lock, and then acquire the reservation row with a pessimistic write lock. Work-order creation already follows the same cross-entity order. Reservation expiry (Rabbit listener and the DB compensation scan) uses the same order inside a `REQUIRES_NEW` transaction per reservation, so it cannot form an ABBA cycle with approval.

Claiming, assigning, and transitioning an existing work order use `Equipment -> FaultWorkOrder`. When a claim or assignment cancels reservations, or closing an outbound refund discrepancy settles a reservation, the reservation lock follows the work-order lock. Retirement also locks equipment first and checks for open faults with a locking read before checking reservations. InnoDB `REPEATABLE READ` can otherwise reuse the snapshot from the earlier user lookup and miss a student report committed while retirement waited for the equipment lock.

When a work order locks multiple reservations for one equipment item, the query also sorts by reservation primary key before applying the pessimistic lock:

`Equipment -> Reservation(id ascending)`

This keeps both cross-entity and same-entity multi-row lock acquisition deterministic.

### Regression protection

A Spring Boot integration test installs a Hibernate `StatementInspector` and captures the SQL emitted by the real application path. The test asserts that:

1. reservation approval acquires the `Equipment` `FOR UPDATE` lock before the `Reservation` `FOR UPDATE` lock;
2. the work-order path's multi-reservation `FOR UPDATE` query contains an `ORDER BY` on the reservation id;
3. the expiry compensation job also acquires `Equipment` before `Reservation`.

`WorkOrderLockOrderAndRetireIntegrationTest` verifies that claiming and assigning a fault lock equipment before the work order. `PaymentDiscrepancyClosureIntegrationTest` verifies `Equipment -> FaultWorkOrder -> Reservation` when closing a halted cancellation refund ticket. `MysqlCriticalConcurrencyRegressionTest` checks on MySQL that a student fault report blocks retirement even when the report commits while retirement is waiting for the equipment lock. CI checks that this MySQL test ran and passed.

`ReservationAbbaDeadlockConcurrencyTest` runs the live paths at a `CyclicBarrier`:

- approve vs student work-order create on the same equipment
- complete of the *higher* reservation id vs privileged work-order batch lock (`ORDER BY id`)
- cancel of the *higher* id vs teacher work-order batch lock

`Future.get(10, SECONDS)` plus `shutdownNow` turns a deadlock into a failed test instead of a hung worker. If lock order reverts to Reservation-then-Equipment, or the batch query drops `ORDER BY id` while the other thread touches the high id first, InnoDB can deadlock and this suite times out.

H2 can verify: both threads return, no 500, and (with `@Version`) no silent lost update. H2 cannot verify MySQL deadlock detection — its lock manager may complete a reversed order without deadlock. A pass on CI H2 is necessary but not sufficient for InnoDB; the SQL inspector remains the CI-stable ORDER BY check.

### Scope

This change removes the identified `Equipment <-> Reservation` lock-order inversion. It does not claim that every possible database deadlock is impossible; future code that introduces new multi-entity locking should preserve the same global ordering rule.

## Independent reservation creation: InnoDB index gaps

The A/B report records MySQL 1213 errors in the conflict-range locking read and reservation insert, including 17/18 independent-device warmups. The original benchmark application logs do not contain the InnoDB deadlock graph. A separate cloud reproduction reported both transactions holding the `equipment_reservations` `PRIMARY` supremum gap and waiting for insert-intention locks on that gap. This locates the reproduced cycle at the end of the clustered index, not necessarily the secondary conflict index. Compatible RR gap locks can coexist, but subsequently block each other's inserts. The original benchmark's exact index remains unverified.

Every Spring transaction that takes an equipment row lock explicitly uses `READ_COMMITTED`. The equipment row serializes writers, but an ordinary read before acquiring that lock can still establish a stale InnoDB `REPEATABLE READ` snapshot. For example, a reservation cancelled while approval holds the lock must see the newly active reservation when it syncs the equipment; a completed reservation must not undo maintenance just recorded by a fault report. Put the isolation on the outer entry point, not only on a helper that joins its transaction. `EquipmentLockIsolationSourceTest` guards the repository lock calls and their transaction entry points.

Creation and approval use transaction-scoped `READ_COMMITTED` to avoid search/index-scan gap locking while retaining `FOR UPDATE` for conflict checks. The connection pool default is unchanged. Slot writers still acquire the equipment primary-key row before changing reservations; creation additionally locks the requester primary-key row before counting the quota. These existing guards serialize overlapping writes even when the conflict search returns no rows; correctness does not depend on locking an empty range. Every future creation or transition that can occupy a slot must use the same equipment-row protocol and check for occupied overlaps before writing; overlapping PENDING requests remain legal. Foreign-key and duplicate-key checks can still take gap locks, so this is not a general guarantee against all deadlocks.

The regression `MysqlReservationCreateDeadlockTest` holds two transactions after their real conflict reads in a fresh MySQL container, releases both inserts, checks that both requests return 201, both PENDING rows are persisted, and the engine deadlock counter does not increase. The existing overlapping-approval and other MySQL regressions remain required. CI checks the new test is not skipped. Historical A/B results are retained unchanged; any post-fix measurements must be recorded separately.

## Refresh-token families

Refresh/logout refresh-token state transactions are concentrated in `AuthRefreshTx`. `AuthService.login()` runs without an outer `@Transactional` so slow BCrypt password verification does not hold a database connection; only `AuthRefreshTx.issueLoginSession` opens a short write transaction. Auth writers (refresh, logout, family-wide reuse revocation) are a separate lock tree from reservations. They must not acquire equipment or reservation row locks.

Order inside the auth tree:

`refresh_token_families -> presented refresh_tokens row`

1. Unlocked hash lookup only to learn `family_id`.
2. `SELECT family FOR UPDATE` (and family `@Version` so H2 serializes lost updates).
3. `SELECT presented token FOR UPDATE`.
4. Sibling revocation is `UPDATE refresh_tokens SET revoked_at=… WHERE family_id=? AND revoked_at IS NULL` while already holding the family lock. Do not `FOR UPDATE` the current successor in arbitrary id order.

Token-first locking deadlocks with reuse: refresh of B holds B then waits for the family; replay of rotated A holds A then the family then tries to update B.

H2 `FOR UPDATE` does not serialize; family `@Version` is the CI-stable backstop, same idea as `Reservation.version`. Concurrent double-refresh of still-active A is treated as reuse: at most one HTTP 200, then the family is compromised and **0** active refresh rows remain. The winner's access JWT still works until TTL.

The same rule applies when the rotation's *response* is lost rather than duplicated. If the server commits the rotation of A to B but the `Set-Cookie` never reaches the browser (connection reset between the BFF and the browser, or a request aborted after the backend committed), the browser still holds A. The frontend deliberately keeps the session on a network error, so the next refresh presents A while B is active: that is indistinguishable from a stolen A being replayed, the family is compromised, the user has to sign in again, and a `refresh token reused` warning is logged for what was not an attack. This is accepted, not fixed. The usual mitigation is a short reuse grace window in which presenting the immediate predecessor returns the current successor instead of compromising the family, at the cost of letting a stolen predecessor ride along for that window.

`RefreshTokenMysqlConcurrencyTest` repeats the concurrent + replay cases against MySQL 8.4 via Testcontainers when Docker is present. GitHub Actions must actually run that class (not skip it).

## Redis lock, Rabbit expiry, login throttle, and compensation

Three test layers:

1. **Default CI (H2 + local lock + local expiry + local login throttle).** `./mvnw verify` on GitHub Actions. Covers:
   - **Date-sharded application lock (`ReservationLock.withSlotLocks`)**: splits `[startTime, endTime)` into ascending UTC epoch-day keys (`equipment:{id}:day:{epochDay}`, falling back to equipment-wide lock for invalid/oversized spans > 31 days), acquires in ascending order and releases in reverse order so different-date bookings do not contend on the same application-layer day lock; the database equipment row lock still serializes writes for the same equipment; Redis mode adds exponential backoff with jitter (`10ms..80ms`) plus in-memory `Commands` protocol tests (timeout, retry, compare-and-delete Lua, partial multi-day acquisition rollback, unlock errors must not hide a successful booking).
   - **O(1) time-bucketed RabbitMQ delay ladder**: fixed ladder (`100ms, 500ms, 1s, 5s, 15s, 60s, 300s, 900s, 3600s`) with in-memory queue-declaration cache (`ConcurrentHashMap.newKeySet()`), uniform queue-level `x-message-ttl` (no FIFO HOL blocking), versioned payloads carrying `@deadlineEpochMs` (with legacy bare-format backward compatibility), cascading requeue until `now >= deadline`, and lazy disarm via lock-free status check before re-queuing. Also covers listener duplicate consume, late expiry on APPROVED/CANCELLED/COMPLETED, compensation idempotence, per-row `REQUIRES_NEW` isolation, and expire vs approve/cancel races.
   - **Dual-mode login throttle (`labops.login.mode=local|redis`)**: `LocalLoginAttemptGuard` (bounded-capacity in-memory sliding window) and `RedisLoginAttemptGuard` (atomic Redis ZSET + Lua `ZREMRANGEBYSCORE`/`ZCARD`/`ZADD`/`PEXPIRE`/`ZPOPMAX` sliding windows with fail-closed 503 on `assertAllowed` Redis outage), unit-tested with deterministic clocks and concurrent threads.
2. **Real RabbitMQ.** `RabbitReservationExpiryOrderingIntegrationTest` skips unless `127.0.0.1:5672` is open. That is the only HOL proof against a broker. No Testcontainers.
3. **Real Redis.** Not required in CI. Overlapping creates on default CI use the local date-sharded lock plus equipment `PESSIMISTIC_WRITE`. Redis wait-timeout returns 409 and does **not** skip the database; writers that enter `create` still take the row lock.

`PESSIMISTIC_WRITE` remains the correctness backstop. Compensation lock order stays `Equipment → Reservation` (SQL inspector). A listener crash is recovered by the next compensation scan.

### Interview summary

> I found that reservation state changes and work-order creation acquired the same database locks in opposite orders, creating an ABBA deadlock risk. I unified the order to `Equipment -> Reservation`, sorted multi-row reservation locks by primary key, and added SQL-level integration assertions so the ordering cannot regress silently.
