package io.aerofleet.cloud.vision;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 外部推理服务视觉源（F1 真 CV 接入，spec §1.1/§2.2）。
 * <p>
 * {@link VisionSource} 的第四实现：把渲染 JPEG 通过 HTTP 推给外部推理服务
 * （兼容 ONNX Runtime Server / TorchServe / Triton / 自建 FastAPI 封装），
 * 收回像素坐标检测框。模型运行在独立服务进程，平台零模型依赖（spec 1.5-2）。
 * <p>
 * 协议（spec §2.2）：
 * <ul>
 *   <li>请求：POST {endpoint}，Content-Type: image/jpeg，body=JPEG 字节</li>
 *   <li>响应：200 + JSON 数组 [{kind, confidence(0..1), u(px), v(px)}]，
 *       坐标相对该 JPEG（640×360）</li>
 * </ul>
 * 失败语义（spec N1）：非 200 / 超时 / 非法 JSON / 单条字段非法 / 响应体超过上限 → WARN 并丢弃，
 * 返回已解析部分（全部失败返回空列表），不向调用方抛异常。
 * <p>
 * 调用方需要区分「推理失败」与「推理成功但零检出」时用 {@link #detectChecked}：
 * 传输失败/非 200/整体响应非法 → {@code ok=false}；200 且响应结构合法 → {@code ok=true}
 * （个别条目非法只跳过该条）。{@link #detect} 保持旧契约，失败也返回空列表。
 * <p>
 * 装配：仅 {@code aerofleet.vision.source=external} 时注册（与 NoopReportSink
 * 同款条件装配）；endpoint 缺失时构造 WARN，detect 恒返回空列表（spec N2 双保险）。
 */
@Component
@ConditionalOnProperty(name = "aerofleet.vision.source", havingValue = "external")
public class ExternalVisionSource implements VisionSource {

    private static final Logger log = LoggerFactory.getLogger(ExternalVisionSource.class);

    /** 推理响应像素坐标所属的 JPEG 尺寸（spec §2.2，与 CaptureService 的 JPEG_W/H 一致）。 */
    private static final int JPEG_W = 640;
    private static final int JPEG_H = 360;

    /**
     * 响应体上限（1 MiB）。正常检测结果（每条约 80 字节）远小于此；推理服务异常或
     * 被攻陷时返回超大响应，不能无上限读进内存把后端拖垮（信任边界加固）。
     */
    static final int MAX_RESPONSE_BYTES = 1_048_576;

    private final String endpoint;
    private final long timeoutMs;
    private final HttpClient http;
    private final ObjectMapper mapper;

    public ExternalVisionSource(
            @Value("${aerofleet.vision.external.endpoint:}") String endpoint,
            @Value("${aerofleet.vision.external.timeout-ms:3000}") long timeoutMs) {
        this.endpoint = endpoint == null ? "" : endpoint.trim();
        this.timeoutMs = timeoutMs;
        if (this.endpoint.isEmpty()) {
            log.warn("aerofleet.vision.source=external but endpoint is empty — "
                    + "detect() will return empty results (check N2)");
        } else if (!this.endpoint.regionMatches(true, 0, "https://", 0, 8)) {
            log.warn("aerofleet.vision.external.endpoint is not HTTPS — "
                    + "推理帧与检测结果将明文传输，仅建议用于本机或可信内网");
        }
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
        this.mapper = new ObjectMapper();
    }

    @Override
    public List<VisionDetection> detect(CameraShot shot, CameraPose pose) {
        // 元数据级调用：无 JPEG 像素可用（外部源只走 jpeg 重载）
        return List.of();
    }

    /**
     * 一次外部推理调用的结果：{@code ok=false} 表示调用失败（无可用推理结果），
     * 与 {@code ok=true, detections=[]}（推理成功但没检出目标）区分开。
     */
    public record DetectResult(boolean ok, List<VisionDetection> detections) {
        public static DetectResult ok(List<VisionDetection> detections) {
            return new DetectResult(true, detections);
        }

        public static DetectResult failed() {
            return new DetectResult(false, List.of());
        }
    }

    @Override
    public List<VisionDetection> detect(CameraShot shot, CameraPose pose, byte[] jpeg) {
        return detectChecked(shot, pose, jpeg).detections();
    }

    /**
     * 与 {@link #detect(CameraShot, CameraPose, byte[])} 同一条 HTTP 通路，但返回是否成功，
     * 供上层在失败时真正回退到投影源并把来源标为 truth(fallback)。
     */
    public DetectResult detectChecked(CameraShot shot, CameraPose pose, byte[] jpeg) {
        if (jpeg == null || jpeg.length == 0 || endpoint.isEmpty()) {
            return DetectResult.failed();
        }
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(endpoint))
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("Content-Type", "image/jpeg")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(jpeg))
                    .build();
            HttpResponse<InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = resp.body()) {
                if (resp.statusCode() != 200) {
                    log.warn("external inference {} -> HTTP {}", endpoint, resp.statusCode());
                    return DetectResult.failed();
                }
                // 最多读 MAX+1 字节：多出的 1 字节足以判定"超限"，不把超大响应读进内存。
                byte[] raw = in.readNBytes(MAX_RESPONSE_BYTES + 1);
                if (raw.length > MAX_RESPONSE_BYTES) {
                    log.warn("external inference response too large (> {} bytes), rejected",
                            MAX_RESPONSE_BYTES);
                    return DetectResult.failed();
                }
                List<VisionDetection> parsed =
                        parseDetections(new String(raw, StandardCharsets.UTF_8));
                return parsed == null ? DetectResult.failed() : DetectResult.ok(parsed);
            }
        } catch (Exception e) {
            log.warn("external inference failed (frame {}): {}",
                    shot == null ? -1 : shot.frameSeq(), e.getMessage());
            return DetectResult.failed();
        }
    }

    /**
     * 解析推理服务响应；非法整体（非 JSON 数组）返回 null 表示失败；
     * 非法单条按 spec N1 丢弃该条、保留其余。
     */
    private List<VisionDetection> parseDetections(String body) {
        List<VisionDetection> out = new ArrayList<>();
        try {
            JsonNode arr = mapper.readTree(body);
            if (!arr.isArray()) {
                log.warn("external inference response is not a JSON array");
                return null;
            }
            for (JsonNode n : arr) {
                double u = n.path("u").asDouble(Double.NaN);
                double v = n.path("v").asDouble(Double.NaN);
                double confidence = n.path("confidence").asDouble(Double.NaN);
                String kind = n.path("kind").asText("");
                if (Double.isNaN(u) || Double.isNaN(v) || Double.isNaN(confidence)
                        || kind.isEmpty()) {
                    log.warn("external inference entry missing fields, skipped");
                    continue;
                }
                if (confidence < 0.0 || confidence > 1.0) {
                    log.warn("external inference confidence {} out of range, skipped", confidence);
                    continue;
                }
                if (u < 0.0 || u > JPEG_W || v < 0.0 || v > JPEG_H) {
                    log.warn("external inference pixel ({}, {}) outside image {}x{}, skipped",
                            u, v, JPEG_W, JPEG_H);
                    continue;
                }
                out.add(new VisionDetection(u, v, kind, confidence, -1));
            }
        } catch (Exception e) {
            log.warn("external inference response parse failed: {}", e.getMessage());
            return null;
        }
        return out;
    }
}
