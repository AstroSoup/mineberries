package ru.astrosoup.mineberries.users.persistence;

import java.util.List;

import jakarta.persistence.Tuple;
import org.springframework.stereotype.Repository;
import ru.astrosoup.mineberries.support.persistence.SqlStore;
import ru.astrosoup.mineberries.users.model.UserViews;

/** JPA account projections, role grants, blocks, and owner-scoped inbox queries. */
@Repository
public class UserStore extends SqlStore {
    private static final String PROFILE = """
            SELECT u.user_id, u.nickname,
                CASE WHEN u.status = 'ACTIVE' AND EXISTS (
                    SELECT 1 FROM user_block b WHERE b.user_id = u.user_id AND b.lifted_at IS NULL
                ) THEN 'BLOCKED' ELSE u.status END AS status,
                EXISTS (SELECT 1 FROM account_avatar a WHERE a.user_id = u.user_id) AS has_picture
            FROM app_user u
            """;

    public UserViews.Profile profile(long userId, boolean lock) {
        return profile(row(PROFILE + " WHERE u.user_id = :id" + (lock ? " FOR NO KEY UPDATE OF u" : ""), "id", userId));
    }

    public List<UserViews.Profile> profiles(String nickname, long after, int limit) {
        return rows(PROFILE + """
                WHERE u.user_id > :after AND position(lower(:nickname) IN lower(u.nickname)) > 0
                ORDER BY u.user_id LIMIT :limit
                """, "after", after, "nickname", nickname, "limit", limit).stream().map(UserStore::profile).toList();
    }

    public UserViews.Profile activeProfile(String nickname) {
        return profile(row(PROFILE + " WHERE lower(u.nickname) = lower(:name) AND u.status = 'ACTIVE'", "name", nickname));
    }

    public void block(long userId, long actor, String reason) {
        write("INSERT INTO user_block (user_id, admin_id, reason) VALUES (:id, :actor, :reason)",
                "id", userId, "actor", actor, "reason", reason);
        write("UPDATE app_user SET status = 'BLOCKED' WHERE user_id = :id", "id", userId);
    }

    public void unblock(long userId) {
        write("UPDATE user_block SET lifted_at = CURRENT_TIMESTAMP WHERE user_id = :id AND lifted_at IS NULL", "id", userId);
        write("UPDATE app_user SET status = 'ACTIVE' WHERE user_id = :id AND status = 'BLOCKED'", "id", userId);
    }

    public List<UserViews.Role> roles(Long userId) {
        return rows("""
                SELECT r.role_id, r.name, r.description FROM role r
                """ + (userId == null ? "" : " JOIN user_role u ON u.role_id = r.role_id AND u.user_id = :user") +
                " ORDER BY r.name", userId == null ? new Object[0] : new Object[]{"user", userId})
                .stream().map(this::role).toList();
    }

    public UserViews.Role findRole(long roleId, boolean lock) {
        var row = row("SELECT role_id, name, description FROM role WHERE role_id = :id"
                + (lock ? " FOR UPDATE" : ""), "id", roleId);
        return row == null ? null : role(row);
    }

    public List<String> permissions() {
        return rows("SELECT code FROM permission ORDER BY code").stream().map(r -> r.get("code", String.class)).toList();
    }

    public long createRole(String name, String description) {
        return scalar("INSERT INTO role (name, description) VALUES (:name, :description) RETURNING role_id", Long.class,
                "name", name, "description", description);
    }

    public void updateRole(long id, String description) {
        write("UPDATE role SET description = :description WHERE role_id = :id", "id", id, "description", description);
    }

    public void deleteRole(long roleId) { write("DELETE FROM role WHERE role_id = :id", "id", roleId); }

    public void setRolePermission(long id, String code, boolean add) {
        if (add) {
            write("""
                    INSERT INTO role_permission (role_id, permission_id)
                    SELECT :id, permission_id FROM permission WHERE code = :code ON CONFLICT DO NOTHING
                    """, "id", id, "code", code);
        } else {
            write("DELETE FROM role_permission USING permission WHERE role_id = :id AND role_permission.permission_id = "
                    + "permission.permission_id AND code = :code", "id", id, "code", code);
        }
    }

    public boolean setUserRole(long user, long role, long actor, boolean add) {
        return (add ? write("""
                INSERT INTO user_role (user_id, role_id, assigned_by) VALUES (:user, :role, :actor) ON CONFLICT DO NOTHING
                """, "user", user, "role", role, "actor", actor)
                : write("DELETE FROM user_role WHERE user_id = :user AND role_id = :role", "user", user, "role", role)) > 0;
    }

    public void notify(long user, String type, String text) {
        write("INSERT INTO notification (user_id, type, text) VALUES (:user, :type, :text)",
                "user", user, "type", type, "text", text);
    }

    public List<UserViews.Notification> notifications(long user, long before, int limit) {
        return rows("""
                SELECT notification_id, type, text, is_read, created_at FROM notification
                WHERE user_id = :user AND notification_id < :before ORDER BY notification_id DESC LIMIT :limit
                """, "user", user, "before", before, "limit", limit).stream().map(r -> new UserViews.Notification(
                r.get("notification_id", Long.class), r.get("type", String.class), r.get("text", String.class),
                r.get("is_read", Boolean.class), instant(r, "created_at"))).toList();
    }

    public boolean markRead(long user, long id) {
        return write("UPDATE notification SET is_read = TRUE WHERE user_id = :user AND notification_id = :id",
                "user", user, "id", id) > 0;
    }

    private UserViews.Role role(Tuple row) {
        long id = row.get("role_id", Long.class);
        var permissions = rows("""
                SELECT p.code FROM permission p JOIN role_permission rp USING (permission_id)
                WHERE rp.role_id = :id ORDER BY p.code
                """, "id", id).stream().map(r -> r.get("code", String.class)).toList();
        return new UserViews.Role(id, row.get("name", String.class), row.get("description", String.class), permissions);
    }

    private static UserViews.Profile profile(Tuple row) {
        return row == null ? null : new UserViews.Profile(row.get("user_id", Long.class), row.get("nickname", String.class),
                row.get("status", String.class), row.get("has_picture", Boolean.class));
    }
}
