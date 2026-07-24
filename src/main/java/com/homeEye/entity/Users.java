package com.homeEye.entity;

import com.homeEye.constant.Role;
import com.homeEye.dto.UsersFormDto;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.LocalDateTime;

@Entity
@Table(name = "users") // 이전에 설계한 MySQL DDL 테이블명과 일치시킴 (예약어 방지)
@Getter
@Setter
@ToString
public class Users {

    @Id
    @Column(name="id") // DDL과 동일하게 id로 통일 (또는 member_id 유지 가능)
    @GeneratedValue(strategy = GenerationType.IDENTITY) // MySQL AUTO_INCREMENT 사용을 위해 IDENTITY로 변경
    private Long id;

    @Column(nullable = false, length = 50)
    private String nickname;

    @Column(nullable = false, unique = true, length = 100)
    private String email;

    @Column(nullable = false, length = 255)
    private String password;

    @Enumerated(EnumType.STRING)
    private Role role;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt; // 가입 일시

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt; // 정보 수정 일시

    // Hibernate 어노테이션 대신 순수 JPA 스펙을 사용하여 시간 자동 기록
    @PrePersist
    protected void onCreate() {
        this.createdAt = LocalDateTime.now();
        this.updatedAt = LocalDateTime.now();
    }

    @PreUpdate
    protected void onUpdate() {
        this.updatedAt = LocalDateTime.now();
    }

    public static Users createUser(UsersFormDto usersFormDto, PasswordEncoder passwordEncoder){
        Users users = new Users();

        users.setNickname(usersFormDto.getNickname());
        users.setEmail(usersFormDto.getEmail());
        String password = passwordEncoder.encode(usersFormDto.getPassword());
        users.setPassword(password);
        users.setRole(Role.USER);

        return users;
    }
}