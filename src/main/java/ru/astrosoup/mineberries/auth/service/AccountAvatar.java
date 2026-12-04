package ru.astrosoup.mineberries.auth.service;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.astrosoup.mineberries.auth.model.Avatar;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.auth.persistence.AvatarRepository;
import ru.astrosoup.mineberries.users.persistence.UserStore;

/** Authorizes picture-only changes without OTP and validates and re-encodes uploaded images. */
@Service
public class AccountAvatar {
    public static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int MAX_DIMENSION = 1024;
    private final AvatarRepository avatars;
    private final Sessions sessions;
    private final UserStore users;

    AccountAvatar(AvatarRepository avatars, Sessions sessions, UserStore users) {
        this.avatars = avatars;
        this.sessions = sessions;
        this.users = users;
    }

    @Transactional(readOnly = true)
    public Avatar get(SessionIdentity session) {
        var account = sessions.requireAccount(session, "profile.view_own", false);
        var avatar = avatars.find(account.id());
        if (avatar == null) throw AuthProblem.notFound();
        return avatar;
    }

    @Transactional
    public void put(SessionIdentity session, String mediaType, byte[] input) {
        var account = sessions.requireAccount(session, "profile.edit_own", true);
        avatars.put(account.id(), normalize(mediaType, input));
        users.notify(account.id(), "SYSTEM", "You updated your picture");
    }

    @Transactional
    public void delete(SessionIdentity session) {
        var account = sessions.requireAccount(session, "profile.edit_own", true);
        avatars.delete(account.id());
        users.notify(account.id(), "SYSTEM", "You removed your picture");
    }

    /** Validates and strips metadata using the same policy for self-service and admin uploads. */
    public static Avatar normalize(String mediaType, byte[] input) {
        if (input.length > MAX_BYTES) throw new AuthProblem(HttpStatus.CONTENT_TOO_LARGE, "avatar_too_large");
        if (!"image/png".equals(mediaType) && !"image/jpeg".equals(mediaType)) throw invalidAvatar();
        String format = "image/png".equals(mediaType) ? "png" : "jpeg";
        try (var inputStream = new MemoryCacheImageInputStream(new ByteArrayInputStream(input))) {
            var readers = ImageIO.getImageReaders(inputStream);
            if (!readers.hasNext()) throw invalidAvatar();
            var reader = readers.next();
            try {
                if (!format.equalsIgnoreCase(reader.getFormatName())) throw invalidAvatar();
                reader.setInput(inputStream, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || width > MAX_DIMENSION || height > MAX_DIMENSION) {
                    throw invalidAvatar();
                }
                var output = new ByteArrayOutputStream(input.length);
                // Store only re-encoded image data, not user-supplied metadata or trailing bytes.
                try (var outputStream = new MemoryCacheImageOutputStream(output)) {
                    if (!ImageIO.write(reader.read(0), format, outputStream)) throw invalidAvatar();
                }
                if (output.size() > MAX_BYTES) {
                    throw new AuthProblem(HttpStatus.CONTENT_TOO_LARGE, "avatar_too_large");
                }
                return new Avatar(mediaType, output.toByteArray());
            } finally {
                reader.dispose();
            }
        } catch (IOException | IllegalArgumentException e) {
            throw invalidAvatar();
        }
    }

    private static AuthProblem invalidAvatar() {
        return new AuthProblem(HttpStatus.BAD_REQUEST, "invalid_avatar");
    }
}
