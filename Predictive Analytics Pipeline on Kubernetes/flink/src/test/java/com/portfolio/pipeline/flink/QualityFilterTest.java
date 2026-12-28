package com.portfolio.pipeline.flink;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.flink.api.common.ExecutionConfig;
import org.apache.flink.api.common.TaskInfo;
import org.apache.flink.api.common.functions.util.RuntimeUDFContext;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.metrics.groups.UnregisteredMetricsGroup;
import org.apache.flink.streaming.api.TimerService;
import org.apache.flink.util.Collector;
import org.apache.flink.util.OutputTag;
import org.junit.jupiter.api.Test;

class QualityFilterTest {
  @Test
  void quarantinesFutureRecordsAndPreservesAcceptedEventTimes() {
    Instant now = Instant.parse("2026-01-01T00:00:00Z");
    long boundary = now.plusSeconds(5).toEpochMilli();
    long historical = now.minus(Duration.ofDays(30)).toEpochMilli();
    String future = payload("sensor.first", boundary + 1);
    QualityFilter filter = new QualityFilter(Duration.ofSeconds(5), Clock.fixed(now, ZoneOffset.UTC));
    filter.setRuntimeContext(new RuntimeUDFContext(
        new TaskInfo("quality-test", 1, 0, 1, 0), getClass().getClassLoader(),
        new ExecutionConfig(), Map.of(), Map.of(), UnregisteredMetricsGroup.createOperatorMetricGroup()));
    filter.open(new Configuration());

    List<String> rejected = new ArrayList<>();
    List<Long> accepted = new ArrayList<>();
    QualityFilter.Context context = filter.new Context() {
      @Override public Long timestamp() { throw new AssertionError("Kafka timestamp is untrusted"); }
      @Override public TimerService timerService() { throw new UnsupportedOperationException(); }
      @Override public <T> void output(OutputTag<T> tag, T value) {
        assertEquals(QualityFilter.REJECTED, tag);
        rejected.add((String) value);
      }
    };
    Collector<Event> downstream = new Collector<Event>() {
      @Override public void collect(Event event) { accepted.add(event.timestamp); }
      @Override public void close() {}
    };

    filter.processElement(future, context, downstream);
    filter.processElement(payload("sensor.second", boundary), context, downstream);
    filter.processElement(payload("sensor.second", historical), context, downstream);

    assertEquals(List.of(future), rejected);
    assertEquals(List.of(boundary, historical), accepted);
  }

  private static String payload(String type, long timestamp) {
    return String.format("{\"eventType\":\"%s\",\"value\":1,\"timestamp\":%d}", type, timestamp);
  }
}
