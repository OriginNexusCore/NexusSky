package io.aerofleet.sim;

import io.aerofleet.orch.BudgetMode;
import io.aerofleet.orch.OrchestrationConfig;
import io.aerofleet.sim.mesh.MeshRouterConfig;
import io.aerofleet.sim.rid.RidConfig;
import io.aerofleet.sim.satrelay.SatRelayConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Set;

/**
 * Command line configuration for the virtual drone simulator.
 * Parsed from simple --key=value / --key value style arguments.
 */
public final class SimConfig {

    private static final Logger log = LoggerFactory.getLogger(SimConfig.class);

    /**
     * 布尔开关集合（裸写即生效，不接受值）。2026-10-04 解析加固引入：
     * 原实现把无 {@code =} 的开关的下一个 token 当 value 吞掉——
     * {@code --env --actuators=1} 会静默丢掉后者；且开关作为末参数时
     * 整个被「Ignoring unknown argument」静默丢弃。布尔开关自此两不走：
     * 不吞下一 token、不要求后随参数。
     */
    private static final Set<String> BOOLEAN_FLAGS = Set.of(
            "env", "actuators", "lidar", "imu", "obstacle", "mesh", "sat-relay",
            "terrain-adapt", "celltower", "rid", "reject-unsigned", "autonomy-exec",
            "cellular-link");

