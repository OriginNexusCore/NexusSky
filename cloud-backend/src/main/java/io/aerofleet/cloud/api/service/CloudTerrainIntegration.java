package io.aerofleet.cloud.api.service;

import io.aerofleet.orch.TerrainIntegration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * M9 编排引擎地形端口 → {@link TerrainMapService}（M8 遥测驱动读模型）。
 * <p>
 * 把引擎的 {@code getTerrainType / isFlightAllowed / getRfAttenuation} 查询
 * 落到云端真实数据（TERRAIN_TYPE_MAP 30042 / FLIGHT_RESTRICTION 30044 上报）：
 * <ul>
 *   <li><b>getTerrainType</b>：在最新地形图快照上按网格分辨率换算行列（约定与
 *       drone-sim {@code TerrainGrid.typeAt} 一致：行=向北偏移、列=向东偏移、
 *       index = row × mapWidth + col）；图外/无图返回 0（未知）。米-度换算用
 *       等距圆柱近似（1° lat ≈ 111_320 m），对网格级查询足够；</li>
 *   <li><b>isFlightAllowed</b>：逐条检查限制区多边形（射线法）。NO_FLY(0) 命中
 *       → false；ALTITUDE_LIMIT(1) 命中且 alt &gt; limitValue → false；
 *       WIND_SHEAR_WARN(2) 仅告警不拦截；无限制区/无数据 → true；</li>
 *   <li><b>getRfAttenuation</b>：取路径中点地形类型的 RF 剖面
 *       （植被衰减 dB/m × 距离 + 建筑穿透 dB，取值同 drone-sim
 *       {@code TerrainType} 枚举），中点单采样为保守近似（路径跨多地形时
 *       引擎侧本就只做量级判断）。</li>
 * </ul>
 * 线程安全：底层 service 内部并发容器，本类无状态。
 */
@Component
public class CloudTerrainIntegration implements TerrainIntegration {

    private static final Logger log = LoggerFactory.getLogger(CloudTerrainIntegration.class);

    /** 等距圆柱近似：每纬度度的米数。 */
    static final double METERS_PER_DEG_LAT = 111_320.0;

    /** 各地形序数的植被衰减 dB/m（与 drone-sim TerrainType RF 剖面一致）。 */
    private static final double[] VEG_DB_PER_M = {
            0.0,  // 0 MOUNTAIN
            0.0,  // 1 HILL
            0.1,  // 2 FOREST（ITU-R P.833）
            0.0,  // 3 SWAMP
            0.0,  // 4 OLD_CITY_DENSE
            0.0,  // 5 SUPER_HIGH_RISE
            0.0,  // 6 NATURE_RESERVE
            0.0,  // 7 FLAT
            0.05  // 8 MIXED
    };

    /** 各地形序数的建筑穿透损耗 dB（与 drone-sim TerrainType RF 剖面一致）。 */
    private static final double[] BUILDING_PENETRATION_DB = {
            0.0, 0.0, 0.0, 0.0, 20.0, 25.0, 0.0, 0.0, 10.0
    };

    private final TerrainMapService terrain;

    public CloudTerrainIntegration(TerrainMapService terrain) {
        this.terrain = terrain;
    }

    @Override
    public int getTerrainType(double lat, double lon) {
        TerrainMapService.TerrainMapSnapshot map = terrain.getCurrentMap();
        if (map == null || map.gridCells().length == 0 || map.gridResolution() <= 0) {
            return 0;
        }
        // 米-度换算：纬度用 111_320 m/deg；经度按原点纬度做 cos 修正（等距圆柱）。
        double metersPerDegLon = METERS_PER_DEG_LAT * Math.cos(Math.toRadians(map.originLat()));
        int col = gridOffset(lon, map.originLon(), map.gridResolution(), metersPerDegLon,
                map.mapWidth(), map.gridCells().length / Math.max(1, map.mapHeight()));
        int row = gridOffset(lat, map.originLat(), map.gridResolution(), METERS_PER_DEG_LAT,
                map.mapHeight(), map.gridCells().length / Math.max(1, map.mapWidth()));
        if (col < 0 || row < 0) {
            return 0;
        }
        int index = row * map.mapWidth() + col;
        if (index < 0 || index >= map.gridCells().length) {
            return 0;
        }
        return map.gridCells()[index];
    }

    /** 经纬度 → 网格下标；越界返回 -1。 */
    private static int gridOffset(double deg, double originDeg, double resM,
                                  double metersPerDeg, int dimCells, int otherDimCells) {
        // 无效维度（0 行/列）直接判越界
        if (dimCells <= 0 || otherDimCells <= 0) {
            return -1;
        }
        double offsetM = (deg - originDeg) * metersPerDeg;
        int cell = (int) Math.floor(offsetM / resM);
        return (cell >= 0 && cell < dimCells) ? cell : -1;
    }

    @Override
    public double getRfAttenuation(double lat1, double lon1, double lat2, double lon2) {
        double midLat = (lat1 + lat2) / 2.0;
        double midLon = (lon1 + lon2) / 2.0;
        int type = getTerrainType(midLat, midLon);
        if (type < 0 || type >= VEG_DB_PER_M.length) {
            return 0.0;
        }
        double distM = haversineM(lat1, lon1, lat2, lon2);
        return VEG_DB_PER_M[type] * distM + BUILDING_PENETRATION_DB[type];
    }

    @Override
    public boolean isFlightAllowed(double lat, double lon, double alt) {
        List<TerrainMapService.FlightRestrictionSnapshot> restrictions = terrain.getRestrictions();
        for (TerrainMapService.FlightRestrictionSnapshot r : restrictions) {
            if (!pointInPolygon(lat, lon, r.areaPolygon())) {
                continue;
            }
            switch (r.restrictionType()) {
                case 0 -> {              // NO_FLY
                    log.debug("flight restricted: NO_FLY at ({}, {})", lat, lon);
                    return false;
                }
                case 1 -> {              // ALTITUDE_LIMIT：limitValue=限高 m
                    if (alt > r.limitValue()) {
                        log.debug("flight restricted: ALTITUDE_LIMIT {}m > {}m at ({}, {})",
                                alt, r.limitValue(), lat, lon);
                        return false;
                    }
                }
                default -> {
                    // 2=WIND_SHEAR_WARN：仅告警，不拦截
                }
            }
        }
        return true;
    }

    /** 射线法点在多边形内判定（多边形顶点为 {lat, lon}）。 */
    static boolean pointInPolygon(double lat, double lon, List<double[]> polygon) {
        if (polygon == null || polygon.size() < 3) {
            return false;
        }
        boolean inside = false;
        int n = polygon.size();
        for (int i = 0, j = n - 1; i < n; j = i++) {
            double latI = polygon.get(i)[0];
            double lonI = polygon.get(i)[1];
            double latJ = polygon.get(j)[0];
            double lonJ = polygon.get(j)[1];
            boolean intersects = ((latI > lat) != (latJ > lat))
                    && (lon < (lonJ - lonI) * (lat - latI) / (latJ - latI) + lonI);
            if (intersects) {
                inside = !inside;
            }
        }
        return inside;
    }

    /** Haversine 距离（米）。 */
    static double haversineM(double lat1, double lon1, double lat2, double lon2) {
        double rad = Math.PI / 180.0;
        double dLat = (lat2 - lat1) * rad;
        double dLon = (lon2 - lon1) * rad;
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(lat1 * rad) * Math.cos(lat2 * rad)
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * 6_371_000.0 * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }
}
