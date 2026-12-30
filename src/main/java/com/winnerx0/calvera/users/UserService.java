package com.winnerx0.calvera.users;

import java.util.Optional;

public interface UserService {

    long findOrCreateGithubUser(long githubAccountId, String username, String email, String picture, String githubAccessToken);

    Optional<UserView> findById(Long id);

    Optional<UserView> updateUsername(Long id, String username);
}
