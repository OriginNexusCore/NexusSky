package io.aerofleet.cloud.vision;

import io.aerofleet.cloud.api.controller.VisionController;
import io.aerofleet.cloud.security.TenantVisibilityGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@code GET /vision/jobs/{jobId}} 的租户归属单元测试（2026-12-27 立项 H3）。
 * <p>
 * 任务本身无 tenantId 字段，归属按目标设备 sysid 的 {@link TenantVisibilityGuard#isVisible} 判定；
 * 不可见与不存在同一响应（404，文案 <code>unknown job …</code>，不泄露 jobId 存在性）。
 */
@DisplayName("VisionController job 查询：按设备租户可见性")
class VisionJobTenantTest {

    private OrbitJobManager manager;
    private TenantVisibilityGuard guard;
    private VisionController controller;
    private OrbitJobManager.OrbitJob job;

    @BeforeEach
    void setUp() throws Exception {
        manager = new OrbitJobManager(mock(OrbitService.class), 1);
        guard = mock(TenantVisibilityGuard.class);
        controller = new VisionController(mock(CaptureService.class), mock(OrbitService.class),
                manager, mock(TargetTracker.class), guard);
        job = new OrbitJobManager.OrbitJob(5, 22.0, 113.0, 25, 60, 4);
        Field f = OrbitJobManager.class.getDeclaredField("jobs");
        f.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, OrbitJobManager.OrbitJob> jobs =
                (Map<String, OrbitJobManager.OrbitJob>) f.get(manager);
        jobs.put(job.id, job);
    }

    @Test
    @DisplayName("目标设备不可见 → 404（与未知 job 同一响应）")
    void invisibleJobIsNotFound() {
        when(guard.isVisible(5)).thenReturn(false);

        ResponseEntity<Map<String, Object>> res = controller.job(job.id);

        assertThat(res.getStatusCode().value()).isEqualTo(404);
        assertThat(res.getBody().get("result")).isEqualTo("unknown job " + job.id);
    }

    @Test
    @DisplayName("目标设备可见 → 200 且返回 job 视图")
    void visibleJobIsReturned() {
        when(guard.isVisible(5)).thenReturn(true);

        ResponseEntity<Map<String, Object>> res = controller.job(job.id);

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getBody().get("jobId")).isEqualTo(job.id);
        assertThat(res.getBody().get("sysid")).isEqualTo(5);
    }

    @Test
    @DisplayName("未知 job → 404（不回退成 200/空）")
    void unknownJobIsNotFound() {
        ResponseEntity<Map<String, Object>> res = controller.job("no-such-job");
        assertThat(res.getStatusCode().value()).isEqualTo(404);
    }
}
