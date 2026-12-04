package ru.astrosoup.mineberries.users.service;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.auth.persistence.AccountRepository;
import ru.astrosoup.mineberries.support.web.ApiProblem;
import ru.astrosoup.mineberries.users.model.UserViews;
import ru.astrosoup.mineberries.users.persistence.UserStore;

/** Checks a session's current permissions and acquires the same account locks as deletion. */
@Service
public class Access {
    private final AccountRepository accounts;
    private final UserStore users;

    Access(AccountRepository accounts, UserStore users) {
        this.accounts = accounts;
        this.users = users;
    }

    public long require(SessionIdentity session, String permission) {
        if (session == null) throw new ApiProblem(HttpStatus.UNAUTHORIZED, "authentication_required");
        if (!permitted(session.userId(), permission)) throw ApiProblem.forbidden();
        return session.userId();
    }

    public boolean permitted(long user, String permission) { return accounts.permitted(user, permission); }

    public UserViews.Profile profile(long user, boolean lock) {
        var profile = users.profile(user, lock);
        if (profile == null) throw ApiProblem.missing();
        return profile;
    }

    /** Caller holds a transaction; overlapping writes lock positive IDs in ascending order. */
    public void lockActiveAccounts(long first, long second) {
        if (!profile(Math.min(first, second), true).active()
                || first != second && !profile(Math.max(first, second), true).active()) {
            throw ApiProblem.conflict("account_unavailable");
        }
    }
}
