import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;

/**
 * 最小可用的 safety_identifier 注入代理（单文件 Java，JDK 11+，零依赖）
 *
 * 用途：TRAE 的自定义模型面板无法注入自定义请求体字段，而商业版 API 密钥
 * 要求请求体带稳定的非 PII safety_identifier。本机起一层转发，自动补齐该字段。
 *
 * 启动（单文件源码模式，无需先编译）：
 *   java Proxy.java                       # 自动读取同目录 safety-proxy.conf
 *   java Proxy.java --config=my.conf      # 指定配置文件
 *   java Proxy.java --port=8788           # 命令行可覆盖配置
 *
 * TRAE 侧配置（设置 > 模型 > 添加模型 > 自定义模型）：
 *   API 格式    按上游选择（OpenAI 兼容网关选 Chat Completions，Claude 选 Anthropic Messages）
 *   完整 URL    打开
 *   请求地址    http://127.0.0.1:8787/<与上游一致的路径>
 *   模型 ID     与上游一致
 *   API 密钥    填真实密钥，代理原样透传（代理不保存密钥）
 *
 * 配置优先级：命令行 --key=value > 配置文件 > 环境变量 > 默认值
 *
 * 配置文件为 key=value 格式，# 或 ; 开头为注释。可用键：
 *   upstream / end-user-id / safety-id / host / port
 *   connect-timeout-ms / log-file
 *
 * 本地私有覆盖：主配置同目录若存在 safety-proxy.local.conf（已 .gitignore），
 * 其中的键会覆盖主配置同名键，用于保存真实上游、私有标识等不应入库的值。
 *
 * 命令行参数与配置键同名（--upstream=...），另有两个仅命令行可用：
 *   --config            指定配置文件路径；不指定时依次查找当前目录与程序目录下的 safety-proxy.conf
 *   --log-file          日志写入文件（后台常驻时使用），默认输出到控制台
 *
 * 对应环境变量：UPSTREAM_URL / END_USER_ID / SAFETY_ID / HOST / PORT / CONNECT_TIMEOUT_MS / LOG_FILE / CONFIG_FILE
 */
public class Proxy {

    private static String UPSTREAM;
    private static String HOST;
    private static int PORT;
    private static long CONNECT_TIMEOUT_MS;

    /** 稳定派生：同一终端用户永远得到同一个值，不随会话轮换 */
    private static String SAFETY_ID;

    /** 指定后日志写文件（便于后台常驻时排错），否则写控制台 */
    private static java.io.PrintWriter LOG_FILE;

    /** 实际加载的配置文件路径，未加载时为 null */
    private static String CONFIG_FILE;

    /** 实际加载的本地覆盖配置路径（safety-proxy.local.conf），未加载时为 null */
    private static String CONFIG_LOCAL_FILE;

    /** 逐跳头与由本地连接重新计算的头，不透传 */
    private static final Set<String> SKIP_HEADERS = Set.of(
            "host", "content-length", "connection", "keep-alive",
            "proxy-authenticate", "proxy-authorization", "te", "trailer",
            "transfer-encoding", "upgrade", "expect",
            // 让上游返回未压缩内容，SSE 才能逐块即时下发
            "accept-encoding");

    private static final Set<String> BODYLESS_METHODS = Set.of("GET", "HEAD", "OPTIONS", "DELETE");

    private static HttpClient CLIENT;

