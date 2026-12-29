package com.tinniestudio.api.modules.user.repository;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.tinniestudio.api.shared.entity.DomainEnums.AccountStatus;
import com.tinniestudio.api.shared.entity.DomainEnums.AuthProvider;
import com.tinniestudio.api.shared.entity.User;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface UserRepository extends JpaRepository<User, UUID> {

    Optional<User> findByEmail(String email);

    Optional<User> findByProviderAndProviderId(AuthProvider provider, String providerId);

    /**
     * Scoped to exclude soft-deleted accounts: a soft-deleted user's email must not
     * permanently
     * block that address from being used to register again. Used by
     * AuthService.register for
     * the duplicate-email check.
     *
     * Deliberately NOT applied to {@link #findByEmail(String)} that method is
     * relied on by
     * login/resend-verification/forgot-password/OAuth2 linking to fetch a
     * soft-deleted user so
     * they can be explicitly rejected via the existing
     * isActive()/AccountNotActiveException path,
     * not silently treated as "no such user".
     */
    boolean existsByEmailAndDeletedAtIsNull(String email);

    /**
     * Every non-deleted user's id, for fan-out broadcasts (e.g. new-content
     * notifications)
     * a lightweight projection, not full User entities, since a broadcast audience
     * can be the
     * entire user base. Deliberately does not additionally filter on accountStatus:
     * a
     * suspended/banned account still has notification preferences that should be
     * honored the
     * same as any other account, and this spec's own audience rule is "every user
     * who hasn't
     * opted out," not "every user in good standing."
     */
    @Query("SELECT u.id FROM User u WHERE u.deletedAt IS NULL")
    List<UUID> findAllActiveUserIds();

    @Query("SELECT u FROM User u WHERE u.emailVerificationToken = :token AND u.deletedAt IS NULL")
    Optional<User> findByEmailVerificationToken(@Param("token") String token);

    @Query("SELECT u FROM User u WHERE u.passwordResetToken = :token AND u.deletedAt IS NULL")
    Optional<User> findByPasswordResetToken(@Param("token") String token);

    Page<User> findAllByOrderByCreatedAtDesc(Pageable pageable);

    // CAST(:search AS string) is required: when :search is bound NULL,
    // PostgreSQL/pgjdbc can't
    // infer a type for the LOWER(CONCAT(...)) expression's parameter and defaults
    // it to bytea,
    // throwing "function lower(bytea) does not exist" a well-known JPQL+Postgres
    // gotcha for
    // this exact "optional filter" pattern. The explicit cast forces the correct
    // text type
    // regardless of whether a search term was actually provided.
    @Query("""
            SELECT u FROM User u
            WHERE (:status IS NULL OR u.accountStatus = :status)
            AND (:search IS NULL OR LOWER(u.email) LIKE LOWER(CONCAT('%', CAST(:search AS string), '%')))
            ORDER BY u.createdAt DESC
            """)
    Page<User> findByFilters(
            @Param("status") AccountStatus status,
            @Param("search") String search,
            Pageable pageable);

    long countByCreatedAtAfter(Instant after);
}
