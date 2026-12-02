package ru.astrosoup.mineberries.auth.api;

import java.util.List;

import io.swagger.v3.oas.annotations.enums.SecuritySchemeIn;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import ru.astrosoup.mineberries.auth.security.AuthCookies;

/** Documents the session and CSRF schemes and requires both for avatar writes in OpenAPI. */
@Configuration
@SecurityScheme(name = "session", type = SecuritySchemeType.APIKEY, in = SecuritySchemeIn.COOKIE,
        paramName = AuthCookies.SESSION_COOKIE)
@SecurityScheme(name = "csrf", type = SecuritySchemeType.APIKEY, in = SecuritySchemeIn.HEADER,
        paramName = AuthCookies.CSRF_HEADER, description = "Echo the CSRF cookie issued by GET /auth/csrf.")
class AuthOpenApi {
    @Bean
    OpenApiCustomizer avatarWriteSecurity() {
        return api -> {
            var avatar = api.getPaths().get("/account/avatar");
            if (avatar != null) {
                var ownWrite = List.of(new SecurityRequirement().addList("session").addList("csrf"));
                avatar.getPut().setSecurity(ownWrite);
                avatar.getDelete().setSecurity(ownWrite);
            }
        };
    }
}
