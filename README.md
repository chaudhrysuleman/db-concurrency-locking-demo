# Database Locking Demo: Optimistic vs. Pessimistic Concurrency

This project is a lightweight Spring Boot application designed to demonstrate and compare **Optimistic Locking** and **Pessimistic Locking** under high-concurrency race conditions.

---

## 1. Core Concepts Explained

When multiple threads or transactions attempt to update the same record (e.g., two users trying to buy the last Surprise Bag at the exact same millisecond), we face a **race condition**. To prevent double-booking or overselling, we must implement database locking.

### A. Optimistic Locking (Application-Level Versioning)
* **How it Works**: 
  * The database table includes a version column (typically annotated with `@Version` in JPA).
  * Every transaction reads the record and notes its current version (e.g., `version = 0`).
  * When updating, the transaction executes:
    `UPDATE stock SET quantity = quantity - 1, version = version + 1 WHERE id = ? AND version = ?`
  * If another thread updated the record in the meantime, the version in the database is now `1`. The update statement matches `0` rows because `WHERE version = 0` is no longer true.
  * Spring catches this and throws an `ObjectOptimisticLockingFailureException`.
* **Pros**: 
  * High throughput (no database-level locking blocks; threads run concurrently).
  * Ideal for read-heavy systems with **low-to-medium contention** (collisions are rare).
* **Cons**:
  * Under **high contention** (many threads competing for the same item), almost all threads will run their business logic, only to fail at the database commit stage. This wastes CPU, memory, and database connections on doomed transactions.

### B. Pessimistic Locking (Database-Level Row Locking)
* **How it Works**:
  * A transaction locks the record immediately when loading it using a database write-lock (e.g., `SELECT ... FOR UPDATE` in SQL, annotated with `@Lock(LockModeType.PESSIMISTIC_WRITE)` in JPA).
  * Any other transaction attempting to read or write this record is **blocked** and waits in a queue until the first transaction commits or rolls back.
  * Once the first transaction commits (decrementing stock to 0), the second transaction is unblocked, reads the updated state (`quantity = 0`), and fails immediately with a business validation exception.
* **Pros**:
  * Prevents write collisions and expensive transaction rollbacks.
  * Guarantees data consistency at the moment of read.
  * Ideal for **high-contention** scenarios where conflict is highly likely.
  * Can easily cause deadlocks or resource starvation if not managed properly.
  * Holding database-level locks for too long (e.g., during network calls or payment gateway processing) will exhaust connection pools and crash the database.

### C. Concurrency Flow Diagrams

![Optimistic vs Pessimistic Locking Infographic](locking_comparison_infographic.png)

*(Below are the detailed step-by-step sequence diagrams of both flows)*

#### 1. Optimistic Locking Flow (Parallel execution, version collision detected at commit time)
```mermaid
sequenceDiagram
    autonumber
    actor Thread1 as Thread 1 (User A)
    actor Thread2 as Thread 2 (User B)
    participant DB as H2 Database (OptimisticStock)

    Thread1->>DB: SELECT id, quantity, version FROM stock WHERE id=1
    Note over Thread1: Reads: stock = 1, version = 0
    Thread2->>DB: SELECT id, quantity, version FROM stock WHERE id=1
    Note over Thread2: Reads: stock = 1, version = 0
    
    Note over Thread1, Thread2: Both threads work in parallel without blocking each other.
    
    Thread1->>DB: UPDATE stock SET quantity=0, version=1 WHERE id=1 AND version=0
    Note over DB: Version matches (0 = 0). DB updates row.
    DB-->>Thread1: 1 row updated (SUCCESS)
    
    Thread2->>DB: UPDATE stock SET quantity=0, version=1 WHERE id=1 AND version=0
    Note over DB: Version in DB is now 1. WHERE condition fails to match.
    DB-->>Thread2: 0 rows updated (FAIL)
    Note over Thread2: Spring throws ObjectOptimisticLockingFailureException
```

#### 2. Pessimistic Locking Flow (Explicit blocking queue, fails fast on release)
```mermaid
sequenceDiagram
    autonumber
    actor ThreadA as Thread A (User A)
    actor ThreadB as Thread B (User B)
    participant DB as H2 Database (PessimisticStock)

    ThreadA->>DB: SELECT ... FROM stock WHERE id=1 FOR UPDATE
    Note over DB: DB grants exclusive Write Lock to Thread A
    DB-->>ThreadA: Returns: stock = 1
    
    ThreadB->>DB: SELECT ... FROM stock WHERE id=1 FOR UPDATE
    Note over DB: Thread B is BLOCKED. Waiting for Thread A to release lock.
    
    ThreadA->>DB: UPDATE stock SET quantity=0 WHERE id=1 & COMMIT
    Note over DB: DB commits changes and releases Lock.
    DB-->>ThreadA: SUCCESS
    
    Note over ThreadB: Thread B is unblocked and acquires Lock.
    DB-->>ThreadB: Returns: stock = 0
    Note over ThreadB: Application detects stock <= 0, throws OutOfStockException
```

