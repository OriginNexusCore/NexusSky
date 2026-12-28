package io.aerofleet.cloud.mission.emergency;

import io.aerofleet.cloud.alarm.AlarmEvent;
import io.aerofleet.cloud.mission.emergency.AirGroundCoordinationService.CoordinationRecord;
import io.aerofleet.cloud.mission.emergency.AirGroundCoordinationService.CoordinationReport;
import io.aerofleet.cloud.security.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 空地协同读面租户可见性单测（口径-7，2026-12-28 PR-D）。
 * <p>
 * 协同指挥记录按关联报警事件的租户归属过滤：{@code /situation} 的协同任务列表、
 * {@code /evaluate/{id}}、{@code /report/{id}} 对跨租户 id 一律按不存在处理（控制器转 404）；
 * 未归属（tenantId=null）的历史记录仅全局域可见。
 */
@DisplayName("空地协同读面租户可见性（口径-7，PR-D）")
class AirGroundCoordinationTenantVisibilityTest {

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    private static CoordinationRecord recordFor(String coordinationId, Integer tenantId) {
        CoordinationRecord record = new CoordinationRecord(
                coordinationId, "alarm-" + coordinationId, "cmd-" + coordinationId);
        AlarmEvent event = AlarmEvent.from("dev-" + coordinationId, "摄像头", "FIRE",
                39.9, 116.3, "火灾报警");
        event.setTenantId(tenantId);
        record.setAlarmEvent(event);
        return record;
    }

    private static void attachReport(CoordinationRecord record) {
        record.setReport(new CoordinationReport(record.getCoordinationId(), record.getAlarmEventId(),
                record.getCmdId(), 1, "总览", "评估摘要", "总结",
                List.of("建议"), List.of("接报: 0ms"), 123L));
    }

    @SuppressWarnings("unchecked")
    private static AirGroundCoordinationService serviceWith(CoordinationRecord... records) {
        AirGroundCoordinationService service = new AirGroundCoordinationService(
                null, null, null, null, null, null, null, null, null);
        ConcurrentHashMap<String, CoordinationRecord> map =
                (ConcurrentHashMap<String, CoordinationRecord>)
                        ReflectionTestUtils.getField(service, "coordinationRecords");
        for (CoordinationRecord r : records) {
            map.put(r.getCoordinationId(), r);
        }
        return service;
    }

    @Test
    @DisplayName("列表/按 id 查询按关联报警事件租户过滤：租户只见自己的协同记录")
    void coordinationRecordsFilterByTenant() {
        AirGroundCoordinationService service = serviceWith(
                recordFor("AGC-a", 7), recordFor("AGC-b", 8), recordFor("AGC-legacy", null));

        TenantContext.setTenantId(7);
        assertThat(service.listCoordinationRecords())
                .extracting(CoordinationRecord::getCoordinationId)
                .containsExactly("AGC-a");
        assertThat(service.getCoordinationRecord("AGC-a")).isNotNull();
        assertThat(service.getCoordinationRecord("AGC-b")).isNull();
        assertThat(service.getCoordinationRecord("AGC-legacy")).isNull();

        TenantContext.setTenantId(8);
        assertThat(service.listCoordinationRecords())
                .extracting(CoordinationRecord::getCoordinationId)
                .containsExactly("AGC-b");

        TenantContext.clear();
        assertThat(service.listCoordinationRecords())
                .extracting(CoordinationRecord::getCoordinationId)
                .containsExactlyInAnyOrder("AGC-a", "AGC-b", "AGC-legacy");
        assertThat(service.getCoordinationRecord("AGC-legacy")).isNotNull();
    }

    @Test
    @DisplayName("跨租户 evaluate / summarize / report 按不存在处理（null → 控制器 404）")
    void evaluateSummarizeReportHideForeignRecord() {
        CoordinationRecord own = recordFor("AGC-a", 7);
        attachReport(own);
        CoordinationRecord foreign = recordFor("AGC-b", 8);
        attachReport(foreign);
        AirGroundCoordinationService service = serviceWith(own, foreign);

        TenantContext.setTenantId(7);
        assertThat(service.evaluateCoordination("AGC-b")).isNull();
        assertThat(service.summarizeCoordination("AGC-b")).isNull();
        assertThat(service.getCoordinationReport("AGC-b")).isNull();
        assertThat(service.getCoordinationReport("AGC-a")).isNotNull();

        TenantContext.clear();
        assertThat(service.getCoordinationReport("AGC-b")).isNotNull();
    }
}
