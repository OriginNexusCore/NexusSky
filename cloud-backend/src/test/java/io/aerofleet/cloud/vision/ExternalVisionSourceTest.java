package io.aerofleet.cloud.vision;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ExternalVisionSource} 外部推理服务客户端测试（F1，spec §4.1）。
 * <p>
 * 用内置 HttpServer 起本地 stub：200 合法 JSON / 200 非法 JSON / 500 /
 * 单条字段非法 / confidence 越界。覆盖失败不抛异常的契约（spec N1）。
 */
@DisplayName("ExternalVisionSource 外部推理服务客户端")
class ExternalVisionSourceTest {

    private HttpServer server;
    /** stub 当前响应：[0]=status，[1]=body。 */
    private final AtomicReference<int[]> statusRef = new AtomicReference<>(new int[]{200});
    private final AtomicReference<String> bodyRef = new AtomicReference<>("[]");
    private final AtomicReference<byte[]> receivedBody = new AtomicReference<>(new byte[0]);
    private String endpoint;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/infer", exchange -> {
            receivedBody.set(exchange.getRequestBody().readAllBytes());
            int status = statusRef.get()[0];
            byte[] resp = bodyRef.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();
        endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/infer";
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private ExternalVisionSource newSource(String ep) {
        return new ExternalVisionSource(ep, 2000);
    }

    private CameraShot shot() {
        return new CameraShot(1, System.currentTimeMillis(), 22.59, 113.93, 100,
                0, 0, 0, -90, 0, List.of());
    }

    private CameraPose pose() {
        return new CameraPose(0, 0, 0, -90, 0);
    }

    @Test
    @DisplayName("200+合法 JSON → 检出转换为 VisionDetection（像素坐标）")
    void validResponseParsed() {
        bodyRef.set("[{\"kind\":\"insulator\",\"confidence\":0.92,\"u\":120.5,\"v\":80.0},"
                + "{\"kind\":\"tower\",\"confidence\":0.77,\"u\":300,\"v\":200}]");

        List<VisionDetection> dets = newSource(endpoint).detect(shot(), pose(), new byte[]{1, 2, 3});

        assertThat(dets).hasSize(2);
        assertThat(dets.get(0).kind()).isEqualTo("insulator");
        assertThat(dets.get(0).u()).isEqualTo(120.5);
        assertThat(dets.get(0).confidence()).isEqualTo(0.92);
        assertThat(dets.get(0).trackId()).isEqualTo(-1);
    }

    @Test
    @DisplayName("请求体为原始 JPEG 字节，Content-Type image/jpeg")
    void postsJpegBytes() {
        bodyRef.set("[]");
        byte[] fakeJpeg = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0};

        newSource(endpoint).detect(shot(), pose(), fakeJpeg);

