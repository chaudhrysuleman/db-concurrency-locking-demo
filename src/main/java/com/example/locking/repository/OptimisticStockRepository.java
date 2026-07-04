package com.example.locking.repository;

import com.example.locking.model.OptimisticStock;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface OptimisticStockRepository extends JpaRepository<OptimisticStock, Long> {
}