    public static void main(String[] args) throws IOException {
        init(args);

        HttpServer server = HttpServer.create(new InetSocketAddress(HOST, PORT), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", Proxy::handle);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log("shutting down");
            server.stop(0);
        }));

        log("listening  http://" + HOST + ":" + PORT);
        log("upstream   " + UPSTREAM);
        log("safety_id  " + SAFETY_ID);
        log("config     " + (CONFIG_FILE == null ? "(none)" : CONFIG_FILE));
        log("config_loc " + (CONFIG_LOCAL_FILE == null ? "(none)" : CONFIG_LOCAL_FILE));
        log("TRAE: Settings > Models > Add model > Custom, turn full URL on, use http://" + HOST + ":" + PORT
                + "/<same path as upstream>");
        server.start();
    }

    /** 读取配置：命令行 --key=value 优先，其次环境变量，最后默认值 */
    private static void init(String[] args) throws IOException {
        Map<String, String> cli = parseArgs(args);
        // 配置文件路径本身只能来自命令行或环境变量，不能来自配置文件
        Map<String, String> file = loadConfig(cfg(cli, new java.util.HashMap<>(), "config", "CONFIG_FILE", null));

        // 优先级：命令行 > 配置文件 > 环境变量 > 默认值
        UPSTREAM = cfg(cli, file, "upstream", "UPSTREAM_URL", "https://api.anthropic.com/v1/messages");
        HOST = cfg(cli, file, "host", "HOST", "127.0.0.1");
        PORT = Integer.parseInt(cfg(cli, file, "port", "PORT", "8787"));
        CONNECT_TIMEOUT_MS = Long.parseLong(
                cfg(cli, file, "connect-timeout-ms", "CONNECT_TIMEOUT_MS", "30000"));

        String explicitId = cfg(cli, file, "safety-id", "SAFETY_ID", null);
        SAFETY_ID = explicitId != null
                ? explicitId.substring(0, Math.min(128, explicitId.length()))
                : sha256(cfg(cli, file, "end-user-id", "END_USER_ID", "trae-local"));

        String logPath = cfg(cli, file, "log-file", "LOG_FILE", null);
        if (logPath != null) {
            LOG_FILE = new java.io.PrintWriter(new java.io.FileWriter(logPath, true), true);
        }

        CLIENT = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(CONNECT_TIMEOUT_MS))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /** 未显式指定 --config 时，按顺序查找这些位置的配置文件 */
    private static final String[] DEFAULT_CONFIG_PATHS = {
            "safety-proxy.conf",
            "D:/tools/safety-proxy/safety-proxy.conf",
    };

    /** 本地私有覆盖配置的文件名，已被 .gitignore 排除，不随仓库分发 */
    private static final String LOCAL_CONFIG_NAME = "safety-proxy.local.conf";

    /**
     * 读取 key=value 配置文件。# 或 ; 开头为注释，空行忽略。
     * 文件不存在时返回空表；显式指定了路径却不存在则报错。
     * 主配置加载后，若存在本地覆盖文件 safety-proxy.local.conf，其中的键会覆盖主配置同名键。
     */
    private static Map<String, String> loadConfig(String path) throws IOException {
        Map<String, String> props = new java.util.HashMap<>();
        java.io.File file = null;

        if (path != null) {
            file = new java.io.File(path);
            if (!file.isFile()) {
                throw new IOException("config file not found: " + file.getAbsolutePath());
            }
        } else {
            for (String candidate : DEFAULT_CONFIG_PATHS) {
                java.io.File f = new java.io.File(candidate);
                if (f.isFile()) {
                    file = f;
                    break;
                }
            }
        }
        if (file == null) {
            return props;
        }

        readProps(file, props);
        CONFIG_FILE = file.getAbsolutePath();

        // 本地私有覆盖：优先主配置同目录，其次当前目录与程序目录
        java.util.List<java.io.File> localCandidates = new java.util.ArrayList<>();
        java.io.File parent = file.getAbsoluteFile().getParentFile();
        if (parent != null) {
            localCandidates.add(new java.io.File(parent, LOCAL_CONFIG_NAME));
        }
        localCandidates.add(new java.io.File(LOCAL_CONFIG_NAME));
        localCandidates.add(new java.io.File("D:/tools/safety-proxy/" + LOCAL_CONFIG_NAME));
        for (java.io.File local : localCandidates) {
            if (local.isFile()) {
                readProps(local, props);
                CONFIG_LOCAL_FILE = local.getAbsolutePath();
                break;
            }
        }

        return props;
    }

    /** 解析 key=value 文件并写入 props（覆盖同名键） */
    private static void readProps(java.io.File file, Map<String, String> props) throws IOException {
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(new java.io.FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            int lineNo = 0;
            while ((line = reader.readLine()) != null) {
                lineNo++;
                String text = line.trim();
                if (text.isEmpty() || text.startsWith("#") || text.startsWith(";")) {
                    continue;
                }
                int eq = text.indexOf('=');
                if (eq <= 0) {
                    System.out.println("[safety-proxy] config line " + lineNo + " ignored (no '='): " + text);
                    continue;
                }
                String key = text.substring(0, eq).trim();
                String value = text.substring(eq + 1).trim();
                if ((value.startsWith("\"") && value.endsWith("\"")) || (value.startsWith("'") && value.endsWith("'"))) {
                    value = value.substring(1, value.length() - 1);
                }
                props.put(key, value);
            }
        }
    }

    private static Map<String, String> parseArgs(String[] args) {
        Map<String, String> parsed = new java.util.HashMap<>();
        for (String arg : args) {
            if (!arg.startsWith("--")) {
                continue;
            }
            int eq = arg.indexOf('=');
            if (eq > 2) {
                parsed.put(arg.substring(2, eq), arg.substring(eq + 1));
            }
        }
        return parsed;
    }

    private static String cfg(Map<String, String> cli, Map<String, String> file, String key, String envKey,
            String fallback) {
        String value = cli.get(key);
        if (value == null || value.isBlank()) {
            value = file.get(key);
        }
        if (value == null || value.isBlank()) {
            value = System.getenv(envKey);
        }
        return value == null || value.isBlank() ? fallback : value;
    }

    private static void handle(HttpExchange exchange) throws IOException {
        try {
            String path = exchange.getRequestURI().getPath();

            if ("GET".equalsIgnoreCase(exchange.getRequestMethod()) && "/health".equals(path)) {
                String json = "{\"ok\":true,\"safety_identifier\":\"" + SAFETY_ID
                        + "\",\"upstream\":\"" + UPSTREAM
                        + "\",\"config\":\"" + (CONFIG_FILE == null ? "" : CONFIG_FILE.replace("\\", "/"))
                        + "\",\"config_local\":\"" + (CONFIG_LOCAL_FILE == null ? "" : CONFIG_LOCAL_FILE.replace("\\", "/"))
                        + "\"}";
                writeJson(exchange, 200, json);
                return;
            }

            byte[] raw = readAll(exchange.getRequestBody());
            String body = new String(raw, StandardCharsets.UTF_8);
            String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
            boolean injected = false;

            if (contentType != null && contentType.toLowerCase().contains("json")) {
                String patched = inject(body);
                injected = !patched.equals(body);
                body = patched;
            }

            HttpRequest.Builder builder = HttpRequest.newBuilder(targetUri(exchange.getRequestURI()))
                    .method(exchange.getRequestMethod(), bodyPublishers(exchange.getRequestMethod(), body));

            for (Map.Entry<String, List<String>> header : exchange.getRequestHeaders().entrySet()) {
                String name = header.getKey().toLowerCase();
                if (SKIP_HEADERS.contains(name)) {
                    continue;
                }
                for (String value : header.getValue()) {
                    builder.header(header.getKey(), value);
                }
            }

            HttpResponse<InputStream> upstream = CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());

            exchange.getResponseHeaders().clear();
            for (Map.Entry<String, List<String>> header : upstream.headers().map().entrySet()) {
                String name = header.getKey().toLowerCase();
                if (SKIP_HEADERS.contains(name) || name.startsWith(":")) {
                    continue;
                }
                for (String value : header.getValue()) {
                    exchange.getResponseHeaders().add(header.getKey(), value);
                }
            }

            // 长度 0 表示分块传输，保证 SSE 逐块下发
            exchange.sendResponseHeaders(upstream.statusCode(), 0);
            try (InputStream in = upstream.body(); OutputStream out = exchange.getResponseBody()) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                    out.flush();
                }
            }

            log(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " -> " + upstream.statusCode()
                    + (injected ? " [injected]" : ""));
        } catch (Exception error) {
            log(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " -> 502 " + error.getMessage());
            if (exchange.getResponseCode() == -1) {
                writeJson(exchange, 502,
                        "{\"error\":{\"type\":\"proxy_error\",\"message\":\"" + escape(error.getMessage()) + "\"}}");
            }
        } finally {
            exchange.close();
        }
    }

    /** 在 JSON 顶层插入 safety_identifier；已有该字段或不是 JSON 对象时原样返回 */
    private static String inject(String body) {
        String trimmed = body.trim();
        if (trimmed.isEmpty() || trimmed.charAt(0) != '{' || body.contains("\"safety_identifier\"")) {
            return body;
        }
        int brace = body.indexOf('{');
        String entry = "\"safety_identifier\":\"" + SAFETY_ID + "\"";
        String tail = body.substring(brace + 1);
        boolean emptyObject = tail.trim().startsWith("}");
        return body.substring(0, brace + 1) + entry + (emptyObject ? "" : ",") + tail;
    }

    private static HttpRequest.BodyPublisher bodyPublishers(String method, String body) {
        if (body.isEmpty() && BODYLESS_METHODS.contains(method.toUpperCase())) {
            return HttpRequest.BodyPublishers.noBody();
        }
        return HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8);
    }

    /** 兼容客户端漏写 /v1 前缀的常见 OpenAI 路径 */
    private static final Set<String> OPENAI_PATHS = Set.of("/chat/completions", "/completions", "/models", "/embeddings");

    private static URI targetUri(URI requestUri) {
        if (UPSTREAM.endsWith("/")) {
            String path = requestUri.getRawPath() == null ? "" : requestUri.getRawPath();
            if (OPENAI_PATHS.contains(path)) {
                path = "/v1" + path;
            }
            path = path.replaceFirst("^/", "");
            String query = requestUri.getRawQuery() == null ? "" : "?" + requestUri.getRawQuery();
            return URI.create(UPSTREAM + path + query);
        }
        return URI.create(UPSTREAM);
    }

    private static void writeJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try (in) {
            return in.readAllBytes();
        }
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void log(String message) {
        String line = java.time.Instant.now() + " [safety-proxy] " + message;
        if (LOG_FILE != null) {
            LOG_FILE.println(line);
        } else {
            System.out.println(line);
        }
    }
}
