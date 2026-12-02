package ru.astrosoup.mineberries.auth.persistence;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Repository;
import ru.astrosoup.mineberries.auth.model.Avatar;

/** Reads and writes normalized account pictures. Callers hold the account lock for mutations. */
@Repository
public class AvatarRepository {
    @PersistenceContext
    private EntityManager entities;

    public Avatar find(long userId) {
        var entity = entities.find(AvatarEntity.class, userId);
        return entity == null ? null : new Avatar(entity.contentType, entity.content);
    }

    public void put(long userId, Avatar avatar) {
        // The caller holds the account's write lock for all avatar mutations.
        var entity = entities.find(AvatarEntity.class, userId);
        if (entity == null) {
            entities.persist(new AvatarEntity(userId, avatar));
        } else {
            entity.replace(avatar);
        }
    }

    public void delete(long userId) {
        var entity = entities.find(AvatarEntity.class, userId);
        if (entity != null) entities.remove(entity);
    }
}
