package io.agentic.sdlc.shortener.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class AnalyticsRecorderTest {

  @Test
  void dropsBotsDuplicateEventIdsAndEventsOverQueueCapacity() throws Exception {
    LinkStorage storage = mock(LinkStorage.class);
    CountDownLatch workerBlocked = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    when(storage.incrementVisit(anyString())).thenAnswer(inv -> {
      workerBlocked.countDown();
      release.await(5, TimeUnit.SECONDS);
      return 1;
    });
    AnalyticsRecorder recorder = new AnalyticsRecorder(storage, 1, 100);
    try {
      // Bot user agent is dropped before the queue.
      assertFalse(recorder.record("abc", "Googlebot/2.1", "evt-bot"));
      assertEquals(1, recorder.botDropped());

      // First real event is taken by the blocked worker.
      assertTrue(recorder.record("abc", "Mozilla/5.0", "evt-1"));
      assertTrue(workerBlocked.await(5, TimeUnit.SECONDS));
      // Duplicate event id is dropped idempotently.
      assertFalse(recorder.record("abc", "Mozilla/5.0", "evt-1"));
      assertEquals(1, recorder.duplicateDropped());
      // Queue capacity 1: second real event fills it, third is dropped.
      assertTrue(recorder.record("abc", "Mozilla/5.0", "evt-2"));
      assertFalse(recorder.record("abc", "Mozilla/5.0", "evt-3"));
      assertEquals(1, recorder.backpressureDropped());

      release.countDown();
      assertTrue(recorder.flush(3000));
      assertEquals(2, recorder.recorded());
    } finally {
      release.countDown();
      recorder.shutdown();
    }
  }
}
