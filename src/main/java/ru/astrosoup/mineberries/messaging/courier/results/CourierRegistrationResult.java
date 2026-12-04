package ru.astrosoup.mineberries.messaging.courier.results;

import ru.astrosoup.mineberries.messaging.common.annotations.Property;
import ru.astrosoup.mineberries.messaging.common.annotations.Result;
import ru.astrosoup.mineberries.messaging.common.domain.DomainPreconditions;
import ru.astrosoup.mineberries.messaging.courier.model.CourierSignal.Action;

/** Acknowledgement of an applied configuration operation, without credentials or readiness claims. */
@Result("courier.manage_registration.result")
public record CourierRegistrationResult(@Property String nickname, @Property Action action) {
    public CourierRegistrationResult {
        DomainPreconditions.nickname(nickname, "nickname");
        DomainPreconditions.nonNull(action, "action");
    }
}
