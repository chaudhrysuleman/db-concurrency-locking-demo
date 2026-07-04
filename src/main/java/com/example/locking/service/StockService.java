package com.example.locking.service;

import com.example.locking.exception.OutOfStockException;
import com.example.locking.model.OptimisticStock;
import com.example.locking.model.PessimisticStock;
import com.example.locking.repository.OptimisticStockRepository;
import com.example.locking.repository.PessimisticStockRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class StockService {

    @Autowired
    private OptimisticStockRepository optimisticStockRepository;

    @Autowired
    private PessimisticStockRepository pessimisticStockRepository;

    @Transactional
    public void buyOptimistic(Long id, long delayMs) {
        OptimisticStock stock = optimisticStockRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Item not found"));

        if (stock.getQuantity() <= 0) {
            throw new OutOfStockException("Item is out of stock");
        }

        // Force a delay to let another concurrent thread fetch the same version
        if (delayMs > 0) {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        stock.setQuantity(stock.getQuantity() - 1);
        optimisticStockRepository.save(stock);
    }

    @Transactional
    public void buyPessimistic(Long id, long delayMs) {
        PessimisticStock stock = pessimisticStockRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new IllegalArgumentException("Item not found"));

        if (stock.getQuantity() <= 0) {
            throw new OutOfStockException("Item is out of stock");
        }

        // Force a delay to let another concurrent thread try to fetch (which will be
        // blocked)
        if (delayMs > 0) {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        stock.setQuantity(stock.getQuantity() - 1);
        pessimisticStockRepository.save(stock);
    }
}
