package com.winnerx0.calvera.users.internal;

import com.winnerx0.calvera.github.GithubConnectionService;
import com.winnerx0.calvera.users.UserService;
import com.winnerx0.calvera.users.UserView;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Service
@RequiredArgsConstructor
class UserServiceImpl implements UserService {

    private final UserRepository userRepository;
    private final GithubConnectionService githubConnectionService;

    @Override
    @Transactional
    public long findOrCreateGithubUser(long githubAccountId, String username, String email, String picture, String githubAccessToken) {
        String profileEmail = email != null ? email : username;
        if (userRepository.findByGithubAccountId(githubAccountId).isEmpty()) {
            List<Long> connectionUserIds = githubConnectionService.findUsersWithAccessToken(githubAccessToken);
            List<Long> candidates = userRepository.findLegacyCandidates(username, profileEmail,
                    connectionUserIds.isEmpty() ? List.of(-1L) : connectionUserIds);
            List<Long> verified = new ArrayList<>();
            for (Long candidate : candidates) {
                boolean sameAccount = githubConnectionService.findAccessToken(candidate)
                        .map(token -> Objects.equals(token, githubAccessToken)
                                || githubConnectionService.identifyGithubAccount(token).filter(id -> id == githubAccountId).isPresent())
                        .orElse(false);
                if (sameAccount) {
                    verified.add(candidate);
                }
            }
            if (verified.size() > 1) {
                throw new IllegalStateException("More than one legacy account is linked to this GitHub account");
            }
            if (verified.isEmpty()) {
                userRepository.insertGithubAccount(githubAccountId, username, profileEmail, picture);
            } else {
                userRepository.linkLegacyAccount(verified.getFirst(), githubAccountId);
            }
        }
        User user = userRepository.lockGithubUser(githubAccountId).orElseThrow();
        githubConnectionService.saveOrUpdate(user.getId(), githubAccessToken);
        return user.getId();
    }

    @Override
    public Optional<UserView> findById(Long id) {
        return userRepository.findById(id).map(this::toView);
    }

    @Override
    @Transactional
    public Optional<UserView> updateUsername(Long id, String username) {
        return userRepository.findById(id).map(user -> {
            user.setName(username);
            return toView(userRepository.save(user));
        });
    }

    private UserView toView(User user) {
        return new UserView(user.getId(), user.getName(), user.getEmail(), user.getPicture(), user.getJoinedAt());
    }
}
