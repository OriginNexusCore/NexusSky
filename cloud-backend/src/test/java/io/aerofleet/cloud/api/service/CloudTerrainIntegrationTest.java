package io.aerofleet.cloud.api.service;

import io.aerofleet.mavlink.messages.FlightRestrictionMsg;
import io.aerofleet.mavlink.messages.TerrainTypeMapMsg;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 地形端口云端实现（PR：M9 四端口接线）单测：
 * <ul>
 *   <li>网格查图：原点/分辨率/行主序与 drone-sim TerrainGrid.typeAt 一致；图外返回 0；</li>
 *   <li>限飞判定：NO_FLY 射线法、ALTITUDE_LIMIT 按 limitValue、WIND_SHEAR_WARN 仅告警；</li>
 *   <li>RF 衰减：路径中点地形剖面 × 距离（森林 0.1 dB/m）。</li>
 * </ul>
 */
@DisplayName("CloudTerrainIntegration 四端口地形实现")
class CloudTerrainIntegrationTest {

    private static final int ORIGIN_LAT_E7 = 300_000_000; // 30.0°N
    private static final int ORIGIN_LON_E7 = 1_200_000_000; // 120.0°E

    /**
     * 2×2 网格、100 m 分辨率：
     * 行 0（原点侧）= 7,7（FLAT），行 1（北面）= 2,2（FOREST）。
     */
    private TerrainMapService mapServiceWithForestNorth() {
        TerrainMapService service = new TerrainMapService();
        service.onTerrainTypeMap(101, new TerrainTypeMapMsg(
                ORIGIN_LAT_E7, ORIGIN_LON_E7, 100, 2, 2,
                List.of(7, 7, 2, 2)));
        return service;
    }

    private static double metersToLat(double meters) {
        return meters / 111_320.0;
    }

    private static double metersToLon(double meters) {
        // 与 CloudTerrainIntegration 相同的等距圆柱换算（cos(30°) 修正）
        return meters / (111_320.0 * Math.cos(Math.toRadians(30.0)));
    }

    @Test
    @DisplayName("网格查图：行主序 + 北向行号，森林网格返回 FOREST(2)")
    void terrainTypeFromGrid() {
        CloudTerrainIntegration terrain = new CloudTerrainIntegration(mapServiceWithForestNorth());
        // 行 1（北向 110~190 m）、列 0（东向 50 m）→ FOREST
        double lat = 30.0 + metersToLat(150);
        double lon = 120.0 + metersToLon(50);
        assertThat(terrain.getTerrainType(lat, lon)).isEqualTo(2);
        // 行 0（原点侧 55 m）→ FLAT(7)
        assertThat(terrain.getTerrainType(30.0 + metersToLat(55), 120.0 + metersToLon(55)))
                .isEqualTo(7);
        // 图外（南向 300 m）→ 0
        assertThat(terrain.getTerrainType(30.0 - metersToLat(300), 120.0)).isZero();
    }

    @Test
    @DisplayName("NO_FLY 多边形内禁止飞行，多边形外放行")
    void noFlyPolygonBlocks() {
        TerrainMapService service = mapServiceWithForestNorth();
        // 多边形围绕 (30.0005, 120.0005)（网格行 0 / 列 0，本身无限制）
        int lat0 = 300_002_000, lat1 = 300_008_000;
        int lon0 = 1_200_002_000, lon1 = 1_200_008_000;
        service.onFlightRestriction(101, new FlightRestrictionMsg(0, 0f, List.of(
                new FlightRestrictionMsg.GeoPoint(lat0, lon0),
                new FlightRestrictionMsg.GeoPoint(lat0, lon1),
                new FlightRestrictionMsg.GeoPoint(lat1, lon1),
                new FlightRestrictionMsg.GeoPoint(lat1, lon0))));
        CloudTerrainIntegration terrain = new CloudTerrainIntegration(service);
        assertThat(terrain.isFlightAllowed(30.0005, 120.0005, 100.0)).isFalse();
        assertThat(terrain.isFlightAllowed(30.0015, 120.0015, 100.0)).isTrue();
    }

    @Test
    @DisplayName("ALTITUDE_LIMIT 超限拦截、限内放行；WIND_SHEAR_WARN 仅告警不拦截")
    void altitudeLimitAndWindShear() {
        TerrainMapService service = new TerrainMapService();
        int lat0 = 300_020_000, lat1 = 300_030_000;
        int lon0 = 1_200_002_000, lon1 = 1_200_008_000;
        // ALTITUDE_LIMIT：限高 120 m
        service.onFlightRestriction(101, new FlightRestrictionMsg(1, 120f, List.of(
                new FlightRestrictionMsg.GeoPoint(lat0, lon0),
                new FlightRestrictionMsg.GeoPoint(lat0, lon1),
                new FlightRestrictionMsg.GeoPoint(lat1, lon1),
                new FlightRestrictionMsg.GeoPoint(lat1, lon0))));
        // WIND_SHEAR_WARN：同一区域仅告警
        service.onFlightRestriction(101, new FlightRestrictionMsg(2, 0f, List.of(
                new FlightRestrictionMsg.GeoPoint(lat0, lon0),
                new FlightRestrictionMsg.GeoPoint(lat0, lon1),
                new FlightRestrictionMsg.GeoPoint(lat1, lon1),
                new FlightRestrictionMsg.GeoPoint(lat1, lon0))));
        CloudTerrainIntegration terrain = new CloudTerrainIntegration(service);
        assertThat(terrain.isFlightAllowed(30.0025, 120.0005, 100.0)).isTrue();
        assertThat(terrain.isFlightAllowed(30.0025, 120.0005, 150.0)).isFalse();
    }

    @Test
    @DisplayName("RF 衰减：森林网格 0.1 dB/m × 距离；平坦地形为 0")
    void rfAttenuationFromMidpointTerrain() {
        CloudTerrainIntegration terrain = new CloudTerrainIntegration(mapServiceWithForestNorth());
        // 两个点都在行 1（北向 110 m 与 190 m），南北向相距 80 m → 中点在森林网格
        double latA = 30.0 + metersToLat(110);
        double latB = 30.0 + metersToLat(190);
        double lon = 120.0 + metersToLon(50);
        assertThat(terrain.getRfAttenuation(latA, lon, latB, lon)).isCloseTo(8.0, within(0.5));
        // 行 0（FLAT）内两点 → 0 dB
        double latC = 30.0 + metersToLat(10);
        double latD = 30.0 + metersToLat(60);
        assertThat(terrain.getRfAttenuation(latC, lon, latD, lon)).isZero();
    }
}
