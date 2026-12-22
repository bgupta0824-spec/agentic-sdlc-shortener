package io.agentic.sdlc.shortener.service;

import jakarta.annotation.PreDestroy;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Keeps click recording off the 302 redirect hot path. Events go into a
 * bounded queue and one background worker updates visit counts. Non-human
 * probes are dropped, duplicate event ids are ignored, and when the queue is
 * full new events are dropped instead of blocking redirects (backpressure).
 */
@Component
public class AnalyticsRecorder {

  private static final Logger log = LoggerFactory.getLogger(AnalyticsRecorder.class);
  private static final Pattern BOT_USER_AGENT = Pattern.compile(
      "(?i)(bot|crawler|spider|slurp|curl|wget|python|headless|facebookexternalhit|preview)");

  private record VisitEvent(String code, String eventId) {
  }

  private final LinkStorage storage;
  private final LinkedBlockingQueue<VisitEvent> queue;
  private final int dedupCapacity;
  private final Map<String, Boolean> seenEventIds;
  private final AtomicLong pending = new AtomicLong();
  private final AtomicLong recorded = new AtomicLong();
  private final AtomicLong botDropped = new AtomicLong();
  private final AtomicLong duplicateDropped = new AtomicLong();
  private final AtomicLong backpressureDropped = new AtomicLong();
  private final Thread worker;
  private volatile boolean running = true;

  public AnalyticsRecorder(LinkStorage storage,
      @Value("${shortener.analytics.queue-capacity:1024}") int queueCapacity,
      @Value("${shortener.analytics.dedup-capacity:10000}") int dedupCapacity) {
    this.storage = storage;
    this.queue = new LinkedBlockingQueue<>(Math.max(1, queueCapacity));
    this.dedupCapacity = Math.max(1, dedupCapacity);
    this.seenEventIds = new LinkedHashMap<>(16, 0.75f, true) {
      @Override
      protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
        return size() > AnalyticsRecorder.this.dedupCapacity;
      }
    };
    this.worker = new Thread(this::drainLoop, "analytics-recorder");
    this.worker.setDaemon(true);
    this.worker.start();
  }

  /**
   * Queues one click event. Returns false when the event was dropped (bot,
   * duplicate event id, or full queue).
   */
  public boolean record(String code, String userAgent, String eventId) {
    if (userAgent != null && BOT_USER_AGENT.matcher(userAgent).find()) {
      botDropped.incrementAndGet();
      return false;
    }
    if (eventId != null && !eventId.isBlank()) {
      synchronized (seenEventIds) {
        if (seenEventIds.containsKey(eventId)) {
          duplicateDropped.incrementAndGet();
          return false;
        }
        seenEventIds.put(eventId, Boolean.TRUE);
      }
    }
    pending.incrementAndGet();
    if (!queue.offer(new VisitEvent(code, eventId))) {
      pending.decrementAndGet();
      backpressureDropped.incrementAndGet();
      log.warn("event=analytics_dropped_backpressure code={}", code);
      return false;
    }
    return true;
  }

  private void drainLoop() {
    while (running || !queue.isEmpty()) {
      VisitEvent event;
      try {
        event = queue.poll(50, TimeUnit.MILLISECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
      if (event == null) {
        continue;
      }
      try {
        storage.incrementVisit(event.code());
        recorded.incrementAndGet();
      } catch (RuntimeException e) {
        log.warn("event=visit_increment_failed code={} reason={}", event.code(), e.getMessage());
      } finally {
        pending.decrementAndGet();
      }
    }
  }

  /** Waits up to timeoutMs for queued events to be applied. Used by tests. */
  public boolean flush(long timeoutMs) {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    while (pending.get() > 0) {
      if (System.nanoTime() >= deadline) {
        return false;
      }
      try {
        Thread.sleep(5);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
    return true;
  }

  @PreDestroy
  public void shutdown() {
    running = false;
    try {
      worker.join(2000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  public long recorded() {
    return recorded.get();
  }

  public long botDropped() {
    return botDropped.get();
  }

  public long duplicateDropped() {
    return duplicateDropped.get();
  }

  public long backpressureDropped() {
    return backpressureDropped.get();
  }
}