    public final int port;
    public final int sysid;
    public final double lat;
    public final double lon;
    public final double speed;
    public final String name;
    /** Fault-injection spec, see {@link ScenarioController}; "none" when absent. */
    public final String scenario;
    /** Bind IP: a 127.x.y.z address gives this drone its own "network segment" identity. */
    public final String bindIp;
    /** Autopilot failsafe layer (link loss / battery crit / GPS loss) on/off. */
    public final boolean failsafe;
    /** Terrain spec: "hill:north:east:radius:height" comma-joined, or absent = flat. */
    public final String terrain;
    /** Geofence spec: "n1,e1:n2,e2:...[:ceilingM]" or absent = disabled. */
    public final String fence;
    /** Synthetic ground targets: "kind:lat,lon[:speed[:heading[:turn]]],..." */
    public final String targets;
    /** Ground-truth HTTP port (0 = disabled). */
    public final int httpPort;
    /** truth HTTP 监听地址（默认 127.0.0.1 保安全；容器部署可设 0.0.0.0 让后端跨容器访问）。 */
    public final String truthBindIp;
    /** RTK 模式（F6）：none=单点(3D_FIX) / fixed=RTK 固定解 / float=RTK 浮点解。 */
    public final String rtkMode;
    // ---- M0b 环境气象参数（FR-01/03/05）----
    /** 环境模型启用开关（--env）。false 时 VirtualDrone.envModel=null，既有行为不变（DFX 4.5）。 */
    public final boolean envEnabled;
    /** 气象场景名（--env-scenario，默认 calm）。 */
    public final String envScenario;
    /** 假数据源伪随机种子（--env-seed，默认 0，确定性可复现 FR-05）。 */
    public final long envSeed;
    /** 风速上限 m/s（--env-wind-max，默认 50）。 */
    public final double envWindMax;
    /** 温度范围 [low, high] °C（--env-temp-range，默认 [-40, 55]）。 */
    public final double[] envTempRange;
    // ---- M2 执行机构参数（FR-01，DFX 4.4 配置可追溯）----
    /** 执行机构启用开关（--actuators）。false 时 VirtualDrone.sprayPump/gripper=null，既有行为不变（DFX 4.5）。 */
    public final boolean actuatorsEnabled;
    /** M4 传感器装配（FR-21 LiDAR / FR-22 IMU）：true = 注入模拟源，REST 端点将不再 404。 */
    public final boolean lidarEnabled;
    public final boolean imuEnabled;
    public final long imuSeed;
    /**
     * M3 障碍物检测上报开关（--obstacle）：true 时 5Hz 发 ObstacleReportMsg(30010)。
     * 默认关闭（既有行为不变）；仅 budget toy/standard（及 emergency-*）装配超声波源，
     * 其它预算下无上报源。2026-12-02 补：此前只有单测能 setObstacleEnabled(true)，
     * CLI 形态无法复现「障碍场景 → 云端审批」链路。
     */
    public final boolean obstacleEnabled;
    /** 药箱容量 L（--spray-capacity，默认 20）。 */
    public final double sprayCapacity;
    /** 最大流量 mL/s（--spray-rate-max，默认 2000）。 */
    public final double sprayRateMax;
    /** 最大负载 kg（--gripper-payload-max，默认 10）。 */
    public final double gripperPayloadMax;
    /** 侧风禁喷阈值 m/s（--spray-crosswind-max，默认 6）。 */
    public final double sprayCrosswindMax;
    // ---- M5 应急 mesh 自愈组网参数（FR-01~30）----
    /** mesh 路由引擎启用开关（--mesh）。false 时 VirtualDrone.meshRouter=null，既有行为不变（DFX 4.5）。 */
    public final boolean meshEnabled;
    /** mesh 路由引擎配置（meshEnabled=true 时由 MeshRouterConfig.parse 解析，否则 defaults）。 */
    public final MeshRouterConfig meshRouterConfig;
    // ---- M7 星-空-地多层级中继参数（FR-5.1~5.5）----
    /** sat-relay 引擎启用开关（--sat-relay）。false 时 VirtualDrone.satRelayEngine=null，既有行为不变（DFX 4.5）。 */
    public final boolean satRelayEnabled;
    /** sat-relay 引擎配置（satRelayEnabled=true 时由 SatRelayConfig.parse 解析，否则 defaults）。 */
    public final SatRelayConfig satRelayConfig;
    // ---- M8 复杂地形适配参数（FR-01~33）----
    /** 地形适配启用开关（--terrain-adapt）。false 时 VirtualDrone.terrainAdapt 相关对象=null，既有行为不变（DFX 4.5）。 */
    public final boolean terrainAdaptEnabled;
    /** 地形网格分辨率 m（--terrain-grid-resolution，默认 100）。 */
    public final double terrainGridResolution;
    // ---- M6 移动基站载荷抽象参数（FR-CT-01~06）----
    /** 基站载荷配置（--celltower 开关 + 子参数）。null 或 enabled=false 时 VirtualDrone.cellTower=null，既有行为不变（DFX 4.5）。 */
    public final io.aerofleet.sim.celltower.CellTowerSimConfig cellTowerConfig;
    // ---- M9 应急任务编排参数（FR-01~33）----
    /** 应急任务编排配置（--orch 开关 + 子参数）。enabled=false 时 VirtualDrone.orchEngine=null，既有行为不变（DFX 4.5）。 */
    public final OrchestrationConfig orchConfig;
    // ---- 丐版模式参数（budget）----
    /** 丐版模式枚举：TOY/STANDARD/ADVANCED/EMERGENCY_TOY/EMERGENCY_STANDARD，null=完整版（既有行为不变 DFX 4.5）。 */
    public final BudgetMode budgetMode;
    /** 灾害应急配置（仅 budgetMode 为 EMERGENCY_TOY/EMERGENCY_STANDARD 时非 null）。 */
    public final EmergencyBudgetConfig emergencyBudgetConfig;
    // ---- C2 RID 远程识别参数（FR-RID）----
    /** RID 启用开关（--rid）。false 时 VirtualDrone.ridBroadcaster=null，既有行为不变（DFX 4.5）。 */
    public final boolean ridEnabled;
    /** RID 广播周期秒（--rid-interval，默认 1.0）。 */
    public final double ridInterval;
    /** 无人机序列号（--serial-no，默认 "UNKNOWN-<sysid>"）。 */
    public final String serialNo;
    /** 操作者注册号（--operator-id，默认空）。 */
    public final String operatorId;
    /** 操作者纬度（--operator-lat，默认 0.0）。 */
    public final double operatorLat;
    /** 操作者经度（--operator-lon，默认 0.0）。 */
    public final double operatorLon;
    /** 无人机类型（--ua-type，1=飞机，默认 1）。 */
    public final int uaType;
    /** 自描述文本（--self-id-desc，默认 "NexusSky drone"）。 */
    public final String selfIdDesc;
    // ---- C5 MAVLink v2 签名参数 ----
    /** 签名密钥（--signing-key，默认空，空则不启用签名）。 */
    public final String signingKey;
    /** 多机密钥文件路径（--signing-key-store，默认空）。 */
    public final String signingKeyStore;
    /** 拒绝未签名帧（--reject-unsigned flag，默认 false）。 */
    public final boolean rejectUnsigned;
    /** 签名是否启用（signingKey 或 signingKeyStore 非空时启用）。 */
    public final boolean signingEnabled;
    // ---- M11 执行级自主参数 ----
    /** 执行级自主开关（--autonomy-exec）。false 时仅播报建议 + DECISION_EVENT，不下发执行动作，既有行为不变（DFX 4.5）。 */
    public final boolean autonomyExecEnabled;
    /** 逐机蜂窝链路质量遥测开关（--cellular-link）。false 时不创建 CellularLinkSimulator、不发 30067 帧，既有行为不变。 */
    public final boolean cellularLinkEnabled;
    // ---- 主动注册参数（应急 mesh 经中继被发现的前提）----
    /** 主动心跳目标（--gcs-host host:port）。非空时除被动学习对端外，额外向该地址发心跳，
     *  让中继学习本机地址（droneAddr），后端 discovery 才能经中继转发到本机。null=仅被动。 */
    public final String gcsHost;

