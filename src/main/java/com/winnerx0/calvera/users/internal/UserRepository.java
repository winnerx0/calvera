package com.winnerx0.calvera.users.internal;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
interface UserRepository extends JpaRepository<User, Long> {

    Optional<User> findByEmail(String email);

    Optional<User> findByGithubAccountId(long githubAccountId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.githubAccountId = :githubAccountId")
    Optional<User> lockGithubUser(long githubAccountId);

    @Query("""
            select u.id from User u
            where u.githubAccountId is null and
                (lower(u.legacyUsername) = lower(:login) or lower(u.name) = lower(:login)
                    or lower(u.email) = lower(:email) or u.id in :connectionUserIds)
            order by u.id
            """)
    List<Long> findLegacyCandidates(String login, String email, List<Long> connectionUserIds);

    @Modifying
    @Query(value = """
            UPDATE users SET github_account_id = :githubAccountId
            WHERE id = :userId AND github_account_id IS NULL
            """, nativeQuery = true)
    int linkLegacyAccount(long userId, long githubAccountId);

    @Modifying
    @Query(value = """
            INSERT INTO users (github_account_id, name, email, picture, role, joined_at)
            VALUES (:githubAccountId, :name, :email, :picture, 'USER', NOW())
            ON CONFLICT (github_account_id) DO NOTHING
            """, nativeQuery = true)
    void insertGithubAccount(long githubAccountId, String name, String email, String picture);
}
