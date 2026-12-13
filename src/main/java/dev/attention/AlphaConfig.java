package dev.attention;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;

/** Alpha 启动配置，保存已校验的本地目录、Memory 连接信息和入站会话范围。 */
record AlphaConfig(
    Path directory, URI memory, String character, String source, String token,
    String account, Set<String> groups, Set<String> peers, String grantToken,
    String provider, Path modelConfig, int maxScoreAttempts, String recallProfile, int scoreProtocolVersion, boolean tools) {
  static final Pattern ACCOUNT = Pattern.compile("[1-9][0-9]{4,15}");
  static final Pattern GROUP = Pattern.compile("[1-9][0-9]{0,19}");
  private static final Pattern ORIGIN = Pattern.compile("http://127\\.0\\.0\\.1:[0-9]{1,5}");
  private static final Set<String> KEYS = Set.of("dataDirectory", "memoryBaseUrl",
      "characterId", "sourceInstance", "accessTokenEnv", "accountId",
      "allowedGroupIds", "allowedPrivatePeerIds", "adapter", "grantAccessTokenEnv",
      "provider", "modelConfig", "maxScoreAttempts", "recallProfile", "scoreProtocolVersion", "interactionProtocol");

  /**
   * 读取 UTF-8 properties，校验 Alpha 启动参数并从环境解析 Memory 凭据。
   * @param args 包括子命令在内的完整命令行参数
   * @return 可用于启动会话服务的已校验配置
   */
  static AlphaConfig load(String[] args) {
    if (args.length != 3 || !args[1].equals("--config")) throw invalid("arguments");
    Path path;
    var props = new Properties() {
      /** 在属性写入时拒绝未知键和重复声明，防止配置被无声覆盖。 */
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
    String token = token(props, "accessTokenEnv");
    String grantToken = props.containsKey("grantAccessTokenEnv")
        ? token(props, "grantAccessTokenEnv") : null;
    if (token.equals(grantToken)) throw invalid("grantAccessTokenEnv");
    String provider = props.getProperty("provider", "mock");
    if (!Set.of("mock", "cloud").contains(provider)) throw invalid("provider");
    Path modelConfig = null;
    if (props.containsKey("modelConfig")) {
      try {
        modelConfig = path.getParent().resolve(required(props, "modelConfig")).normalize();
      } catch (java.nio.file.InvalidPathException e) {
        throw invalid("modelConfig");
      }
    }
    String account = required(props, "accountId");
    if (!ACCOUNT.matcher(account).matches()) throw invalid("accountId");
    if (!props.getProperty("adapter", "mock").equals("mock")) throw invalid("adapter");
    String recallProfile = props.getProperty("recallProfile", "QUICK");
    if (!Set.of("QUICK", "THINKING").contains(recallProfile)) throw invalid("recallProfile");
    boolean tools = props.containsKey("interactionProtocol");
    if (tools) {
      if (!"alpha-tools/1".equals(props.getProperty("interactionProtocol"))) throw invalid("interactionProtocol");
      for (String old : Set.of("scoreProtocolVersion","maxScoreAttempts"))
        if (props.containsKey(old)) throw invalid(old);
      if (!provider.equals("cloud")) throw invalid("provider");
    }
    String scoreProtocol = props.getProperty("scoreProtocolVersion", "2");
    if (!Set.of("2", "3").contains(scoreProtocol)) throw invalid("scoreProtocolVersion");
    return new AlphaConfig(directory, memory, character, source, token, account,
        allowlist(props, "allowedGroupIds", GROUP), allowlist(props, "allowedPrivatePeerIds", ACCOUNT),
        grantToken, provider, modelConfig, scoreAttempts(props), recallProfile, Integer.parseInt(scoreProtocol), tools);
  }

  /**
   * 校验包含首次调用在内的评分总次数。
   * @param props Alpha 启动配置
   * @return 正整数次数上限
   */
  private static int scoreAttempts(Properties props) {
    String value = props.getProperty("maxScoreAttempts", "3");
    if (!value.matches("[0-9]+")) throw invalid("maxScoreAttempts");
    try {
      int attempts = Integer.parseInt(value);
      if (attempts > 0) return attempts;
    } catch (NumberFormatException e) {
      throw invalid("maxScoreAttempts");
    }
    throw invalid("maxScoreAttempts");
  }

  /** 读取指定环境变量中的 HTTP 凭据，不在错误中附带凭据值。 */
  private static String token(Properties props, String key) {
    String env = required(props, key);
    if (env.indexOf('=') >= 0 || env.indexOf(0) >= 0) throw invalid(key);
    String value = System.getenv(env);
    if (value == null || !value.matches("[\\x21-\\x7e]+")) throw invalid(key);
    return value;
  }

  /** 校验目标标识属于绑定账号和当前白名单。 */
  boolean allowsConversation(String conversation) {
    return groups.stream().anyMatch(id -> conversation.equals("group:onebot:" + account + ":" + id))
        || peers.stream().anyMatch(id -> conversation.equals("c2c:onebot:" + account + ":" + id));
  }

  /** 判断指定会话是否在本进程配置的群聊或私聊白名单中。 */
  boolean allows(String chatType, String chatId) {
    return (chatType.equals("group") ? groups : peers).contains(chatId);
  }

  /** 按 Unicode 码点检查字符串长度并拒绝空白正文或未配对的代理码点。 */
  static boolean validText(String text, int max) {
    return !text.isBlank() && text.codePointCount(0, text.length()) <= max
        && text.codePoints().noneMatch(cp -> cp >= 0xd800 && cp <= 0xdfff);
  }

  /** 读取非空白的必填配置项，缺失时报告对应字段。 */
  private static String required(Properties props, String key) {
    String value = props.getProperty(key);
    if (value == null || value.isBlank()) throw invalid(key);
    return value;
  }

  /** 解析指定身份类型的逗号分隔白名单，保留空值关闭整类会话的语义。 */
  private static Set<String> allowlist(Properties props, String key, Pattern pattern) {
    String value = props.getProperty(key);
    if (value == null) throw invalid(key);
    if (value.isEmpty()) return Set.of();
    var ids = Arrays.asList(value.split(",", -1));
    if (ids.stream().anyMatch(id -> !pattern.matcher(id).matches())) throw invalid(key);
    return Set.copyOf(ids);
  }

  /** 构造仅携带失败字段的配置错误，避免输出属性值。 */
  private static AlphaSession.Fatal invalid(String field) {
    return new AlphaSession.Fatal("INVALID_CONFIG", field);
  }
}
