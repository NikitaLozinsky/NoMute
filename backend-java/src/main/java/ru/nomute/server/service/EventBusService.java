package ru.nomute.server.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Per-account in-memory SSE event bus matching the Python Hub EventBus semantics
 * (bounded 500-event subscriber queues and 20s ping keepalive heartbeats).
 */
@Service
public class EventBusService {

    public static final int QUEUE_CAPACITY = 500;
    public static final long DEFAULT_HEARTBEAT_MILLIS = 20_000L;

    private record EventFrame(String event, String jsonData) {}

    private final class Subscriber {
        private final long userId;
        private final SseEmitter emitter = new SseEmitter(0L);
        private final ArrayBlockingQueue<EventFrame> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
        private final AtomicBoolean active = new AtomicBoolean(true);
        private volatile Thread worker;

        private Subscriber(long userId) {
            this.userId = userId;
            emitter.onCompletion(this::close);
            emitter.onTimeout(this::close);
            emitter.onError(ex -> close());
        }

        private void start() {
            worker = Thread.ofVirtual()
                    .name("nomute-sse-" + userId)
                    .start(this::runLoop);
        }

        private void runLoop() {
            try {
                sendFrame("ping", "{}");
                while (active.get()) {
                    long timeoutMs = Math.max(10L, heartbeatMillis);
                    EventFrame next = queue.poll(timeoutMs, TimeUnit.MILLISECONDS);
                    if (!active.get()) break;
                    if (next == null) {
                        sendFrame("ping", "{}");
                    } else {
                        sendFrame(next.event(), next.jsonData());
                    }
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } catch (IOException | IllegalStateException ex) {
                // Client disconnected or emitter already completed.
            } finally {
                close();
            }
        }

        private void sendFrame(String event, String jsonData) throws IOException {
            if (!active.get()) return;
            emitter.send(SseEmitter.event().name(event).data(jsonData, MediaType.TEXT_PLAIN));
        }

        private void offer(EventFrame frame) {
            if (active.get()) {
                queue.offer(frame);
            }
        }

        private void close() {
            if (!active.compareAndSet(true, false)) return;
            unregister(userId, this);
            Thread t = worker;
            if (t != null && t != Thread.currentThread()) {
                t.interrupt();
            }
            try {
                emitter.complete();
            } catch (IllegalStateException ignored) {
                // Emitter already completed.
            }
        }
    }

    private final ObjectMapper mapper;
    private final ConcurrentHashMap<Long, CopyOnWriteArrayList<Subscriber>> subscribers = new ConcurrentHashMap<>();
    private volatile long heartbeatMillis = DEFAULT_HEARTBEAT_MILLIS;

    public EventBusService(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /** Package-private test hook for speeding up heartbeat verification. */
    void setHeartbeatMillisForTests(long heartbeatMillis) {
        this.heartbeatMillis = heartbeatMillis;
    }

    public SseEmitter subscribe(long userId) {
        Subscriber sub = new Subscriber(userId);
        subscribers.computeIfAbsent(userId, k -> new CopyOnWriteArrayList<>()).add(sub);
        sub.start();
        return sub.emitter;
    }

    public void publish(long userId, String event, Object data) {
        if (userId <= 0 || event == null || event.isBlank()) return;
        CopyOnWriteArrayList<Subscriber> list = subscribers.get(userId);
        if (list == null || list.isEmpty()) return;
        String json;
        try {
            json = mapper.writeValueAsString(data == null ? Map.of() : data);
        } catch (JsonProcessingException ex) {
            throw new UncheckedIOException("Failed to serialize event payload for " + event, ex);
        }
        EventFrame frame = new EventFrame(event, json);
        for (Subscriber sub : list) {
            sub.offer(frame);
        }
    }

    public int subscriberCount(long userId) {
        CopyOnWriteArrayList<Subscriber> list = subscribers.get(userId);
        return list == null ? 0 : list.size();
    }

    private void unregister(long userId, Subscriber sub) {
        subscribers.computeIfPresent(userId, (id, list) -> {
            list.remove(sub);
            return list.isEmpty() ? null : list;
        });
    }

    @PreDestroy
    public void shutdown() {
        for (CopyOnWriteArrayList<Subscriber> list : subscribers.values()) {
            for (Subscriber sub : list) {
                sub.close();
            }
        }
        subscribers.clear();
    }
}
