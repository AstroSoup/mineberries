package ru.astrosoup.mineberries.users.service;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.auth.persistence.AccountRepository;
import ru.astrosoup.mineberries.auth.persistence.AvatarRepository;
import ru.astrosoup.mineberries.auth.persistence.ChallengeRepository;
import ru.astrosoup.mineberries.auth.persistence.SessionRepository;
import ru.astrosoup.mineberries.auth.service.AccountAvatar;
import ru.astrosoup.mineberries.auth.service.AuthProblem;
import ru.astrosoup.mineberries.auth.service.AuthSecrets;
import ru.astrosoup.mineberries.moderation.service.Operations;
import ru.astrosoup.mineberries.support.web.ApiProblem;
import ru.astrosoup.mineberries.users.model.UserViews;
import ru.astrosoup.mineberries.users.persistence.UserStore;

/** Own-profile reads, administrative account changes, and delegated role management. */
@Service
@Transactional
public class Users {
    private static final Set<String> BUILTIN = Set.of("ADMIN", "BUYER", "SELLER", "ACCOUNT_SELF_SERVICE");
    private final Access access;
    private final UserStore users;
    private final AccountRepository accounts;
    private final AvatarRepository avatars;
    private final ChallengeRepository challenges;
    private final SessionRepository sessions;
    private final AuthSecrets secrets;
    private final Operations operations;
    private final Clock clock;

