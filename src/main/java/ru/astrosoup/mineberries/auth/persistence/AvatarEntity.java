package ru.astrosoup.mineberries.auth.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import ru.astrosoup.mineberries.auth.model.Avatar;

/** Database mapping for the picture stored under a single account ID. */
@Entity(name = "AuthAvatar")
@Table(name = "account_avatar")
class AvatarEntity {
    @Id @Column(name = "user_id")
    Long userId;
    String contentType;
    byte[] content;

    protected AvatarEntity() {}

    AvatarEntity(long userId, Avatar avatar) {
        this.userId = userId;
        replace(avatar);
    }

    void replace(Avatar avatar) {
        contentType = avatar.contentType();
        content = avatar.content();
    }
}
