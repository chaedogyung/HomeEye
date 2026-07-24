package com.homeEye.repository;

import com.homeEye.entity.Users;
import org.springframework.data.jpa.repository.JpaRepository;

public interface UsersRepository extends JpaRepository <Users, Long>{
    Users findByEmail(String email);
}
