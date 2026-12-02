package dev.attention;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.function.Consumer;

interface ModelDriver extends AutoCloseable {
  interface Call {
    void cancel();
  }

  record Reply(
      String text,
      com.fasterxml.jackson.databind.JsonNode usage,
      String reportedModel,
      String fingerprint) {
    Reply(String text, com.fasterxml.jackson.databind.JsonNode usage) {
      this(text, usage, null, null);
    }
  }

  Call request(
      boolean stream,
      ObjectNode body,
      Consumer<String> chunk,
      Consumer<Reply> done,
      Consumer<String> failed);

  default void advance(long elapsed) {}

  default void setTime(long elapsed) {}

  default Call call(
      boolean stream,
      ObjectNode body,
      Consumer<String> chunk,
      Consumer<Reply> done,
      Consumer<String> failed,
      Consumer<String> retrying) {
    return request(stream, body, chunk, done, failed);
  }

  default void close() {}
}