    Users(Access access, UserStore users, AccountRepository accounts, AvatarRepository avatars,
          ChallengeRepository challenges, SessionRepository sessions, AuthSecrets secrets, Operations operations,
          Clock clock) {
        this.access = access;
        this.users = users;
        this.accounts = accounts;
        this.avatars = avatars;
        this.challenges = challenges;
        this.sessions = sessions;
        this.secrets = secrets;
        this.operations = operations;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public UserViews.Profile me(SessionIdentity caller) { return access.profile(access.require(caller, "profile.view_own"), false); }

    @Transactional(readOnly = true)
    public UserViews.Buyer buyer(SessionIdentity caller, String nickname) {
        long actor = access.require(caller, "order.p2p");
        if (nickname == null || !nickname.matches("[A-Za-z0-9_]{3,16}")) throw ApiProblem.invalid();
        var target = users.activeProfile(nickname);
        if (target == null || target.userId() == actor || !target.active() || !access.permitted(target.userId(), "order.create")) {
            throw ApiProblem.missing();
        }
        return new UserViews.Buyer(target.userId(), target.nickname());
    }

    @Transactional(readOnly = true)
    public List<UserViews.Profile> list(SessionIdentity caller, String nickname, long after, int limit) {
        access.require(caller, "user.view");
        if (nickname.length() > 16 || after < 0) throw ApiProblem.invalid();
        return users.profiles(nickname, after, ApiProblem.limit(limit));
    }

    @Transactional(readOnly = true)
    public UserViews.Profile view(SessionIdentity caller, long user) {
        access.require(caller, "user.view");
        return access.profile(user, false);
    }

    @Transactional(readOnly = true)
    public List<UserViews.Role> userRoles(SessionIdentity caller, long user) {
        access.require(caller, "role.view");
        access.profile(user, false);
        return users.roles(user);
    }

    @Transactional(readOnly = true)
    public List<UserViews.Notification> notifications(SessionIdentity caller, long before, int limit) {
        if (before < 1) throw ApiProblem.invalid();
        return users.notifications(access.require(caller, "notification.view_own"), before, ApiProblem.limit(limit));
    }

    public void readNotification(SessionIdentity caller, long id) {
        if (!users.markRead(access.require(caller, "notification.view_own"), id)) throw ApiProblem.missing();
    }

    public UserViews.Profile edit(SessionIdentity caller, long user, String nickname, String password) {
        long actor = access.require(caller, "user.edit");
        var profile = editable(actor, user);
        if (nickname == null && password == null) throw ApiProblem.invalid();
        var changed = new ArrayList<String>();
        if (nickname != null && !nickname.equals(profile.nickname())) {
            if (!nickname.matches("[A-Za-z0-9_]{3,16}")) throw ApiProblem.invalid();
            challenges.lockRecipient(nickname.toLowerCase(Locale.ROOT));
            if (accounts.nicknameTaken(nickname, user)) throw ApiProblem.conflict("nickname_unavailable");
            accounts.changeNickname(user, nickname);
            changed.add("nickname");
        }
        if (password != null) {
            accounts.changePassword(user, secrets.passwordHash(ApiProblem.text(password, 1024)));
            sessions.revokeAll(user, clock.instant());
            challenges.forgetPendingPasswords(user);
            changed.add("password");
        }
        if (!changed.isEmpty()) edited(actor, user, String.join(", ", changed));
        return access.profile(user, false);
    }

    public void picture(SessionIdentity caller, long user, String type, byte[] bytes) {
        long actor = access.require(caller, "user.edit");
        editable(actor, user);
        if (bytes == null) avatars.delete(user);
        else {
            try {
                avatars.put(user, AccountAvatar.normalize(type, bytes));
            } catch (AuthProblem invalid) {
                throw new ApiProblem(invalid.status(), invalid.code());
            }
        }
        edited(actor, user, "picture");
    }

    public void block(SessionIdentity caller, long user, String reason) {
        long actor = access.require(caller, "user.block");
        if (actor == user || access.permitted(user, "admin.grant") && !access.permitted(actor, "admin.grant")) {
            throw ApiProblem.forbidden();
        }
        ApiProblem.text(reason, 500);
        var profile = editable(actor, user);
        if (profile.active()) {
            users.block(user, actor, reason);
            sessions.revokeAll(user, clock.instant());
            edited(actor, user, "account access blocked");
        }
    }

    public void unblock(SessionIdentity caller, long user) {
        long actor = access.require(caller, "user.unblock");
        if (!editable(actor, user).active()) {
            users.unblock(user);
            edited(actor, user, "account access restored");
        }
    }

    @Transactional(readOnly = true)
    public List<UserViews.Role> roles(SessionIdentity caller) {
        access.require(caller, "role.view");
        return users.roles(null);
    }

    @Transactional(readOnly = true)
    public List<String> permissions(SessionIdentity caller) {
        access.require(caller, "role.view");
        return users.permissions();
    }

    public UserViews.Role createRole(SessionIdentity caller, String name, String description) {
        long actor = access.require(caller, "role.manage");
        if (name == null || !name.matches("[A-Z][A-Z0-9_]{1,39}") || BUILTIN.contains(name)) throw ApiProblem.invalid();
        long role = users.createRole(name, description == null ? null : ApiProblem.text(description, 500));
        operations.audit(actor, null, "ROLE_CREATED", "Created role " + role);
        return users.findRole(role, false);
    }

    public void updateRole(SessionIdentity caller, long id, String description, boolean delete) {
        long actor = access.require(caller, "role.manage");
        var role = customRole(id);
        mayDelegate(actor, role);
        if (delete) users.deleteRole(id);
        else users.updateRole(id, ApiProblem.text(description, 500));
        operations.audit(actor, null, delete ? "ROLE_DELETED" : "ROLE_EDITED", "Updated role " + id);
    }

    public void rolePermission(SessionIdentity caller, long id, String code, boolean add) {
        long actor = access.require(caller, "permission.assign");
        var role = customRole(id);
        mayDelegate(actor, role);
        if (!users.permissions().contains(code)) throw ApiProblem.missing();
        if (!access.permitted(actor, code) || code.equals("admin.grant")) throw ApiProblem.forbidden();
        users.setRolePermission(id, code, add);
        operations.audit(actor, null, "ROLE_PERMISSION_EDITED", "Updated permissions of role " + id);
    }

    public void userRole(SessionIdentity caller, long user, long roleId, boolean add) {
        long actor = access.require(caller, "role.assign");
        if (actor == user) throw ApiProblem.forbidden();
        editable(actor, user);
        var role = users.findRole(roleId, true);
        if (role == null) throw ApiProblem.missing();
        if (role.name().equals("ADMIN") && !access.permitted(actor, "admin.grant")) throw ApiProblem.forbidden();
        // Admins may provision the built-in participant roles without being participants themselves.
        if (!BUILTIN.contains(role.name())) mayDelegate(actor, role);
        if (users.setUserRole(user, roleId, actor, add)) edited(actor, user, "roles");
    }

    private UserViews.Profile editable(long actor, long user) {
        var profile = access.profile(user, true);
        if (profile.status().equals("DELETED")) throw ApiProblem.conflict("account_deleted");
        if (!access.permitted(actor, "admin.grant") && users.roles(user).stream()
                .filter(role -> !BUILTIN.contains(role.name()) || role.name().equals("ADMIN"))
                .flatMap(role -> role.permissions().stream()).anyMatch(code -> !access.permitted(actor, code))) {
            throw ApiProblem.forbidden();
        }
        return profile;
    }

    private UserViews.Role customRole(long id) {
        var role = users.findRole(id, true);
        if (role == null) throw ApiProblem.missing();
        if (BUILTIN.contains(role.name())) throw ApiProblem.conflict("built_in_role");
        return role;
    }

    private void mayDelegate(long actor, UserViews.Role role) {
        if (role.permissions().stream().anyMatch(code -> !access.permitted(actor, code))) throw ApiProblem.forbidden();
    }

    private void edited(long actor, long user, String fields) {
        users.notify(user, "SYSTEM", "Administrator " + actor + " updated: " + fields);
        operations.audit(actor, null, "ACCOUNT_ADMIN_EDIT", "Account " + user + " updated: " + fields);
    }
}
