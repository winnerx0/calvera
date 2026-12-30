package com.winnerx0.calvera.github.internal;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
interface GithubConnectionRepository extends JpaRepository<GithubConnection, Long> {

    Optional<GithubConnection> findFirstByUserIdOrderByUpdatedAtDescIdDesc(Long userId);

    @Query("select c.userId from GithubConnection c where c.accessToken = :accessToken")
    List<Long> findUsersWithAccessToken(String accessToken);
}
