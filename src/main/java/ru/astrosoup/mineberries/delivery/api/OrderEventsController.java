package ru.astrosoup.mineberries.delivery.api;

import java.io.IOException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.auth.security.AuthCookies;
import ru.astrosoup.mineberries.auth.service.Sessions;
import ru.astrosoup.mineberries.delivery.service.OrderReads;
import ru.astrosoup.mineberries.support.web.ApiProblem;

/** Streams the committed status history; clients may resume without missing transitions. */
@RestController
class OrderEventsController {
    private final OrderReads reads;
    private final Sessions sessions;
    private final Semaphore slots;

    OrderEventsController(OrderReads reads, Sessions sessions, @Value("${mineberries.delivery.sse-slots:256}") int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("Invalid order stream capacity");
        this.reads = reads;
        this.sessions = sessions;
        this.slots = new Semaphore(capacity);
    }

    @GetMapping(value = "/orders/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter stream(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id,
                      @RequestHeader(value = "Last-Event-ID", required = false) Long after,
                      HttpServletRequest request, HttpServletResponse response) {
        reads.history(caller, OrderReads.Audience.PARTICIPANT, id, after, 1);
        if (!slots.tryAcquire()) throw new ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "stream_capacity");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
        var token = AuthCookies.cookie(request, AuthCookies.SESSION_COOKIE);
        var emitter = new SseEmitter(5 * 60_000L);
        var open = new AtomicBoolean(true);
        Runnable cancel = () -> open.set(false);
        emitter.onCompletion(cancel);
        emitter.onTimeout(cancel);
        emitter.onError(ignored -> cancel.run());
        Thread.ofVirtual().start(() -> {
            Long cursor = after;
            int idle = 0;
            try {
                emitter.send(SseEmitter.event().comment("connected").reconnectTime(1000));
                while (open.get()) {
                    var principal = sessions.authenticate(token);
                    if (principal == null) break;
                    var page = reads.history(principal, OrderReads.Audience.PARTICIPANT, id, cursor, 100);
                    for (var entry : page.items()) {
                        emitter.send(SseEmitter.event().name("status").id(Long.toString(entry.historyId())).data(entry));
                        cursor = entry.historyId();
                    }
                    if (!page.items().isEmpty()) idle = 0;
                    else if (++idle == 15) { emitter.send(SseEmitter.event().comment("heartbeat")); idle = 0; }
                    if (page.nextCursor() == null) Thread.sleep(1000);
                }
            } catch (IOException | RuntimeException closed) {
                // Client disconnected, lost access, or could not be served. Never log stream contents.
            } catch (InterruptedException stopping) {
                Thread.currentThread().interrupt();
            } finally {
                slots.release();
                emitter.complete();
            }
        });
        return emitter;
    }
}
