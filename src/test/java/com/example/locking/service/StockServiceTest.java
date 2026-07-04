package com.example.locking.service;

import com.example.locking.exception.OutOfStockException;
import com.example.locking.model.OptimisticStock;
import com.example.locking.model.PessimisticStock;
import com.example.locking.repository.OptimisticStockRepository;
import com.example.locking.repository.PessimisticStockRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.dao.OptimisticLockingFailureException;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
public class StockServiceTest {

    @Autowired
    private StockService stockService;

    @Autowired
    private OptimisticStockRepository optimisticStockRepository;

    @Autowired
    private PessimisticStockRepository pessimisticStockRepository;

    @Test
    public void testConcurrentOptimisticLocking() throws Exception {
        System.out.println("========== Starting Optimistic Locking Concurrent Test ==========");
        
        // 1. Initialize stock with quantity = 1
        OptimisticStock stock = new OptimisticStock("Optimistic Surprise Bag", 1);
        stock = optimisticStockRepository.save(stock);
        final Long stockId = stock.getId();

        ExecutorService executor = Executors.newFixedThreadPool(2);

        // 2. Fire two concurrent buy requests with a delay to force a race condition
        CompletableFuture<Void> task1 = CompletableFuture.runAsync(() -> {
            System.out.println("Thread 1: Attempting to buy item...");
            stockService.buyOptimistic(stockId, 200);
            System.out.println("Thread 1: Successfully bought item.");
        }, executor);

        CompletableFuture<Void> task2 = CompletableFuture.runAsync(() -> {
            System.out.println("Thread 2: Attempting to buy item...");
            // Small offset to ensure Thread 1 reads first, but both are in the transaction together
            try { Thread.sleep(50); } catch (InterruptedException e) {}
            stockService.buyOptimistic(stockId, 200);
            System.out.println("Thread 2: Successfully bought item.");
        }, executor);

        // 3. Wait for tasks and check exceptions
        Exception exception = null;
        try {
            CompletableFuture.allOf(task1, task2).get();
        } catch (ExecutionException e) {
            exception = (Exception) e.getCause();
            System.out.println("Caught Expected Concurrent Update Exception: " + exception.getClass().getName());
            System.out.println("Exception message: " + exception.getMessage());
        }

        // 4. Assertions
        assertNotNull(exception, "We expect one of the transactions to fail due to write collision");
        assertTrue(
            exception instanceof OptimisticLockingFailureException || 
            exception instanceof ObjectOptimisticLockingFailureException ||
            exception.getCause() instanceof org.hibernate.StaleObjectStateException,
            "Failed transaction should throw an Optimistic Locking exception"
        );

        // 5. Verify final stock quantity is 0 (no double booking / overselling)
        OptimisticStock finalStock = optimisticStockRepository.findById(stockId).orElseThrow();
        System.out.println("Final Optimistic Stock Quantity: " + finalStock.getQuantity());
        assertEquals(0, finalStock.getQuantity(), "Stock should be decremented exactly once to 0");
        
        executor.shutdown();
    }

    @Test
    public void testConcurrentPessimisticLocking() throws Exception {
        System.out.println("========== Starting Pessimistic Locking Concurrent Test ==========");

        // 1. Initialize stock with quantity = 1
        PessimisticStock stock = new PessimisticStock("Pessimistic Surprise Bag", 1);
        stock = pessimisticStockRepository.save(stock);
        final Long stockId = stock.getId();

        ExecutorService executor = Executors.newFixedThreadPool(2);

        // 2. Fire two concurrent buy requests
        CompletableFuture<Void> task1 = CompletableFuture.runAsync(() -> {
            System.out.println("Thread A: Attempting to buy item (Acquiring SELECT FOR UPDATE lock)...");
            stockService.buyPessimistic(stockId, 300); // Thread A holds lock for 300ms
            System.out.println("Thread A: Successfully bought item and committed.");
        }, executor);

        CompletableFuture<Void> task2 = CompletableFuture.runAsync(() -> {
            // Small sleep to ensure Thread A locks first
            try { Thread.sleep(50); } catch (InterruptedException e) {}
            System.out.println("Thread B: Attempting to buy item (Should block waiting for Thread A)...");
            stockService.buyPessimistic(stockId, 0);
            System.out.println("Thread B: Successfully bought item.");
        }, executor);

        // 3. Wait for tasks and check exceptions
        Exception exception = null;
        try {
            CompletableFuture.allOf(task1, task2).get();
        } catch (ExecutionException e) {
            exception = (Exception) e.getCause();
            System.out.println("Caught Expected Business Exception on Thread B: " + exception.getClass().getName());
            System.out.println("Exception message: " + exception.getMessage());
        }

        // 4. Assertions
        assertNotNull(exception, "We expect one of the transactions to fail because stock is 0 after lock release");
        assertTrue(exception instanceof OutOfStockException, "Thread B should fail with business OutOfStockException");

        // 5. Verify final stock quantity is 0
        PessimisticStock finalStock = pessimisticStockRepository.findById(stockId).orElseThrow();
        System.out.println("Final Pessimistic Stock Quantity: " + finalStock.getQuantity());
        assertEquals(0, finalStock.getQuantity(), "Stock should be decremented exactly once to 0");

        executor.shutdown();
    }
}
