package com.hotel.system.repository;

import com.hotel.system.entity.Review;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface ReviewRepository extends JpaRepository<Review, String> {

    Optional<Review> findByCustomerId(String customerId);

    boolean existsByCustomerId(String customerId);

    @EntityGraph(attributePaths = {"customer", "customer.user"})
    List<Review> findAllByOrderByUpdateDateDesc();

    @Override
    @EntityGraph(attributePaths = {"customer", "customer.user"})
    Page<Review> findAll(Pageable pageable);

    @EntityGraph(attributePaths = {"customer", "customer.user"})
    Page<Review> findByRate(Integer rate, Pageable pageable);

    @Query("SELECT COALESCE(AVG(r.rate), 0.0) FROM Review r")
    Double getAverageRating();

    @Query("SELECT r.rate, COUNT(r) FROM Review r GROUP BY r.rate")
    List<Object[]> countGroupByRate();
}