    private SimConfig(int port, int sysid, double lat, double lon, double speed,
                      String name, String scenario, String bindIp, boolean failsafe,
                      String terrain, String fence, String targets, int httpPort,
                      String truthBindIp,
                      String rtkMode,
                      boolean envEnabled, String envScenario, long envSeed,
                      double envWindMax, double[] envTempRange,
                      boolean actuatorsEnabled, double sprayCapacity,
                      double sprayRateMax, double gripperPayloadMax,
                      double sprayCrosswindMax,
                      boolean lidarEnabled, boolean imuEnabled, long imuSeed,
                      boolean obstacleEnabled,
                       boolean meshEnabled, MeshRouterConfig meshRouterConfig,
                        boolean satRelayEnabled, SatRelayConfig satRelayConfig,
                         boolean terrainAdaptEnabled, double terrainGridResolution,
                          io.aerofleet.sim.celltower.CellTowerSimConfig cellTowerConfig,
                          OrchestrationConfig orchConfig,
                           BudgetMode budgetMode,
                           EmergencyBudgetConfig emergencyBudgetConfig,
                           boolean ridEnabled, double ridInterval,
                           String serialNo, String operatorId,
                           double operatorLat, double operatorLon,
                             int uaType, String selfIdDesc,
                             String signingKey, String signingKeyStore, boolean rejectUnsigned,
                             boolean autonomyExecEnabled, boolean cellularLinkEnabled,
                             String gcsHost) {
        this.port = port;
        this.sysid = sysid;
        this.lat = lat;
        this.lon = lon;
        this.speed = speed;
        this.name = name;
        this.scenario = scenario;
        this.bindIp = bindIp;
        this.failsafe = failsafe;
        this.terrain = terrain;
        this.fence = fence;
        this.targets = targets;
        this.httpPort = httpPort;
        this.truthBindIp = truthBindIp;
        this.rtkMode = rtkMode;
        this.envEnabled = envEnabled;
        this.envScenario = envScenario;
        this.envSeed = envSeed;
        this.envWindMax = envWindMax;
        this.envTempRange = envTempRange;
        this.actuatorsEnabled = actuatorsEnabled;
        this.lidarEnabled = lidarEnabled;
        this.imuEnabled = imuEnabled;
        this.imuSeed = imuSeed;
        this.obstacleEnabled = obstacleEnabled;
        this.sprayCapacity = sprayCapacity;
        this.sprayRateMax = sprayRateMax;
        this.gripperPayloadMax = gripperPayloadMax;
        this.sprayCrosswindMax = sprayCrosswindMax;
        this.meshEnabled = meshEnabled;
        this.meshRouterConfig = meshRouterConfig;
        this.satRelayEnabled = satRelayEnabled;
        this.satRelayConfig = satRelayConfig;
        this.terrainAdaptEnabled = terrainAdaptEnabled;
        this.terrainGridResolution = terrainGridResolution;
        this.cellTowerConfig = cellTowerConfig;
        this.orchConfig = orchConfig;
        this.budgetMode = budgetMode;
        this.emergencyBudgetConfig = emergencyBudgetConfig;
        this.ridEnabled = ridEnabled;
        this.ridInterval = ridInterval;
        this.serialNo = serialNo;
        this.operatorId = operatorId;
        this.operatorLat = operatorLat;
        this.operatorLon = operatorLon;
        this.uaType = uaType;
        this.selfIdDesc = selfIdDesc;
        this.signingKey = signingKey;
        this.signingKeyStore = signingKeyStore;
        this.rejectUnsigned = rejectUnsigned;
        this.signingEnabled = (signingKey != null && !signingKey.isEmpty())
                || (signingKeyStore != null && !signingKeyStore.isEmpty());
        this.autonomyExecEnabled = autonomyExecEnabled;
        this.cellularLinkEnabled = cellularLinkEnabled;
        this.gcsHost = gcsHost;
    }

    /** Defaults: Shenzhen University Town area, 8 m/s cruise, port 14540, sysid 1. */
    public static SimConfig defaults() {
        return new SimConfig(14540, 1, 22.5907, 113.9345, 8.0, "AF-SIM-01",
                "none", "0.0.0.0", true, "flat", "off", "none", 0, "127.0.0.1", "none",
                false, "calm", 0, 50, new double[]{-40, 55},
                false, 20.0, 2000.0, 10.0, 6.0,
                false, false, 42L, false,
                false, MeshRouterConfig.defaults(),
                false, SatRelayConfig.defaults(),
                false, 100.0,
                io.aerofleet.sim.celltower.CellTowerSimConfig.defaults(),
                OrchestrationConfig.defaults(),
                null,
                null,
                false, 1.0, "UNKNOWN-1", "", 0.0, 0.0, 1, "NexusSky drone",
                "", "", false, false, false, null);
    }