---

### D. JPA Entity Lifecycle: Why use `.save()` instead of custom SQL `UPDATE` queries?

When updating the quantity field, we write standard Java code:
```java
stock.setQuantity(stock.getQuantity() - 1);
pessimisticStockRepository.save(stock); // or let transactional dirty-checking commit it automatically
```

#### Why we do this (The Native JPA Way):
1. **Dirty Checking**: When an entity is loaded via `findById` (or `findByIdForUpdate`), it becomes a **Managed Entity** in the JPA Persistence Context (L1 Cache). Any changes to its properties in memory are automatically tracked. When the `@Transactional` method ends, Hibernate dirty-checks the object and auto-generates the corresponding `UPDATE` statement.
2. **Avoiding Stale Cache**: Direct `@Modifying` queries bypass the Hibernate L1 Cache. If you execute a direct update statement, your Java object in memory remains out-of-sync, leading to stale data bugs if that object is read again later in the transaction.
3. **Automatic Versioning**: Custom SQL update queries bypass Hibernate's automatic `@Version` processing, which completely breaks Optimistic Locking concurrency protection.

---

## 2. High-Contention Scenario: Which is Best?

If there is a **high volume of concurrent threads trying to buy the exact same item** (e.g., 100 users trying to buy 1 Surprise Bag), **Pessimistic Locking (combined with a Reservation TTL)** is the best approach.

### Why Pessimistic Locking is Superior for High Contention:
1. **Fails Fast & Saves Resources**: Rather than letting 100 threads read the database, process payment logic, and fail at commit time (Optimistic), Pessimistic locking forces them to queue up. The second thread in queue instantly sees that the stock is 0 and fails immediately with an `OutOfStockException`, saving substantial system resources.
2. **Predictable Performance**: In Optimistic locking, under high contention, the cost of retries and rollbacks degrades database performance exponentially. Pessimistic locking maintains linear throughput.

### The Golden Rule of Pessimistic Locking (The TGTG Architecture):
You must **never** hold a pessimistic database lock during a slow network operation (like payment processing, which takes 10–30 seconds). 
Instead, use a **Reserve-and-Pay** flow:
1. Acquire a pessimistic lock (`SELECT FOR UPDATE`) for a **few milliseconds** inside a fast transaction.
2. Decrement stock and write a `Reservation` record with a status of `PENDING` and a 5-minute expiration timestamp (TTL).
3. Commit and release the database lock.
4. Let the user pay. If the payment succeeds, change status to `COMPLETED`. If it fails or times out, release the reservation and put the stock back.

---

## 3. How to Run and Verify the Demo

### Prerequisites
* Java 17+
* Maven

### Run the Integration Tests
Run the following command from the `db-concurrency-locking-demo` directory:
```bash
mvn clean test
```

### Observing the Logs
During execution, look at the H2 SQL console logs generated by the test runner:

#### 1. Optimistic Locking Test (`testConcurrentOptimisticLocking`):
Notice both threads read `version = 0`, then Thread 1 updates successfully, and Thread 2 throws an exception:
```text
Thread 1: Attempting to buy item...
Thread 2: Attempting to buy item...
Hibernate: select ... os.version from optimistic_stock os where os.id=?
Hibernate: select ... os.version from optimistic_stock os where os.id=?

# Thread 1 commits first:
Hibernate: update optimistic_stock set quantity=?, version=? where id=? and version=0
Thread 1: Successfully bought item.

# Thread 2 fails because version in DB is now 1:
Hibernate: update optimistic_stock set quantity=?, version=? where id=? and version=0
Caught Expected Concurrent Update Exception: org.springframework.orm.ObjectOptimisticLockingFailureException
```

#### 2. Pessimistic Locking Test (`testConcurrentPessimisticLocking`):
Notice Thread A locks the row first. Thread B blocks and waits. Once Thread A commits, Thread B resumes, reads quantity = 0, and fails gracefully with our business exception:
```text
Thread A: Attempting to buy item (Acquiring SELECT FOR UPDATE lock)...
Thread B: Attempting to buy item (Should block waiting for Thread A)...
Hibernate: select ... from pessimistic_stock where id=? for update

# Thread A updates and releases lock:
Hibernate: update pessimistic_stock set quantity=? where id=?
Thread A: Successfully bought item and committed.

# Thread B is now unblocked and reads the locked row:
Hibernate: select ... from pessimistic_stock where id=? for update
Caught Expected Business Exception on Thread B: com.example.locking.exception.OutOfStockException: Item is out of stock
```
