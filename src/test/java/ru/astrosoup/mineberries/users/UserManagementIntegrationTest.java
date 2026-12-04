package ru.astrosoup.mineberries.users;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import ru.astrosoup.mineberries.integration.AbstractMarketplaceIntegrationTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Checks production role provisioning, administrative mutations and inbox isolation. */
class UserManagementIntegrationTest extends AbstractMarketplaceIntegrationTest {
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) { isolate(registry, "marketplace_users"); }

    @Test
    void codeFreeAdminChangeNotifiesTheOwnerAndOnlyTheOwner() throws Exception {
        var admin = account("ADMIN");
        var owner = account("ACCOUNT_SELF_SERVICE");
        var other = account("ACCOUNT_SELF_SERVICE");
        String nickname = owner.nickname().toUpperCase(java.util.Locale.ROOT);
        write(other, json(patch("/admin/users/{id}", owner.userId()), Map.of("nickname", nickname)))
                .andExpect(status().isForbidden());
        write(admin, json(patch("/admin/users/{id}", owner.userId()), Map.of("nickname", nickname)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.nickname").value(nickname));
        assertThat(jdbc.sql("SELECT count(*) FROM task").query(Long.class).single()).isZero();
        read(owner, get("/account/profile")).andExpect(status().isOk())
                .andExpect(jsonPath("$.nickname").value(nickname));
        read(owner, get("/account/notifications")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].text", containsString("Administrator " + admin.userId())))
                .andExpect(jsonPath("$[0].text", containsString("nickname")));
        long id = jdbc.sql("SELECT notification_id FROM notification WHERE user_id = ?")
                .param(owner.userId()).query(Long.class).single();
        write(other, put("/account/notifications/{id}/read", id)).andExpect(status().isNotFound());
        write(owner, put("/account/notifications/{id}/read", id)).andExpect(status().isNoContent());
    }

    @Test
    void rolesTakeEffectOnExistingSessionsAndBlockingRevokesAccess() throws Exception {
        var admin = account("ADMIN");
        var owner = account("ACCOUNT_SELF_SERVICE", "BUYER");
        long role = jdbc.sql("SELECT role_id FROM role WHERE name = 'BUYER'").query(Long.class).single();
        read(owner, get("/orders")).andExpect(status().isOk());
        write(admin, delete("/admin/users/{id}/roles/{role}", owner.userId(), role)).andExpect(status().isNoContent());
        read(owner, get("/orders")).andExpect(status().isForbidden());
        write(admin, put("/admin/users/{id}/roles/{role}", owner.userId(), role)).andExpect(status().isNoContent());
        read(owner, get("/orders")).andExpect(status().isOk());

        write(admin, json(put("/admin/users/{id}/block", owner.userId()), Map.of("reason", "Policy violation")))
                .andExpect(status().isNoContent());
        read(owner, get("/orders")).andExpect(status().isUnauthorized());
        write(admin, delete("/admin/users/{id}/block", owner.userId())).andExpect(status().isNoContent());
        read(owner, get("/orders")).andExpect(status().isUnauthorized());
        read(admin, get("/admin/users/{id}", owner.userId())).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));
    }
}