    /**
     * Parse --key value pairs; unknown keys print usage and fall back to defaults.
     * Supports both "--key=value" and "--key value" forms.
     */
    public static SimConfig parse(String[] args) {
        int port = 14540;
        int sysid = 1;
        double lat = 22.5907;
        double lon = 113.9345;
        double speed = 8.0;
        String name = "AF-SIM-01";
        String scenario = "none";
        String bindIp = "0.0.0.0";
        boolean failsafe = true;
        String terrain = "flat";
        String fence = "off";
        String targets = "none";
        int httpPort = 0;
        String truthBindIp = "127.0.0.1";
        String rtkMode = "none";
        // M0b 环境气象参数默认值（FR-01/03/05）
        boolean envEnabled = false;
        String envScenario = "calm";
        long envSeed = 0;
        double envWindMax = 50;
        double[] envTempRange = new double[]{-40, 55};
        // M2 执行机构参数默认值（FR-01）
        boolean actuatorsEnabled = false;
        double sprayCapacity = 20.0;
        double sprayRateMax = 2000.0;
        double gripperPayloadMax = 10.0;
        double sprayCrosswindMax = 6.0;
        // M4 传感器载荷默认值（FR-21/FR-22）：与 actuators 同为"显式装配"语义，
        // 缺省不注入 ⇒ /api/v1/lidar/data、/api/v1/imu/data 恒 404。
        boolean lidarEnabled = false;
        boolean imuEnabled = false;
        long imuSeed = 42L;
        // M3 障碍物检测上报开关：默认关闭（CLI --obstacle 显式开启）
        boolean obstacleEnabled = false;
        // M5 mesh 路由参数默认值（FR-01）
        boolean meshEnabled = false;
        // mesh 子参数先收集，构造期统一解析
        java.util.List<String> meshArgs = new java.util.ArrayList<>();
        // M7 sat-relay 路由参数默认值（FR-5.1）
        boolean satRelayEnabled = false;
        // sat-relay 子参数先收集，构造期统一解析
        java.util.List<String> satRelayArgs = new java.util.ArrayList<>();
        // M8 地形适配参数默认值（FR-01）
        boolean terrainAdaptEnabled = false;
        double terrainGridResolution = 100.0;
        // M6 移动基站载荷参数默认值（FR-CT-01）
        boolean celltowerEnabled = false;
        String cellTypeStr = "LTE";
        int cellTxPower = 20;
        int cellMaxTerminals = 200;
        int cellFreq = 1;
        double cellSignalThreshold = -80.0;
        double cellHandoverThreshold = -80.0;
        double cellLoadBalanceThreshold = 0.8;
        long cellHeartbeatTimeoutMs = 30_000L;
        // 丐版模式默认值：null = 完整版（既有行为不变，DFX 4.5）
        BudgetMode budgetMode = null;
        // C2 RID 远程识别参数默认值（FR-RID）
        boolean ridEnabled = false;
        double ridInterval = 1.0;
        String serialNo = null;  // null 表示未指定，后续用 "UNKNOWN-" + sysid 填充
        String operatorId = "";
        double operatorLat = 0.0;
        double operatorLon = 0.0;
        int uaType = 1;
        String selfIdDesc = "NexusSky drone";
        // C5 MAVLink v2 签名参数默认值
        String signingKey = "";
        String signingKeyStore = "";
        boolean rejectUnsigned = false;
        // M11 执行级自主默认值（advisory 播报与 DECISION_EVENT 下发不受此开关限制）
        boolean autonomyExecEnabled = false;
        // 逐机蜂窝链路质量遥测（--cellular-link）：默认关闭，既有默认遥测面不变
        boolean cellularLinkEnabled = false;
        String gcsHost = null;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            String key;
            String value;
            int eq = arg.indexOf('=');
            if (arg.startsWith("--") && eq > 2) {
                key = arg.substring(2, eq);
                value = arg.substring(eq + 1);
            } else if (arg.startsWith("--") && BOOLEAN_FLAGS.contains(arg.substring(2))) {
                // 布尔开关：裸写即生效，不吞下一个 token（见 BOOLEAN_FLAGS 注释）
                key = arg.substring(2);
                value = "";
            } else if (arg.startsWith("--") && i + 1 < args.length) {
                key = arg.substring(2);
                value = args[++i];
            } else {
                SimLog.warn(arg.startsWith("--")
                        ? "Flag " + arg + " needs a value; ignored"
                        : "Ignoring unknown argument: " + arg);
                continue;
            }
            // M5 mesh 子参数收集（除 --mesh 开关外，其余 mesh-* 参数透传给 MeshRouterConfig.parse）
            if (key.startsWith("mesh-") || key.equals("cloud-backend")) {
                meshArgs.add("--" + key + "=" + value);
                continue;
            }
            // M7 sat-relay 子参数收集（除 --sat-relay 开关外，其余 sat-* 参数透传给 SatRelayConfig.parse）
            if (key.startsWith("sat-") && !key.equals("sat-relay")) {
                satRelayArgs.add("--" + key + "=" + value);
                continue;
            }
            try {
                switch (key) {
                    case "port" -> port = Integer.parseInt(value);
                    case "sysid" -> sysid = Integer.parseInt(value);
                    case "lat" -> lat = Double.parseDouble(value);
                    case "lon" -> lon = Double.parseDouble(value);
                    case "speed" -> speed = Double.parseDouble(value);
                    case "name" -> name = value;
                    case "scenario" -> scenario = value;
                    case "bind-ip" -> bindIp = value;
                    case "gcs-host" -> gcsHost = value;
                    case "failsafe" -> failsafe = !value.equalsIgnoreCase("off")
                            && !value.equalsIgnoreCase("false");
                    case "terrain" -> terrain = value;
                    case "fence" -> fence = value;
                    case "targets" -> targets = value;
                    case "http-port" -> httpPort = Integer.parseInt(value);
                    case "truth-bind" -> truthBindIp = value;
                    case "rtk" -> {
                        if (!value.equals("none") && !value.equals("fixed") && !value.equals("float")) {
                            // 非法值按格式错误路径处理（WARN + 保留默认），与数值参数同纪律
                            throw new NumberFormatException();
                        }
                        rtkMode = value;
                    }
                    // M0b 环境气象参数（FR-01/03/05）
                    case "env" -> envEnabled = true;
                    case "env-scenario" -> envScenario = value;  // EnvScenario.of 校验在 VirtualDrone 构造期
                    case "env-seed" -> envSeed = Long.parseLong(value);
                    case "env-wind-max" -> envWindMax = Double.parseDouble(value);
                    case "env-temp-range" -> {
                        String[] parts = value.split(":");
                        if (parts.length == 2) {
                            double lo = Double.parseDouble(parts[0]);
                            double hi = Double.parseDouble(parts[1]);
                            // 校验 min < max，违反则告警并交换
                            if (lo > hi) {
                                SimLog.warn("Invalid --env-temp-range: min > max (" + lo + " > " + hi
                                    + "), swapping to " + hi + ":" + lo);
                                double tmp = lo;
                                lo = hi;
                                hi = tmp;
                            }
                            envTempRange = new double[]{lo, hi};
                        } else {
                            SimLog.warn("Invalid --env-temp-range: " + value + " (using default -40:55)");
                        }
                    }
                    // M2 执行机构参数（FR-01，DFX 4.4 配置可追溯）
                    case "actuators" -> actuatorsEnabled = true;
                    // M4 传感器装配（FR-21 LiDAR / FR-22 IMU）：
                    // 与 --actuators 同为显式开关，缺省不注入。
                    case "lidar" -> lidarEnabled = true;
                    case "imu" -> imuEnabled = true;
                    case "imu-seed" -> imuSeed = Long.parseLong(value);
                    case "obstacle" -> obstacleEnabled = true;
                    case "spray-capacity" -> sprayCapacity = Double.parseDouble(value);
                    case "spray-rate-max" -> sprayRateMax = Double.parseDouble(value);
                    case "gripper-payload-max" -> gripperPayloadMax = Double.parseDouble(value);
                    case "spray-crosswind-max" -> sprayCrosswindMax = Double.parseDouble(value);
                    // M5 mesh 路由参数（FR-01，DFX 4.4 配置可追溯）
                    case "mesh" -> meshEnabled = true;
                    // M7 sat-relay 路由参数（FR-5.1，DFX 4.4 配置可追溯）
                    case "sat-relay" -> satRelayEnabled = true;
                    // M8 地形适配参数（FR-01，DFX 4.4 配置可追溯）
                    case "terrain-adapt" -> terrainAdaptEnabled = true;
                    case "terrain-grid-resolution" -> terrainGridResolution = Double.parseDouble(value);
                    // M6 移动基站载荷参数（FR-CT-01，DFX 4.4 配置可追溯）
                    case "celltower" -> celltowerEnabled = true;
                    case "cell-type" -> cellTypeStr = value;
                    case "cell-tx-power" -> cellTxPower = Integer.parseInt(value);
                    case "cell-max-terminals" -> cellMaxTerminals = Integer.parseInt(value);
                    case "cell-freq" -> cellFreq = Integer.parseInt(value);
                    case "cell-signal-threshold" -> cellSignalThreshold = Double.parseDouble(value);
                    case "cell-handover-threshold" -> cellHandoverThreshold = Double.parseDouble(value);
                    case "cell-load-balance-threshold" -> cellLoadBalanceThreshold = Double.parseDouble(value);
                    case "cell-heartbeat-timeout-ms" -> cellHeartbeatTimeoutMs = Long.parseLong(value);
                    // 丐版模式参数（budget，DFX 4.4 配置可追溯）
                    case "budget" -> {
                        BudgetMode parsed = BudgetMode.fromCliValue(value);
                        if (parsed != null) {
                            budgetMode = parsed;
                        } else {
                            SimLog.warn("Invalid --budget: " + value
                                + " (expected toy|standard|advanced|emergency-toy|emergency-standard, ignoring)");
                        }
                    }
                    // C2 RID 远程识别参数（FR-RID，DFX 4.4 配置可追溯）
                    case "rid" -> ridEnabled = true;
                    case "rid-interval" -> ridInterval = Double.parseDouble(value);
                    case "serial-no" -> serialNo = value;
                    case "operator-id" -> operatorId = value;
                    case "operator-lat" -> operatorLat = Double.parseDouble(value);
                    case "operator-lon" -> operatorLon = Double.parseDouble(value);
                    case "ua-type" -> uaType = Integer.parseInt(value);
                    case "self-id-desc" -> selfIdDesc = value;
                    // C5 MAVLink v2 签名参数
                    case "signing-key" -> signingKey = value;
                    case "signing-key-store" -> signingKeyStore = value;
                    case "reject-unsigned" -> rejectUnsigned = true;
                    case "autonomy-exec" -> autonomyExecEnabled = true;
                    case "cellular-link" -> cellularLinkEnabled = true;
                    default -> {
                        SimLog.warn("Unknown option --" + key);
                        printUsage();
                    }
                }
            } catch (NumberFormatException e) {
                SimLog.warn("Invalid value for --" + key + ": " + value + " (using default)");
            }
        }
        if (speed <= 0) {
            SimLog.warn("Speed must be positive, using default 8.0 m/s");
            speed = 8.0;
        }
        if (sysid <= 0 || sysid > 255) {
            SimLog.warn("Sysid out of range 1..255, using default 1");
            sysid = 1;
        }
        // FR-07 异常场景：药箱容量非法 → 警告 + 默认 20L
        if (sprayCapacity <= 0) {
            SimLog.warn("spray-capacity must be positive, using default 20.0 L");
            sprayCapacity = 20.0;
        }
        if (sprayRateMax <= 0) {
            SimLog.warn("spray-rate-max must be positive, using default 2000.0 mL/s");
            sprayRateMax = 2000.0;
        }
        if (gripperPayloadMax <= 0) {
            SimLog.warn("gripper-payload-max must be positive, using default 10.0 kg");
            gripperPayloadMax = 10.0;
        }
        // M5 mesh 配置解析（meshEnabled=true 时解析子参数，否则 defaults）
        MeshRouterConfig meshRouterConfig = meshEnabled
                ? MeshRouterConfig.parse(meshArgs.toArray(new String[0]))
                : MeshRouterConfig.defaults();
        // M7 sat-relay 配置解析（satRelayEnabled=true 时解析子参数，否则 defaults）
        SatRelayConfig satRelayConfig = satRelayEnabled
                ? SatRelayConfig.parse(satRelayArgs.toArray(new String[0]))
                : SatRelayConfig.defaults();
        // 灾害应急配置：仅 EMERGENCY_TOY/EMERGENCY_STANDARD 时创建，否则 null
        EmergencyBudgetConfig emergencyBudgetConfig = EmergencyBudgetConfig.forMode(budgetMode);
        // RID serialNo 默认值：用户未指定 --serial-no 时，使用 "UNKNOWN-" + sysid
        if (serialNo == null) {
            serialNo = "UNKNOWN-" + sysid;
        }
        return new SimConfig(port, sysid, lat, lon, speed, name, scenario, bindIp,
                failsafe, terrain, fence, targets, httpPort, truthBindIp,
                rtkMode,
                envEnabled, envScenario, envSeed, envWindMax, envTempRange,
                actuatorsEnabled, sprayCapacity, sprayRateMax, gripperPayloadMax,
                sprayCrosswindMax,
                lidarEnabled, imuEnabled, imuSeed, obstacleEnabled,
                meshEnabled, meshRouterConfig,
                satRelayEnabled, satRelayConfig,
                terrainAdaptEnabled, terrainGridResolution,
                io.aerofleet.sim.celltower.CellTowerSimConfig.of(
                        celltowerEnabled, cellTypeStr, cellTxPower, cellMaxTerminals, cellFreq,
                        cellSignalThreshold, cellHandoverThreshold,
                        cellLoadBalanceThreshold, cellHeartbeatTimeoutMs),
                OrchestrationConfig.defaults(),
                budgetMode,
                emergencyBudgetConfig,
                ridEnabled, ridInterval, serialNo, operatorId,
                operatorLat, operatorLon, uaType, selfIdDesc,
                signingKey, signingKeyStore, rejectUnsigned, autonomyExecEnabled,
                cellularLinkEnabled, gcsHost);
    }

    public static void printUsage() {
        log.info("[sim] usage: drone-sim [--port N] [--sysid N] [--lat D] [--lon D]"
                + " [--speed M] [--name STR] [--scenario SPEC] [--bind-ip IP]"
                + " [--failsafe on|off] [--terrain SPEC] [--fence SPEC]"
                + " [--targets SPEC] [--http-port N]");
        log.info("[sim]   --port     UDP bind port (default 14540)");
        log.info("[sim]   --sysid   MAVLink system id (default 1)");
        log.info("[sim]   --lat      start latitude (default 22.5907)");
        log.info("[sim]   --lon      start longitude (default 113.9345)");
        log.info("[sim]   --speed    cruise speed m/s (default 8.0)");
        log.info("[sim]   --name     vehicle model name (default AF-SIM-01)");
        log.info("[sim]   --bind-ip  local bind IP, e.g. 127.0.0.2 = own segment");
        log.info("[sim]   --failsafe autopilot failsafe layer, off for A/B tests");
        log.info("[sim]   --terrain  hill:northM:eastM:radiusM:heightM comma-joined");
        log.info("[sim]   --fence    n,e:n,e:...[:ceilingM] polygon around home");
        log.info("[sim]   --targets  kind:lat,lon[:speed[:heading[:turn]]],...");
        log.info("[sim]              kinds: vehicle | pedestrian | static");
        log.info("[sim]   --http-port ground-truth HTTP port (e.g. 18080)");
        log.info("[sim]   --scenario fault spec: kind:offsetSec[:durationSec[:param]]");
        log.info("[sim]              kinds (comma-joinable): gps-loss, link-loss,");
        log.info("[sim]              battery-fault, wind, gps-noise, imu-bias,");
        log.info("[sim]              baro-drift, mag-interference");
        log.info("[sim]              e.g. --scenario gps-loss:30:20,wind:0:9999:6");
        log.info("[sim]   --env            enable environment meteorology model (default off)");
        log.info("[sim]   --env-scenario   {} (default calm)", EnvScenario.names());
        log.info("[sim]   --env-seed       pseudo-random seed for deterministic env (default 0)");
        log.info("[sim]   --env-wind-max   wind speed cap m/s (default 50)");
        log.info("[sim]   --env-temp-range low:high °C (default -40:55)");
        log.info("[sim]   --actuators            enable actuator layer: SprayPump + Gripper (default off)");
        log.info("[sim]   --spray-capacity       spray tank capacity L (default 20)");
        log.info("[sim]   --spray-rate-max       max spray rate mL/s (default 2000)");
        log.info("[sim]   --gripper-payload-max  max gripper payload kg (default 10)");
        log.info("[sim]   --spray-crosswind-max  crosswind no-spray threshold m/s (default 6)");
        log.info("[sim]   --lidar                inject SimulatedLiDARSource -> LIDAR_DATA 1Hz (default off)");
        log.info("[sim]   --imu                  inject SimulatedImuSource -> IMU_DATA 10Hz (default off)");
        log.info("[sim]   --imu-seed N           IMU noise seed (default 42)");
        log.info("[sim]   --obstacle             enable M3 obstacle detection reports (default off; needs budget toy/standard)");
        log.info("[sim]   --mesh                  enable mesh routing engine (default off)");
        log.info("[sim]   --mesh-hello-ms         HELLO broadcast interval ms (default 1000)");
        log.info("[sim]   --mesh-neighbor-timeout-ms  neighbor timeout ms (default 5000)");
        log.info("[sim]   --mesh-route-lifetime-ms    route lifetime ms (default 10000)");
        log.info("[sim]   --mesh-max-hops         max hops (default 15)");
        log.info("[sim]   --mesh-metric-w1        metric weight W1 hopCount (default 1.0)");
        log.info("[sim]   --mesh-metric-w2        metric weight W2 RSSI (default 0.5)");
        log.info("[sim]   --mesh-metric-w3        metric weight W3 delay (default 0.1)");
        log.info("[sim]   --mesh-reeval-threshold metric reeval threshold (default 0.5)");
        log.info("[sim]   --mesh-report-ms        topology report interval ms (default 2000)");
        log.info("[sim]   --mesh-group            mesh multicast group host:port (default 239.0.0.1:14550)");
        log.info("[sim]   --cloud-backend         cloud backend host:port for topology reports");
        log.info("[sim]   --sat-relay                  enable sat-relay multi-layer engine (default off)");
        log.info("[sim]   --sat-elevation-threshold    visibility elevation threshold deg (default 10)");
        log.info("[sim]   --sat-hysteresis-ms          degradation hysteresis threshold ms (default 5000)");
        log.info("[sim]   --sat-strategy               routing strategy NEAR_FIRST/DELAY_OPTIMAL/BANDWIDTH_OPTIMAL/RELIABILITY_OPTIMAL");
        log.info("[sim]   --sat-constellation-size     LEO constellation size 10-100 (default 24)");
        log.info("[sim]   --sat-orbit-altitude         orbit altitude km 300-1200 (default 550)");
        log.info("[sim]   --sat-inclination            orbit inclination deg 0-180 (default 53)");
        log.info("[sim]   --sat-window-scan-step-ms    visibility window scan step ms (default 60000)");
        log.info("[sim]   --sat-link-report-ms         sat link status report interval ms (default 2000)");
        log.info("[sim]   --sat-pass-horizon-ms        pass schedule horizon ms (default 86400000)");
        log.info("[sim]   --celltower                     enable cell tower payload (default off)");
        log.info("[sim]   --cell-type                     LTE/WIFI/LORA (default LTE)");
        log.info("[sim]   --cell-tx-power                 tx power dBm (default 20)");
        log.info("[sim]   --cell-max-terminals            max concurrent terminals (default 200)");
        log.info("[sim]   --cell-freq                     frequency channel (default 1)");
        log.info("[sim]   --cell-signal-threshold         access signal threshold dBm (default -80)");
        log.info("[sim]   --cell-handover-threshold       handover threshold dBm (default -80)");
        log.info("[sim]   --cell-load-balance-threshold   load balance threshold (default 0.8)");
        log.info("[sim]   --cell-heartbeat-timeout-ms     heartbeat timeout ms (default 30000)");
        log.info("[sim]   --budget              budget mode: toy|standard|advanced|emergency-toy|emergency-standard (default off = full)");
        log.info("[sim]              toy=ultrasonic+WiFi only, standard=GPS+ToF+LoRa, advanced=all sensors");
        log.info("[sim]              emergency-toy=~74yuan WiFi ESP-NOW+ultrasonic+LED+buzzer (disaster rescue)");
        log.info("[sim]              emergency-standard=~429yuan LoRa Mesh+ToF+GPS+AMG8833+LED+buzzer (disaster rescue)");
        log.info("[sim]   --rid              enable Remote ID broadcast (default off)");
        log.info("[sim]   --rid-interval     RID broadcast interval seconds (default 1.0)");
        log.info("[sim]   --serial-no        drone serial number (default UNKNOWN-<sysid>)");
        log.info("[sim]   --operator-id      operator registration ID (default empty)");
        log.info("[sim]   --operator-lat     operator latitude (default 0.0)");
        log.info("[sim]   --operator-lon     operator longitude (default 0.0)");
        log.info("[sim]   --ua-type          UA type 1=airplane (default 1)");
        log.info("[sim]   --self-id-desc     self-description text (default \"NexusSky drone\")");
        log.info("[sim]   --signing-key      MAVLink v2 signing secret key (default empty = disabled)");
        log.info("[sim]   --signing-key-store path to multi-key JSON file for multi-drone signing");
        log.info("[sim]   --reject-unsigned  reject unsigned frames when signing is enabled (flag)");
        log.info("[sim]   --autonomy-exec    enable execution-level autonomy: RTL/avoid-speed-cap (default off; advisory + DECISION_EVENT always on)");
        log.info("[sim]   --cellular-link    emit per-drone CELLULAR_LINK_STATUS(30067) telemetry at 1Hz, simFlag=1 (default off)");
        log.info("[sim]   --gcs-host       actively send heartbeat to host:port (e.g. relay 127.0.0.1:14543) so a relay can learn this drone address; default empty = passive only");
    }

    /**
     * 从当前字段构造 {@link RidConfig} record。
     * <p>
     * 当 ridEnabled=false 时，仍返回一个 enabled=false 的 RidConfig，
     * 调用方可据此判断是否创建 RID 广播器。
     * </p>
     *
     * @return 包含当前 RID 参数的 RidConfig record
     */
    public RidConfig ridConfig() {
        return new RidConfig(ridEnabled, ridInterval, serialNo, operatorId,
                operatorLat, operatorLon, uaType, selfIdDesc, true);
    }
}
