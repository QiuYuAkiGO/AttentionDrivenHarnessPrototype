package dev.attention;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.HexFormat;

final class Json {
  static final ObjectMapper M =
      new ObjectMapper()
          .registerModule(new JavaTimeModule())
          .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
          .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  static ObjectNode obj(Object... pairs) {
    ObjectNode result = M.createObjectNode();
    for (int i = 0; i < pairs.length; i += 2)
      result.set((String) pairs[i], M.valueToTree(pairs[i + 1]));
    return result;
  }

  static JsonNode parse(String text) {
    try {
      return M.readTree(text);
    } catch (IOException e) {
      throw new IllegalArgumentException("无效 JSON", e);
    }
  }

  static String str(Object value) {
    try {
      return M.writeValueAsString(value);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  static <T> T as(JsonNode node, Class<T> type) {
    return M.convertValue(node, type);
  }

  static void write(Path file, Object value) throws IOException {
    Files.createDirectories(file.toAbsolutePath().getParent());
    M.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), value);
  }

  static String hash(byte[] data) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }

  private Json() {}
}
