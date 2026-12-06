package dev.attention;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;

record AlphaConfig(
    Path directory, URI memory, String character, String source, String token,
    String account, Set<String> groups, Set<String> peers) {
  static final Pattern ACCOUNT = Pattern.compile("[1-9][0-9]{4,15}");
  static final Pattern GROUP = Pattern.compile("[1-9][0-9]{0,19}");
  private static final Pattern ORIGIN = Pattern.compile("http://127\\.0\\.0\\.1:[0-9]{1,5}");
  private static final Set<String> KEYS = Set.of("dataDirectory", "memoryBaseUrl",
      "characterId", "sourceInstance", "accessTokenEnv", "accountId",
      "allowedGroupIds", "allowedPrivatePeerIds", "adapter");

  static AlphaConfig load(String[] args) {
    if (args.length != 3 || !args[1].equals("--config")) throw invalid("arguments");
    Path path;
    var props = new Properties() {
      @Override public synchronized Object put(Object key, Object value) {
        if (!KEYS.contains(key)) throw invalid("config");
        if (containsKey(key)) throw invalid((String) key);
        return super.put(key, value);
      }
    };
    try {
      path = Path.of(args[2]).toAbsolutePath();
      try (var reader = Files.newBufferedReader(path)) {
        props.load(reader);
      }
    } catch (IOException | IllegalArgumentException e) {
      throw invalid("config");
    }
    Path directory;
    try {
      directory = path.getParent().resolve(required(props, "dataDirectory")).normalize();
    } catch (java.nio.file.InvalidPathException e) {
      throw invalid("dataDirectory");
    }
    String base = required(props, "memoryBaseUrl");
    if (!ORIGIN.matcher(base).matches()) throw invalid("memoryBaseUrl");
    URI memory = URI.create(base);
    if (memory.getPort() < 1 || memory.getPort() > 65535) throw invalid("memoryBaseUrl");
    String character = required(props, "characterId");
    if (!character.matches("[A-Za-z0-9_-]{1,128}")) throw invalid("characterId");
    String source = required(props, "sourceInstance");
    if (!validText(source, 128)) throw invalid("sourceInstance");
    String env = required(props, "accessTokenEnv");
    if (env.indexOf('=') >= 0 || env.indexOf(0) >= 0) throw invalid("accessTokenEnv");
    String token = System.getenv(env);
    if (token == null || !token.matches("[\\x21-\\x7e]+")) throw invalid("accessTokenEnv");
    String account = required(props, "accountId");
    if (!ACCOUNT.matcher(account).matches()) throw invalid("accountId");
    if (!props.getProperty("adapter", "mock").equals("mock")) throw invalid("adapter");
    return new AlphaConfig(directory, memory, character, source, token, account,
        allowlist(props, "allowedGroupIds", GROUP), allowlist(props, "allowedPrivatePeerIds", ACCOUNT));
  }

  boolean allows(String chatType, String chatId) {
    return (chatType.equals("group") ? groups : peers).contains(chatId);
  }

  static boolean validText(String text, int max) {
    return !text.isBlank() && text.codePointCount(0, text.length()) <= max
        && text.codePoints().noneMatch(cp -> cp >= 0xd800 && cp <= 0xdfff);
  }

  private static String required(Properties props, String key) {
    String value = props.getProperty(key);
    if (value == null || value.isBlank()) throw invalid(key);
    return value;
  }

  private static Set<String> allowlist(Properties props, String key, Pattern pattern) {
    String value = props.getProperty(key);
    if (value == null) throw invalid(key);
    if (value.isEmpty()) return Set.of();
    var ids = Arrays.asList(value.split(",", -1));
    if (ids.stream().anyMatch(id -> !pattern.matcher(id).matches())) throw invalid(key);
    return Set.copyOf(ids);
  }

  private static AlphaSession.Fatal invalid(String field) {
    return new AlphaSession.Fatal("INVALID_CONFIG", field);
  }
}