        assertThat(receivedBody.get()).isEqualTo(fakeJpeg);
    }

    @Test
    @DisplayName("200+非法 JSON → 空列表不抛（spec N1）")
    void malformedJsonReturnsEmpty() {
        bodyRef.set("not-json{{{");

        assertThat(newSource(endpoint).detect(shot(), pose(), new byte[]{1}))
                .isEmpty();
    }

    @Test
    @DisplayName("500 → 空列表不抛（spec N1）")
    void serverErrorReturnsEmpty() {
        statusRef.set(new int[]{500});
        bodyRef.set("[]");

        assertThat(newSource(endpoint).detect(shot(), pose(), new byte[]{1}))
                .isEmpty();
    }

    @Test
    @DisplayName("单条字段缺失/越界 → 该条丢弃，其余保留")
    void invalidEntriesSkipped() {
        bodyRef.set("[{\"kind\":\"ok\",\"confidence\":0.5,\"u\":1,\"v\":2},"
                + "{\"kind\":\"no-conf\",\"u\":3,\"v\":4},"
                + "{\"kind\":\"bad-conf\",\"confidence\":1.5,\"u\":5,\"v\":6},"
                + "{\"kind\":\"\",\"confidence\":0.5,\"u\":7,\"v\":8}]");

        List<VisionDetection> dets = newSource(endpoint).detect(shot(), pose(), new byte[]{1});

        assertThat(dets).hasSize(1);
        assertThat(dets.get(0).kind()).isEqualTo("ok");
    }

    @Test
    @DisplayName("endpoint 为空（N2）→ detect 恒返回空列表")
    void emptyEndpointReturnsEmpty() {
        assertThat(newSource("").detect(shot(), pose(), new byte[]{1})).isEmpty();
        assertThat(newSource("  ").detect(shot(), pose(), new byte[]{1})).isEmpty();
    }

    @Test
    @DisplayName("jpeg 为 null/空 → 空列表")
    void nullJpegReturnsEmpty() {
        assertThat(newSource(endpoint).detect(shot(), pose(), null)).isEmpty();
        assertThat(newSource(endpoint).detect(shot(), pose(), new byte[0])).isEmpty();
    }

    @Test
    @DisplayName("元数据级 detect() 返回空（外部源只走 jpeg 重载）")
    void metadataLevelDetectReturnsEmpty() {
        assertThat(newSource(endpoint).detect(shot(), pose())).isEmpty();
    }

    @Test
    @DisplayName("u/v 超出 640x360 像面（负值/超大值）→ 该条丢弃，边界值保留（F3）")
    void outOfImagePixelsSkipped() {
        bodyRef.set("[{\"kind\":\"ok\",\"confidence\":0.5,\"u\":0,\"v\":0},"
                + "{\"kind\":\"neg\",\"confidence\":0.5,\"u\":-1.5,\"v\":10},"
                + "{\"kind\":\"wide\",\"confidence\":0.5,\"u\":641.5,\"v\":10},"
                + "{\"kind\":\"tall\",\"confidence\":0.5,\"u\":10,\"v\":361.5},"
                + "{\"kind\":\"huge\",\"confidence\":0.5,\"u\":1e300,\"v\":-1e300},"
                + "{\"kind\":\"edge\",\"confidence\":0.5,\"u\":640,\"v\":360}]");

        List<VisionDetection> dets = newSource(endpoint).detect(shot(), pose(), new byte[]{1});

        assertThat(dets).hasSize(2);
        assertThat(dets.get(0).kind()).isEqualTo("ok");
        assertThat(dets.get(1).kind()).isEqualTo("edge");
        assertThat(dets.get(1).u()).isEqualTo(640);
        assertThat(dets.get(1).v()).isEqualTo(360);
    }

    @Test
    @DisplayName("detectChecked：HTTP 500 → ok=false（与成功零检出区分）")
    void detectCheckedHttpErrorIsNotOk() {
        statusRef.set(new int[]{500});
        bodyRef.set("[]");

        ExternalVisionSource.DetectResult res =
                newSource(endpoint).detectChecked(shot(), pose(), new byte[]{1});

        assertThat(res.ok()).isFalse();
        assertThat(res.detections()).isEmpty();
    }

    @Test
    @DisplayName("detectChecked：200 非 JSON 数组 / 非法 JSON → ok=false")
    void detectCheckedInvalidBodyIsNotOk() {
        bodyRef.set("{\"oops\":true}");
        assertThat(newSource(endpoint).detectChecked(shot(), pose(), new byte[]{1}).ok()).isFalse();

        bodyRef.set("not-json");
        assertThat(newSource(endpoint).detectChecked(shot(), pose(), new byte[]{1}).ok()).isFalse();
    }

    @Test
    @DisplayName("detectChecked：200 合法空数组 → ok=true 且零检出")
    void detectCheckedEmptyArrayIsOk() {
        bodyRef.set("[]");

        ExternalVisionSource.DetectResult res =
                newSource(endpoint).detectChecked(shot(), pose(), new byte[]{1});

        assertThat(res.ok()).isTrue();
        assertThat(res.detections()).isEmpty();
    }

    @Test
    @DisplayName("detectChecked：200 合法数组 → ok=true 并返回检出")
    void detectCheckedValidBodyIsOk() {
        bodyRef.set("[{\"kind\":\"insulator\",\"confidence\":0.9,\"u\":120,\"v\":80}]");

        ExternalVisionSource.DetectResult res =
                newSource(endpoint).detectChecked(shot(), pose(), new byte[]{1});

        assertThat(res.ok()).isTrue();
        assertThat(res.detections()).hasSize(1);
    }

    @Test
    @DisplayName("detectChecked：jpeg 为 null / endpoint 为空 → ok=false")
    void detectCheckedMissingInputIsNotOk() {
        assertThat(newSource(endpoint).detectChecked(shot(), pose(), null).ok()).isFalse();
        assertThat(newSource("").detectChecked(shot(), pose(), new byte[]{1}).ok()).isFalse();
    }

    @Test
    @DisplayName("响应体超过 1 MiB 上限 → ok=false 且不解析（防超大响应拖垮进程）")
    void oversizedResponseRejected() {
        bodyRef.set(" ".repeat(ExternalVisionSource.MAX_RESPONSE_BYTES + 1));

        ExternalVisionSource.DetectResult res =
                newSource(endpoint).detectChecked(shot(), pose(), new byte[]{1});

        assertThat(res.ok()).isFalse();
        assertThat(res.detections()).isEmpty();
    }
}
