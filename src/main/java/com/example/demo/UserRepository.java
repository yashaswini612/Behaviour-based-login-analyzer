package com.example.demo;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;
import java.util.List;

public interface UserRepository extends JpaRepository<User, Long> {

    // ✅ Find user by email (used in login)
    Optional<User> findByEmail(String email);

    // ✅ Check if email exists (for validation / signup)
    boolean existsByEmail(String email);

    // ✅ Admin dashboard (get all users by country)
    List<User> findByCountry(String country);

    // ✅ Admin dashboard (get users by city)
    List<User> findByCity(String city);
}