package ru.astrosoup.mineberries.messaging.courier.tasks;

import java.util.UUID;

import lombok.Getter;
import ru.astrosoup.mineberries.messaging.common.AbstractTask;
import ru.astrosoup.mineberries.messaging.common.annotations.Property;
import ru.astrosoup.mineberries.messaging.common.annotations.Task;
import ru.astrosoup.mineberries.messaging.common.domain.DomainPreconditions;
import ru.astrosoup.mineberries.messaging.courier.model.CourierSignal.Action;
import ru.astrosoup.mineberries.messaging.courier.model.CourierSignal.Credential;
import ru.astrosoup.mineberries.messaging.courier.results.CourierRegistrationResult;

/** Sends a protected registration or requests a cooperative drain of a configured courier. */
@Task("courier.manage_registration")
@Getter
public class ManageCourier extends AbstractTask<CourierRegistrationResult> {
    @Property private final String nickname;
    @Property private final Action action;
    @Property private final Credential credential;

    public ManageCourier(UUID id, String nickname, Action action, Credential credential) {
        super(id);
        this.nickname = DomainPreconditions.nickname(nickname, "nickname");
        this.action = DomainPreconditions.nonNull(action, "action");
        if ((action == Action.REGISTER) != (credential != null)) throw new IllegalArgumentException("Invalid courier command");
        this.credential = credential;
    }
}
