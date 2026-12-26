import com.fasterxml.jackson.databind.JsonNode;
import com.neko.music.Main;
import com.neko.music.handlers.MusicSearchHandler;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintWriter;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 每组、每个词各启动一个独立 JVM。测真实 doPost 读请求、搜索及序列化响应的耗时。
 * 本地代理只提供匿名请求和 UTF-8 输出流，不启动 Jetty、网络、认证或插件。
 */
public final class ServletProbe extends MusicSearchHandler {
    private record Query(String text, int id) {}
    private static final List<Query> QUERIES = List.of(
            new Query("Rage Your Dream", 2), new Query("5:20", 3),
            new Query("小苹果", 1), new Query("Qzxvj4476", 0));
    private static final String TYPE = "application/json;charset=utf-8";
    private static final String HEADER = "arm,phase,round,query,elapsed_ns,response_bytes,"
            + "expected_http,actual_http,expected_type,actual_type,expected_success,actual_success,"
            + "expected_shape,actual_shape,expected_first_id,actual_first_id,expected_title,actual_title,"
            + "result_count,valid_rows,actual_ids,status";

    static HttpServletRequest request(byte[] body) {
        var bytes = new ByteArrayInputStream(body);
        var input = new ServletInputStream() {
            @Override public int read() { return bytes.read(); }
            @Override public int read(byte[] b, int start, int len) { return bytes.read(b, start, len); }
            @Override public boolean isFinished() { return bytes.available() == 0; }
            @Override public boolean isReady() { return true; }
            @Override public void setReadListener(ReadListener listener) { throw new UnsupportedOperationException(); }
        };
        return (HttpServletRequest) Proxy.newProxyInstance(ServletProbe.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getInputStream" -> input;
                    case "getContentType" -> TYPE;
                    case "getCharacterEncoding" -> "UTF-8";
                    case "getMethod" -> "POST";
                    case "getRequestURI" -> "/api/music/search";
                    case "getHeader", "getParameter", "getCookies" -> null;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    static final class Capture {
        int http;
        String type = "";
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        final PrintWriter writer = new PrintWriter(body, false, UTF_8);

        HttpServletResponse response() {
            return (HttpServletResponse) Proxy.newProxyInstance(ServletProbe.class.getClassLoader(),
                    new Class<?>[]{HttpServletResponse.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "setHeader" -> null;
                        case "setStatus" -> { http = (int) args[0]; yield null; }
                        case "setContentType" -> { type = (String) args[0]; yield null; }
                        case "getWriter" -> writer;
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
        }
    }

    private record Measurement(int round, long nanos, Capture response) {}

    private static String csv(Object... fields) {
        return Stream.of(fields).map(value -> "\"" + value.toString().replace("\"", "\"\"") + "\"")
                .collect(Collectors.joining(","));
    }

    private static String verify(String arm, Query q, Measurement sample) throws Exception {
        var response = sample.response;
        JsonNode json = Main.getObjectMapper().readTree(response.body.toByteArray());
        JsonNode rows = json.path("results");
        boolean positive = q.id != 0;
        String expectedTitle = positive ? Fixture.title(q.id) : "";
        String shape = rows.isArray() ? "array" : rows.isNull() ? "null" : "invalid";
        String expectedShape = positive ? "array" : "null";
        var ids = new ArrayList<Integer>();
        boolean valid = true;
        for (JsonNode item : rows) {
            int id = item.path("id").asInt(-1);
            ids.add(id);
            valid &= item.path("id").isIntegralNumber() && id >= 1 && id <= 3000
                    && Fixture.title(id).equals(item.path("title").textValue())
                    && Fixture.artist(id).equals(item.path("artist").textValue())
                    && ("/api/music/cover/" + id).equals(item.path("coverPath").textValue())
                    && item.path("lrc").isBoolean() && item.path("playable").isBoolean();
        }
        valid &= ids.size() <= 50 && ids.size() == new HashSet<>(ids).size();
        String firstId = ids.isEmpty() ? "" : ids.getFirst().toString();
        String expectedId = positive ? Integer.toString(q.id) : "";
        String firstTitle = rows.path(0).path("title").asText("");
        boolean ok = response.http == 200 && TYPE.equalsIgnoreCase(response.type)
                && json.path("message").isTextual() && !json.path("message").asText().isBlank()
                && json.path("success").isBoolean() && json.path("success").booleanValue() == positive
                && expectedShape.equals(shape) && expectedId.equals(firstId) && expectedTitle.equals(firstTitle)
                && valid;
        return csv(arm, sample.round == 0 ? "first" : "warm", sample.round, q.text, sample.nanos,
                response.body.size(), 200, response.http, TYPE, response.type, positive, json.path("success"),
                expectedShape, shape, expectedId, firstId, expectedTitle, firstTitle, ids.size(), valid,
                ids.stream().map(String::valueOf).collect(Collectors.joining("|")), ok ? "PASS" : "FAIL");
    }

    // 原始输入文件保持不变。读连接可能创建 SQLite 辅助文件，故只打开独立副本。
    private static void useExistingSnapshot() throws Exception {
        Path source = Path.of(System.getProperty("run.dir"));
        Path isolated = Files.createTempDirectory("servlet-L0-");
        for (String name : List.of("music.sqlite", "fulltext.sqlite")) {
            Path db = source.resolve(name).toRealPath();
            Path wal = db.resolveSibling(name + "-wal");
            if (Files.exists(wal) && Files.size(wal) > 0) {
                throw new IllegalStateException("请使用已完成 checkpoint 的静态样本");
            }
            Files.copy(db, isolated.resolve(name));
        }
        System.setProperty("run.dir", isolated.toString());
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 3 || !List.of("A", "F").contains(args[0])) {
            throw new IllegalArgumentException("ServletProbe A|F 0..3 output.csv");
        }
        String arm = args[0];
        int index = Integer.parseInt(args[1]);
        Query q = QUERIES.get(index);
        useExistingSnapshot();
        // 查询来自固定样本，预先提供原始请求字节，避免在首轮前预热服务端 Jackson。
        byte[] body = ("{\"query\":\"" + q.text + "\"}").getBytes(UTF_8);
        var samples = new ArrayList<Measurement>();
        try (var service = Fixture.wire(arm.equals("F"))) {
            var servlet = new ServletProbe();
            for (int round = 0; round <= 25; round++) {
                var request = request(body);
                var capture = new Capture();
                var response = capture.response();
                long start = System.nanoTime();
                servlet.doPost(request, response);
                capture.writer.flush();
                samples.add(new Measurement(round, System.nanoTime() - start, capture));
            }
        }
        boolean first = arm.equals("A") && index == 0;
        try (var out = Files.newBufferedWriter(Path.of(args[2]), UTF_8,
                first ? StandardOpenOption.CREATE_NEW : StandardOpenOption.APPEND)) {
            if (first) {
                out.write(HEADER);
                out.newLine();
            }
            for (var sample : samples) {
                out.write(verify(arm, q, sample));
                out.newLine();
            }
        }
    }
}
