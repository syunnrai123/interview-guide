package interview.guide.modules.interview.position.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 用户自定义职位（自定义 JD 及解析出的面试方向分类），供创建面试时复用
 */
@Entity
@Table(name = "custom_positions", indexes = {
    @Index(name = "idx_custom_positions_user_created", columnList = "user_id,created_at")
})
@Data
public class CustomPositionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // 所属用户（按登录账号隔离自定义职位）
    @Column(name = "user_id", nullable = false, updatable = false)
    private Long userId;

    // 职位名称（用户可见的显示名）
    @Column(nullable = false, length = 128)
    private String name;

    // JD 原文（出题依据）
    @Column(name = "jd_text", nullable = false, columnDefinition = "TEXT")
    private String jdText;

    // JD 解析出的分类列表（JSON）
    @Column(name = "categories_json", nullable = false, columnDefinition = "TEXT")
    private String categoriesJson;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
    }
}
