package io.aerofleet.sim;

import io.aerofleet.mavlink.MavlinkFrame;
import io.aerofleet.mavlink.enums.MavEnums;
import io.aerofleet.mavlink.messages.AdaptivePathMsg;
import io.aerofleet.mavlink.enums.AdjustmentReason;
import io.aerofleet.mavlink.messages.Attitude;
import io.aerofleet.mavlink.messages.CommandAck;
import io.aerofleet.mavlink.messages.CommandInt;
import io.aerofleet.mavlink.messages.CommandLong;
import io.aerofleet.mavlink.messages.DecisionEventMsg;
import io.aerofleet.mavlink.messages.GlobalPositionInt;
import io.aerofleet.mavlink.messages.GpsRawInt;
import io.aerofleet.mavlink.messages.Heartbeat;
import io.aerofleet.mavlink.messages.HomePosition;
import io.aerofleet.mavlink.messages.LedControlMsg;
import io.aerofleet.mavlink.messages.MavlinkMessage;
import io.aerofleet.mavlink.messages.MissionAckMsg;
import io.aerofleet.mavlink.messages.MissionCountMsg;
import io.aerofleet.mavlink.messages.MissionCurrent;
import io.aerofleet.mavlink.messages.MissionItemInt;
import io.aerofleet.mavlink.messages.MissionRequestInt;
import io.aerofleet.mavlink.messages.MissionRequestList;
import io.aerofleet.mavlink.messages.ManualControl;
import io.aerofleet.mavlink.messages.Statustext;
import io.aerofleet.mavlink.messages.RadioStatus;
import io.aerofleet.mavlink.messages.SysStatus;
import io.aerofleet.mavlink.messages.SystemTimeMsg;
import io.aerofleet.mavlink.messages.VfrHud;
import io.aerofleet.mavlink.transport.UdpMavlinkTransport;
import io.aerofleet.mavlink.messages.EnvironmentStatus;
import io.aerofleet.mavlink.messages.PayloadEnvStatus;
import io.aerofleet.mavlink.messages.ThermalDataMsg;
import io.aerofleet.mavlink.messages.ThermalHotspotMsg;
import io.aerofleet.mavlink.messages.ObstacleReportMsg;
import io.aerofleet.mavlink.messages.RadarScanMsg;
import io.aerofleet.mavlink.messages.RadarTargetMsg;
import io.aerofleet.mavlink.messages.RotorTelemetryMsg;
import io.aerofleet.mavlink.messages.LidarDataMsg;
import io.aerofleet.mavlink.messages.ImuDataMsg;
import io.aerofleet.mavlink.messages.MeshHeartbeatMsg;
import io.aerofleet.mavlink.messages.MeshRouteRequestMsg;
import io.aerofleet.mavlink.messages.MeshRouteReplyMsg;
import io.aerofleet.mavlink.messages.MeshRouteErrorMsg;
import io.aerofleet.mavlink.messages.MeshPayloadMsg;
import io.aerofleet.mavlink.enums.ScanMode;
import io.aerofleet.mavlink.security.MavlinkSigner;
import io.aerofleet.mavlink.security.SigningKeyManager;
import io.aerofleet.mavlink.security.TimestampTracker;
import io.aerofleet.mavlink.messages.AutopilotVersion;
import io.aerofleet.mavlink.messages.ExtendedSysState;
import io.aerofleet.orch.BudgetMode;
import io.aerofleet.orch.OrchestrationEngine;
import io.aerofleet.sim.ai.AdaptivePathResult;
import io.aerofleet.sim.ai.AdaptivePathStrategy;
import io.aerofleet.sim.ai.FusedDecision;
import io.aerofleet.sim.mesh.MeshRouter;
import io.aerofleet.sim.rid.RidBroadcaster;
import io.aerofleet.sim.rid.RidConfig;
import io.aerofleet.sim.satrelay.SatRelayEngine;

import java.io.IOException;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The virtual drone: wires UDP MAVLink transport, Mission Protocol server logic,
 * COMMAND_LONG handling, and the 20 Hz physics/telemetry tick loop together.
 *
 * Frame listeners run on the transport receive thread; the tick loop runs on a
 * scheduler thread. Shared state is guarded by the intrinsic lock of this object.
 */
public final class VirtualDrone implements AutoCloseable {

    public static final int COMPONENT_ID = 1;      // MAV_COMP_ID_AUTOPILOT
    public static final long TICK_MS = 50;          // 20 Hz
    public static final int GCS_SYSID = 255;        // MAV_SYSTEM_GCS
    /** 默认无人机质量（kg，气动模型用）。 */
    private static final double DRONE_MASS_KG = 1.5;

    /**
     * 遥感载荷设备环境读数（PAYLOAD_ENV_STATUS，计费第 7 刀）风阻估算常量
     * （口径 A：机载按 0.5·ρ·v²·Cd·A 计算后上报，后端只 ingest+persist+aggregate）。
     * Cd / A 为默认值，待产品口径确认（见 docs/payload-env-source-proposal.md §4）。
     */
    private static final double AIR_DENSITY_KG_M3 = 1.225;      // ρ 海平面标准空气密度 kg/m³
    private static final double PAYLOAD_DRAG_CD = 1.0;          // 阻力系数
    private static final double PAYLOAD_FRONTAL_AREA_M2 = 0.5;  // 迎风面积 m²
    private static final double DEVICE_SELF_HEAT_C = 8.0;       // 设备自热相对环境气温的温升 ℃

    private final SimConfig config;
    private final UdpMavlinkTransport transport;
    private final MissionStore missions;
    private final DronePhysics physics;
    private final ScheduledExecutorService scheduler;
    private final AtomicInteger frameSeq = new AtomicInteger(0);
    private final long bootUnixMs = System.currentTimeMillis();
    /**
     * 最近一次收到 {@code GPS_RTCM_DATA}(#233) 的时刻（毫秒）；0 表示从未收到。
     * <p>
     * 由 NTRIP caster 或本地基站经 {@code GpsRtcmData} 注入差分改正数时更新。
     * 2026-10-26 起（GAPS §十.10-1 裁决为「上界语义」）它**直接决定**
     * {@link #rtkFixType()}：{@code --rtk} 只声明能力上界，5/6 只有在
     * 新鲜度窗口内真的收到过改正数时才上报——NTRIP 断链会掉回 3D_FIX，
     * 「配置成 fixed」不再等于「界面显示厘米级」。
     */
    private volatile long lastRtcmAtMs = 0;
    /** 累计收到的 RTCM 字节数（排障用）。 */
    private volatile long rtcmBytes = 0;
    /**
     * RTK 改正数新鲜度窗口（毫秒）：超过它没收到 {@code GPS_RTCM_DATA}，
     * fix_type 就降回 3D_FIX（上界语义）。默认 5s（RTK 差分流典型 1Hz），
     * 单测/e2e 用 {@code -Daerofleet.sim.rtcm-fresh-window-ms=50} 把窗口压短。
     */
    private final long rtcmFreshWindowMs = Long.getLong(
            "aerofleet.sim.rtcm-fresh-window-ms", 5_000L);
    /** Fault-injection controller (inert when --scenario none). */
    private final ScenarioController scenario;
    /** Autopilot failsafe layer (link loss / battery crit / GPS loss). */
    private final FailsafeController failsafe;
    /** Analytic terrain (flat world when --terrain absent). */
    private final TerrainModel terrain;
    /** RF link geometry (E1): RSSI vs distance + terrain occlusion. */
    private final RadioEnvironment radio;
    /** Geofence polygon + ceiling (disabled when --fence absent). */
    private final GeoFence fence;
    /** Synthetic ground-target world (empty when --targets absent). */
    private final TargetSimulator groundTargets;
    /** Ground-truth HTTP sidecar (null when --http-port absent). */
    private final TargetStateServer truthServer;
    /** Mapping camera + gimbal (P3 imaging chain). */
    private final CameraModel camera = CameraModel.defaultMappingCamera();
    /** Recent shot metadata ring (served over the truth HTTP). */
    private final java.util.ArrayDeque<CameraModel.Shot> shots = new java.util.ArrayDeque<>();
    private static final int MAX_SHOTS = 50;
    /** Rendered JPEG bytes per frameSeq (E2: real image payload). */
    private final java.util.Map<Long, byte[]> shotJpegs = new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_JPEGS = 50;
    /** Set once when the GPS-loss event fires, cleared on recovery. */
    private boolean gpsLossAnnounced = false;
    /** Epoch ms of the last received GCS packet (drives the datalink failsafe). */
    private volatile long lastGcsRxMs = 0;
    /** 灯光状态（FR-12）：volatile 保证接收线程写与 tick 线程读可见性。 */
    private volatile LedState ledState = LedState.off();
    /**
     * 环境气象模型（M0b，FR-01~34）：null 当 !config.envEnabled（既有行为不变，DFX 4.5）。
     * 由构造器创建，tickOnce 每 tick 调 evolve + 风注入 + 温度因子 + 告警，1Hz 调 sendEnvironmentStatus。
     */
    private final EnvironmentModel envModel;
    /** 环境模型启用标志（config.envEnabled 的快照，避免 tickOnce 每次读 config）。 */
    private final boolean envEnabled;
    /**
     * P2-2: 复用的风向量数组，避免 tickOnce 每 tick 分配 new double[2]。
     * tickOnce 在 synchronized(this) 内由 tick 线程独占访问，无需额外同步。
     */
    private final double[] reusableScenarioWind = new double[2];
    private final double[] reusableEnvWind = new double[2];
    /**
     * M3 感知成像增强数据源（FR-04/FR-12/FR-14）：null 表示未注入，不产生感知上报（DFX 4.5）。
     * 由 setter 注入（供 e2e 脚本/配置注入），tickOnce 5Hz 分频调用 obstacleDetector.detect()。
     */
    private DepthSource depthSource = null;
    private ObstacleDetector obstacleDetector = null;
    /** 避障启用标志（volatile 保证接收线程写与 tick 线程读可见性）。 */
    private volatile boolean obstacleEnabled = false;
    /**
     * M11 执行级接线：门控执行（--autonomy-exec 开启 + failsafe 空闲 +
     * ARMED/MISSION 才动作；RTL/EMERGENCY_LAND→RTL 程序、AVOID→避障限速、
     * ADAPT_PATH→自适应航线改写）。仲裁规则见 {@link AutonomyExecutor}。
     */
    private final AutonomyExecutor autonomyExecutor = new AutonomyExecutor(new AutonomyFlightControl());
    /**
     * M11 自适应航线策略（2026-10-04 执行级接线）：ADAPT_PATH 决策沿触发时对
     * 剩余任务航段跑 {@link AdaptivePathStrategy#adaptPath}。旧接口
     * {@code evaluate} 仍由 DecisionEngine 经 advisory 链路间接调用。
     */
    private final AdaptivePathStrategy adaptivePath = new AdaptivePathStrategy();
    /** ADAPT_PATH 执行级的最小转弯半径（Dubins 圆弧半径，米）。 */
    private static final double ADAPT_TURN_RADIUS_M = 30.0;
    /**
     * M11 自主决策接线：1Hz 组装态势快照喂给 {@link AutonomyAdvisor}，
     * 变化沿经 STATUSTEXT 下发<b>建议</b>，同一变化沿回调
     * {@link #onFusedDecision} 下发 DECISION_EVENT(30051) 并交执行级门控
     * （执行级不抢 FailsafeController 的杆，仲裁见 {@link AutonomyExecutor}）。
     */
    private final AutonomyAdvisor autonomyAdvisor =
            new AutonomyAdvisor(this::pushStatus, this::onFusedDecision);
    /**
     * M12 边缘推理接线（2026-10-04）：EKF 传感器融合 + 视频分析两条<b>被动观测</b>
     * 链路，由 telemetryRates 每 tick 驱动，输出 SENSOR_FUSION_DATA(30054) 与
     * EDGE_TASK_STATUS(30053)。默认常开（不驱动飞控动作，与雷达/IMU 遥测同级），
     * 诚实性边界见 {@link EdgeInferenceRunner}。
     */
    private final EdgeInferenceRunner edgeInference = new EdgeInferenceRunner(new EdgeHostImpl());
    /**
     * M4 硬件抽象数据源（FR-01/FR-07/FR-12/FR-15）：null 表示未注入，不产生硬件上报（DFX 4.5）。
     * 由 setter 注入（供 e2e 脚本/配置注入），tickOnce 按各自频率分频调用。
     */
    // volatile 保证 setter 线程写与 tickOnce 线程读的可见性（M4 代码审查 #1）
    private volatile PhasedArrayRadar radar = null;
    private volatile RadarScanConfig radarConfig = null;
    private volatile RotorAerodynamics rotorAero = null;
    private volatile RotorConfig rotorConfig = null;
    private volatile LiDARSource lidarSource = null;
    private volatile ImuSource imuSource = null;
    /** 热成像数据源（FR-04）：null 表示未注入，不产生热成像上报（DFX 4.5）。 */
    private volatile ThermalSource thermalSource = null;
    /** 丐版模式快照（config.budgetMode）：null=完整版，TOY/STANDARD/ADVANCED/EMERGENCY_TOY/EMERGENCY_STANDARD=降级模式。 */
    private final BudgetMode budgetMode;
    /**
     * 丐版超声波传感器（budget toy/standard 模式自动实例化，null 表示未启用）。
     * 作为 {@link DepthSource} 的丐版实现，驱动 {@link #obstacleDetector} 避障。
     */
    private final UltrasonicSource ultrasonicSource;
    /**
     * 丐版红外阵列热源（budget toy/standard 模式自动实例化，null 表示未启用）。
     * 作为 {@link ThermalSource} 的丐版实现，替代高端热成像相机。
     */
    private final BudgetThermalSource budgetThermalSource;
    /**
     * 丐版光流定位数据源（budget toy 模式自动实例化，null 表示未启用）。
     * 用于无 GPS 环境下的位置估计，替代 LiDAR 定位。
     */
    private final OpticalFlowSource opticalFlowSource;
    /** 雷达启用标志（volatile 保证接收线程写与 tick 线程读可见性）。 */
    private volatile boolean radarEnabled = false;
    /**
     * 物理模型切换（FR-10/FR-37）："kinematics"=运动学（默认，既有行为不变），
     * "aero"=气动模型。volatile 保证接收线程写与 tick 线程读可见性。
     */
    private volatile String physicsModel = "kinematics";
    /**
     * M4 代码审查 #8：最近一次气动计算结果缓存。
     * tickOnce 物理模型切换块调 rotorAero.compute() 后存于此，
     * sendRotorTelemetry 5Hz 复用此缓存而非重新计算。volatile 保证 tick 线程写与遥测线程读可见性。
     */
    private volatile RotorAerodynamics.RotorAeroResult lastAeroResult = null;
    /** 雷达扫描分频计数器（按 scanPeriodMs 周期触发）。 */
    private long lastRadarScanMs = 0;
    /**
     * M2 喷洒泵（FR-07~FR-11/FR-16~FR-18）：null 当 !config.actuatorsEnabled（既有行为不变，DFX 4.5）。
     * 由构造器创建，tickOnce 每 tick 调 sprayPump.tick(dt)，2Hz 调 sendSprayStatus()。
     */
    private final SprayPump sprayPump;
    /**
     * M2 抛投器（FR-19~FR-21）：null 当 !config.actuatorsEnabled（既有行为不变，DFX 4.5）。
     * 由构造器创建，tickOnce 每 tick 调 gripper.tick(dt)，1Hz 调 sendPayloadStatus()。
     */
    private final Gripper gripper;
    /** 执行机构启用标志（config.actuatorsEnabled 的快照，避免 tickOnce 每次读 config）。 */
    private final boolean actuatorsEnabled;
    /** 药量低告警去重（FR-09，warning/critical 各触发一次）。 */
    private boolean sprayLowWarned = false;
    private boolean sprayLowCriticalWarned = false;
    /** 侧风禁喷告警去重（FR-17，触发一次后等恢复后重新去重）。 */
    private boolean crosswindWarned = false;
    /**
     * M5 应急 mesh 路由引擎（FR-01~30）：null 当 !config.meshEnabled（既有行为不变，DFX 4.5）。
     * 由构造器创建，tickOnce 每 tick 调 meshRouter.tick()，在 onFrame 中分发 mesh 消息。
     */
    private final MeshRouter meshRouter;
    /** mesh 路由启用标志（config.meshEnabled 的快照，避免 tickOnce 每次读 config）。 */
    private final boolean meshEnabled;
    /**
     * M7 星-空-地多层级中继引擎（FR-5.1~5.5）：null 当 !config.satRelayEnabled（既有行为不变，DFX 4.5）。
     * 由构造器创建，tickOnce 每 tick 调 satRelayEngine.tick()，产出 30039/30040/30041 消息。
     */
    private final SatRelayEngine satRelayEngine;
    /** sat-relay 引擎启用标志（config.satRelayEnabled 的快照，避免 tickOnce 每次读 config）。 */
    private final boolean satRelayEnabled;
    /**
     * M8 复杂地形适配引擎（FR-01~33）：null 当 !config.terrainAdaptEnabled（既有行为不变，DFX 4.5）。
     * 由构造器创建，terrainGrid 可由外部建图后注入。
     */
    private final io.aerofleet.sim.terrain.TerrainGrid terrainGrid;
    private final io.aerofleet.sim.terrain.EnhancedRadioEnvironment enhancedRadio;
    private final io.aerofleet.sim.terrain.FlightConstraintChecker flightConstraintChecker;
    private final io.aerofleet.sim.terrain.TerrainChangeMonitor terrainChangeMonitor;
    /** 地形适配启用标志（config.terrainAdaptEnabled 的快照）。 */
    private final boolean terrainAdaptEnabled;
    /**
     * M6 移动基站载荷（FR-CT-01~06）：null 当 !config.cellTowerConfig.enabled（既有行为不变，DFX 4.5）。
     * 由构造器创建，tickOnce 每 tick 调 cellTower.tick()，1Hz 调 sendCellTowerStatus()。
     */
    private final io.aerofleet.sim.celltower.CellTowerPayload cellTower;
    /** 基站载荷启用标志（config.cellTowerConfig.enabled 的快照）。 */
    private final boolean celltowerEnabled;
    /** 基站状态广播分频时间戳。 */
    private volatile long lastCellTowerStatusMs = 0;
    /**
     * M9 应急任务编排引擎（FR-01~33）：null 当 !config.orchConfig.enabled（既有行为不变，DFX 4.5）。
     * 由构造器创建，tickOnce 每 tick 调 orchEngine.tick() 驱动持续服务阶段。
     * 集成接口传 null，表示 M5-M8 模块未直接连接，实际集成通过 Cloud API 和 MAVLink 消息完成。
     */
    private OrchestrationEngine orchEngine;

    /**
     * C2 RID 远程识别广播器（FR-RID）：null 当 !config.ridEnabled（既有行为不变，DFX 4.5）。
     * 由构造器创建并 start，tickOnce 每 tick 调 updateTelemetry() 传入当前遥测数据。
     */
    private RidBroadcaster ridBroadcaster;
    /** RID 启用标志（config.ridEnabled 的快照，避免 tickOnce 每次读 config）。 */
    private final boolean ridEnabled;

    /**
     * C5 MAVLink v2 签名组件：signingEnabled=false 时 signer=null，既有行为不变（DFX 4.5）。
     * signer 用于遥测发送附加签名、命令接收验证签名。
     */
    private final MavlinkSigner signer;
    /** 签名密钥管理器：单机模式或多机模式（--signing-key-store）。 */
    private final SigningKeyManager keyManager;
    /** 时间戳跟踪器：防止重放攻击（签名启用时使用）。 */
    private final TimestampTracker timestampTracker;
    /** 签名启用标志（config.signingEnabled 的快照）。 */
    private final boolean signingEnabled;

    // guarded-by-this flight state
    private FlightState state = FlightState.INIT;
    private String lastStatus = null;
    private double holdSecondsLeft = 0;
    private int currentSeq = 0;                    // mission item being flown
    private int lastAnnouncedSeq = -1;
    private boolean missionNotifiedComplete = false;
    private boolean batteryWarned = false;

    public VirtualDrone(SimConfig config) throws IOException {
        this.uploadSessionTimeoutMs = Long.getLong(
                "aerofleet.sim.upload-session-timeout-ms", DEFAULT_UPLOAD_SESSION_TIMEOUT_MS);
        this.config = config;
        this.activeGcsAddr = parseActiveGcsAddr(config.gcsHost);
        this.transport = new UdpMavlinkTransport(config.bindIp, config.port);
        this.missions = new MissionStore(config.sysid);
        this.physics = new DronePhysics(config.lat, config.lon, 0.0, config.speed);
        this.scenario = new ScenarioController(config.scenario);
        this.failsafe = config.failsafe
                ? FailsafeController.defaults(bootUnixMs)
                : new FailsafeController(false, 0, 0, bootUnixMs);
        this.terrain = TerrainModel.parse(config.terrain);
        this.fence = GeoFence.parse(config.fence);
        // RF link geometry (E1): GCS mast at home, 1.5 m antenna. RSSI is
        // range-correct and terrain-shadowed; reported via RADIO_STATUS.
        this.radio = new RadioEnvironment(this.terrain, 0, 0, 1.5);
        this.groundTargets = TargetSimulator.parse(config.lat, config.lon, config.targets);
        this.truthPort = config.httpPort;
        if (config.httpPort > 0) {
            this.truthServer = new TargetStateServer(groundTargets, config.httpPort,
                    () -> {
                        // Snapshot under the same lock the tick loop uses.
                        synchronized (this) {
                            return new java.util.ArrayList<>(shots);
                        }
                    },
                    this::currentRssiDbm,
                    shotJpegs::get,
                    config.truthBindIp);
            try {
                this.truthServer.start();
            } catch (java.io.IOException e) {
                SimLog.warn("ground-truth HTTP failed to start on port "
                        + config.httpPort + ": " + e.getMessage());
                throw new RuntimeException(e);
            }
        } else {
            this.truthServer = null;
        }
        SimLog.info("terrain: " + terrain.summary() + " | fence: " + fence.summary()
                + " | targets: " + groundTargets.size());
        this.lastGoodLat = config.lat;
        this.lastGoodLon = config.lon;
        // M0b 环境气象模型创建（FR-01）：config.envEnabled 时创建，否则 null（DFX 4.5 既有行为不变）
        if (config.envEnabled) {
            EnvironmentSource source = new SimulatedEnvSource(
                    EnvScenario.of(config.envScenario), config.envSeed);
            EnvAlertEngine alertEngine = new EnvAlertEngine(EnvThresholds.defaults(), 5000);
            this.envModel = new EnvironmentModel(source, alertEngine, config.envSeed);
            this.envEnabled = true;
            SimLog.info("env model enabled: scenario=" + config.envScenario
                    + " seed=" + config.envSeed);
        } else {
            this.envModel = null;
            this.envEnabled = false;
        }
        // M2 执行机构创建（FR-01）：config.actuatorsEnabled 时创建 SprayPump + Gripper，否则 null（DFX 4.5 既有行为不变）
        if (config.actuatorsEnabled) {
            // SprayPump 注入 physics（速度耦合）+ envModel（漂移补偿，可为 null）
            this.sprayPump = new SprayPump(
                    config.sprayCapacity,       // L
                    config.sprayRateMax,        // mL/s
                    5.0,                        // 喷幅 m（默认 5，可后续由任务参数覆盖）
                    config.sprayCrosswindMax,   // m/s
                    5.0,                        // 参考速度 m/s
                    3.0,                        // 参考风速 m/s
                    physics,
                    envModel);
            this.gripper = new Gripper(config.gripperPayloadMax);
            // Gripper 默认 enabled=false，而抓取/投放的前置校验都是
            // `if (!enabled || state != …) return false` —— 也就是说**不enable
            // 就永远抓不动**。可 GripperCommand 的子命令只有
            // GRAB(0)/RELEASE(1)/RESET(2)，没有"使能"这一档，机载侧也无从把它打开。
            // SprayPump 不受影响是因为 SPRAY_ENABLE(0) 子命令会调 sprayPump.enable()。
            // 结论：夹爪的"通电"属于装配语义而非控制语义，装配时即应可用。
            // 修前：DeliveryService 的 START(GRAB) 恒得 MAV_RESULT_DENIED，
            //       演示时表现为"机载拒收配送指令"，且原因完全不可见。
            this.gripper.enable();
            this.actuatorsEnabled = true;
            SimLog.info("actuators enabled: spray-capacity=" + config.sprayCapacity
                    + "L spray-rate-max=" + config.sprayRateMax + "mL/s"
                    + " gripper-payload-max=" + config.gripperPayloadMax + "kg"
                    + " spray-crosswind-max=" + config.sprayCrosswindMax + "m/s");
        } else {
            this.sprayPump = null;
            this.gripper = null;
            this.actuatorsEnabled = false;
        }
        // M4 传感器装配（FR-21 LiDAR / FR-22 IMU）：与 actuators 同为显式开关。
        // 不注入时 sendLidarData/sendImuData 的分频块整块跳过 ⇒
        // cloud-backend 的 /api/v1/lidar/data、/api/v1/imu/data 恒返回 404
        // "no LiDAR/IMU data" —— 符合端点契约，但演示时这两路传感器没有任何数据。
        // 2026-10-07 接上：SimulatedLiDARSource / SimulatedImuSource 早已实现且有单测，
        // 只是从未被构造注入（与夹爪未 enable 同一类"能力在、接线无"缺口）。
        if (config.lidarEnabled) {
            // 演示用合成障碍场：正前方 30m / 右前方 15m / 正上方 20m，
            // 让 LiDAR 点云与最近距离在演示中有可解释的稳定读数。
            List<SyntheticObstacle> obstacles = List.of(
                    new SyntheticObstacle(30, 0, 2.0),
                    new SyntheticObstacle(15, 12, 1.5),
                    new SyntheticObstacle(20, -8, 1.0));
            // 障碍物定义在以起飞点为原点的本地 NE 坐标系里，故无人机取原点，
            // 高度取典型悬停 10m（与 SimulatedLiDARSourceTest 的构造一致）。
            this.lidarSource = new SimulatedLiDARSource(
                    obstacles, TerrainModel.flat(), 0.0, 0.0, 10.0);
            SimLog.info("lidar enabled: synthetic obstacles=" + obstacles.size()
                    + " (frame origin = takeoff point, alt=10m)");
        } else {
            this.lidarSource = null;
        }
        if (config.imuEnabled) {
            this.imuSource = new SimulatedImuSource(physics, config.imuSeed);
            SimLog.info("imu enabled: seed=" + config.imuSeed);
        } else {
            this.imuSource = null;
        }
        // M5 mesh 路由引擎创建（FR-01）：config.meshEnabled 时创建，否则 null（DFX 4.5 既有行为不变）
        if (config.meshEnabled) {
            this.meshRouter = new MeshRouter(config.sysid, config.meshRouterConfig, transport);
            this.meshEnabled = true;
            SimLog.info("mesh router enabled: sysid=" + config.sysid
                    + " config=" + config.meshRouterConfig);
        } else {
            this.meshRouter = null;
            this.meshEnabled = false;
        }
        // M7 sat-relay 引擎创建（FR-5.1）：config.satRelayEnabled 时创建，否则 null（DFX 4.5 既有行为不变）
        if (config.satRelayEnabled) {
            this.satRelayEngine = new SatRelayEngine(config.sysid, config.satRelayConfig,
                    transport, config.meshRouterConfig.cloudBackendAddress);
            this.satRelayEnabled = true;
            SimLog.info("sat-relay engine enabled: sysid=" + config.sysid
                    + " config=" + config.satRelayConfig);
        } else {
            this.satRelayEngine = null;
            this.satRelayEnabled = false;
        }
        // M8 地形适配引擎创建（FR-01）：config.terrainAdaptEnabled 时创建，否则 null（DFX 4.5 既有行为不变）
        if (config.terrainAdaptEnabled) {
            this.terrainAdaptEnabled = true;
            this.terrainGrid = null;  // 由外部建图后注入
            this.enhancedRadio = new io.aerofleet.sim.terrain.EnhancedRadioEnvironment(
                    this.radio, null, io.aerofleet.sim.terrain.EnhancedRadioEnvironment.DEFAULT_FREQ_MHZ,
                    config.lat, config.lon, 1.5);
            this.flightConstraintChecker = null;  // 由外部注入限飞区后创建
            this.terrainChangeMonitor = null;  // 由外部注入地形图后创建
            SimLog.info("terrain adapt enabled: grid-resolution=" + config.terrainGridResolution + "m");
        } else {
            this.terrainAdaptEnabled = false;
            this.terrainGrid = null;
            this.enhancedRadio = null;
            this.flightConstraintChecker = null;
            this.terrainChangeMonitor = null;
        }
        // M6 移动基站载荷创建（FR-CT-01）：config.cellTowerConfig.enabled 时创建，否则 null（DFX 4.5 既有行为不变）
        if (config.cellTowerConfig != null && config.cellTowerConfig.enabled) {
            io.aerofleet.sim.celltower.CellTowerSimConfig ctCfg = config.cellTowerConfig;
            this.cellTower = io.aerofleet.sim.celltower.CellTowerFactory.create(
                    ctCfg.cellType, config.sysid, ctCfg.txPowerDbm, ctCfg.maxTerminals,
                    ctCfg.frequencyChannel, this.radio, this.terrain,
                    ctCfg.signalThresholdDbm, ctCfg.loadBalanceThreshold, ctCfg.heartbeatTimeoutMs);
            this.celltowerEnabled = true;
            SimLog.info("celltower enabled: sysid=" + config.sysid + " config=" + ctCfg);
        } else {
            this.cellTower = null;
            this.celltowerEnabled = false;
        }
        // M9 应急任务编排引擎创建（FR-01）：config.orchConfig.enabled 时创建，否则 null（DFX 4.5 既有行为不变）
        if (config.orchConfig.enabled) {
            this.orchEngine = new OrchestrationEngine(config.orchConfig, null, null, null, null);
            // 集成接口传 null，表示 M5-M8 模块未直接连接
            // 实际集成通过 Cloud API 和 MAVLink 消息完成
            SimLog.info("orchestration engine enabled: sysid=" + config.sysid
                    + " config=" + config.orchConfig);
        } else {
            this.orchEngine = null;
        }
        // C2 RID 远程识别广播器创建（FR-RID）：config.ridEnabled 时创建并 start，否则 null（DFX 4.5 既有行为不变）
        if (config.ridEnabled) {
            RidConfig ridConfig = config.ridConfig();
            this.ridBroadcaster = new RidBroadcaster(transport, config.sysid, ridConfig);
            this.ridBroadcaster.start(transport, config.sysid, ridConfig);
            this.ridEnabled = true;
            SimLog.info("RID broadcaster enabled: sysid=" + config.sysid
                    + " interval=" + ridConfig.broadcastInterval() + "s"
                    + " serialNo=" + ridConfig.serialNo()
                    + " messagePack=" + ridConfig.useMessagePack());
        } else {
            this.ridBroadcaster = null;
            this.ridEnabled = false;
        }
        // 丐版模式处理（budget）：根据 budgetMode 实例化丐版传感器并自动装配避障/热成像
        // DFX 4.5：null 或 ADVANCED 时既有行为不变（不实例化丐版传感器）
        this.budgetMode = config.budgetMode;
        if (BudgetMode.TOY == budgetMode) {
            // toy 模式（百元级）：超声波避障 + 红外阵列热源 + 光流定位
            // 替代雷达/LiDAR/高端热成像，不使用 GPS/多光谱
            this.ultrasonicSource = new UltrasonicSource();
            this.budgetThermalSource = new BudgetThermalSource();
            this.opticalFlowSource = new OpticalFlowSource();
            // 自动装配：ObstacleDetector 使用超声波作为 DepthSource
            // safety=2.0m, emergency=0.5m（适配超声波 4m 量程）
            this.depthSource = this.ultrasonicSource;
            this.obstacleDetector = new ObstacleDetector(this.ultrasonicSource, 2.0, 0.5);
            this.thermalSource = this.budgetThermalSource;
            SimLog.info("Budget mode: toy (ultrasonic+opticalflow+budget-thermal, no radar/lidar)");
        } else if (BudgetMode.STANDARD == budgetMode) {
            // standard 模式（千元级）：超声波作为 DepthSource 补充（双冗余避障）+ 红外阵列热源
            // 保留 GPS + LoRa（既有通信链路不变）
            this.ultrasonicSource = new UltrasonicSource();
            this.budgetThermalSource = new BudgetThermalSource();
            this.opticalFlowSource = null;
            // 自动装配：ObstacleDetector 使用超声波作为 DepthSource
            // 外部可通过 setDepthSource 注入高端 DepthSource 作为补充（双冗余）
            this.depthSource = this.ultrasonicSource;
            this.obstacleDetector = new ObstacleDetector(this.ultrasonicSource, 2.0, 0.5);
            this.thermalSource = this.budgetThermalSource;
            SimLog.info("Budget mode: standard (ultrasonic+budget-thermal+GPS+LoRa)");
        } else if (BudgetMode.ADVANCED == budgetMode) {
            // advanced 模式：使用全部高端传感器（既有行为不变，DFX 4.5）
            this.ultrasonicSource = null;
            this.budgetThermalSource = null;
            this.opticalFlowSource = null;
            SimLog.info("Budget mode: advanced (all sensors)");
        } else if (BudgetMode.EMERGENCY_TOY == budgetMode) {
            // EMERGENCY_TOY 模式（百元级灾害应急）：超声波避障 + 红外阵列热源 + 光流定位
            // 与 TOY 模式类似但适配灾区断网、废墟飞行、搜救信号等应急场景
            // 传感器配置：HC-SR04 超声波(2m) + AMG8833 红外阵列 + 光流定位（无GPS）
            // 通信方式：WiFi ESP-NOW Mesh（由 BudgetMeshRouter 管理）
            this.ultrasonicSource = new UltrasonicSource();
            this.budgetThermalSource = new BudgetThermalSource();
            this.opticalFlowSource = new OpticalFlowSource();
            // 自动装配：ObstacleDetector 使用超声波作为 DepthSource
            // safety=2.0m, emergency=0.5m（适配 HC-SR04 超声波 2m 量程）
            this.depthSource = this.ultrasonicSource;
            this.obstacleDetector = new ObstacleDetector(this.ultrasonicSource, 2.0, 0.5);
            this.thermalSource = this.budgetThermalSource;
            SimLog.info("Budget mode: emergency-toy (ultrasonic+opticalflow+budget-thermal, ESP-NOW mesh)");
        } else if (BudgetMode.EMERGENCY_STANDARD == budgetMode) {
            // EMERGENCY_STANDARD 模式（千元级灾害应急）：超声波避障 + 红外阵列热源
            // 与 STANDARD 模式类似但适配灾区 LoRa Mesh 5km 通信
            // 传感器配置：VL53L0X ToF(4m) + AMG8833 8×8 红外阵列 + NEO-M8N GPS
            // 通信方式：LoRa Mesh 5km（由 BudgetMeshRouter 管理）
            this.ultrasonicSource = new UltrasonicSource();
            this.budgetThermalSource = new BudgetThermalSource();
            this.opticalFlowSource = null;
            // 自动装配：ObstacleDetector 使用超声波作为 DepthSource
            // safety=4.0m, emergency=1.0m（适配 VL53L0X ToF 4m 量程，比 TOY/STANDARD 更远）
            this.depthSource = this.ultrasonicSource;
            this.obstacleDetector = new ObstacleDetector(this.ultrasonicSource, 4.0, 1.0);
            this.thermalSource = this.budgetThermalSource;
            SimLog.info("Budget mode: emergency-standard (ultrasonic+budget-thermal+GPS+LoRa mesh)");
        } else {
            // null = 完整版（既有行为不变，DFX 4.5）
            this.ultrasonicSource = null;
            this.budgetThermalSource = null;
            this.opticalFlowSource = null;
            // P2 #19（2026-10-24）：完整版此前从未装配热像源——THERMAL_DATA 全仓零发送、
            // 热成像任务壳到 sim 侧的最后一环。按文档口径补上高端热像相机
            // （SimulatedThermalSource：合成温度场 + 热点检测）；budget 各模式维持原装配。
            this.thermalSource = new SimulatedThermalSource();
        }
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "drone-sim-tick");
            t.setDaemon(true);
            return t;
        });
        // C5 MAVLink v2 签名组件初始化（signingEnabled=false 时 signer=null，既有行为不变）
        if (config.signingEnabled) {
            // 多机模式：从密钥文件加载
            if (config.signingKeyStore != null && !config.signingKeyStore.isEmpty()) {
                this.keyManager = new SigningKeyManager(
                        java.nio.file.Paths.get(config.signingKeyStore),
                        config.signingKey.isEmpty() ? null : config.signingKey);
            } else {
                // 单机模式：使用全局密钥
                this.keyManager = new SigningKeyManager(config.signingKey);
            }
            // 从 keyManager 获取本机密钥条目，构造 signer
            SigningKeyManager.KeyEntry keyEntry = this.keyManager.keyFor(config.sysid);
            if (keyEntry != null) {
                this.signer = new MavlinkSigner(true, keyEntry.key(), keyEntry.linkId(),
                        config.rejectUnsigned);
            } else {
                // 无可用密钥：降级为不启用签名（安全失败）
                SimLog.warn("signing enabled but no key for sysid=" + config.sysid
                        + ", falling back to unsigned mode");
                this.signer = null;
            }
            this.timestampTracker = new TimestampTracker();
            this.signingEnabled = true;
            SimLog.info("MAVLink v2 signing enabled: sysid=" + config.sysid
                    + " linkId=" + (keyEntry != null ? keyEntry.linkId() : "N/A")
                    + " rejectUnsigned=" + config.rejectUnsigned
                    + " multiKey=" + this.keyManager.isMultiMode());
        } else {
            this.signer = null;
            this.keyManager = null;
            this.timestampTracker = null;
            this.signingEnabled = false;
        }
        transport.addFrameListener(this::onFrame);
    }

    /** Start the tick loop; first tick immediately marks STANDBY. */
    public synchronized void start() {
        this.state = FlightState.STANDBY;
        // M5 mesh 路由引擎启动（FR-09）
        if (meshEnabled) {
            meshRouter.start();
        }
        // M7 sat-relay 引擎启动（FR-5.1）
        if (satRelayEnabled) {
            satRelayEngine.start();
        }
        scheduler.scheduleAtFixedRate(this::tickSafe, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() {
        try {
            // M5 mesh 路由引擎关闭（FR-22a 主动退出：发 RERR + 停 HELLO）
            if (meshEnabled) {
                meshRouter.close();
            }
            // M7 sat-relay 引擎关闭
            if (satRelayEnabled) {
                satRelayEngine.close();
            }
            // C2 RID 广播器关闭（FR-RID）
            if (ridBroadcaster != null) {
                ridBroadcaster.close();
            }
            scheduler.shutdownNow();
            // P0: 关闭 ground-truth HTTP sidecar，避免端口和线程泄漏
            if (truthServer != null) {
                truthServer.stop();
            }
        } finally {
            // 端口释放必须无条件执行：任一子系统关闭抛异常都不能阻断 transport.close()，
            // 否则同 JVM 中下一个绑定同端口的测试会在构造期 BindException（CI flake）。
            transport.close();
        }
    }

    // ------------------------------------------------------------------
    // inbound MAVLink frames
    // ------------------------------------------------------------------

    /**
     * 目标寻址过滤（与真实固件一致）：target_system 为 0 是广播，否则必须等于本机
     * sysid；target_component 为 0 是广播，否则必须是自动驾驶仪组件（1）。
     * 不带 target 字段的消息（如 HEARTBEAT、mesh 广播）不属于定向命令，照常处理。
     */
    private boolean isAddressedToThisVehicle(MavlinkMessage msg) {
        if (msg instanceof CommandLong m) return isTarget(m.targetSystem, m.targetComponent);
        if (msg instanceof CommandInt m) return isTarget(m.targetSystem, m.targetComponent);
        if (msg instanceof ManualControl m) return isTarget(m.targetSystem, m.targetComponent);
        if (msg instanceof MissionCountMsg m) return isTarget(m.targetSystem, m.targetComponent);
        if (msg instanceof MissionItemInt m) return isTarget(m.targetSystem, m.targetComponent);
        if (msg instanceof MissionRequestList m) return isTarget(m.targetSystem, m.targetComponent);
        if (msg instanceof MissionRequestInt m) return isTarget(m.targetSystem, m.targetComponent);
        return true;
    }

    private boolean isTarget(int targetSystem, int targetComponent) {
        return (targetSystem == 0 || targetSystem == config.sysid)
                && (targetComponent == 0 || targetComponent == COMPONENT_ID);
    }

    private void onFrame(MavlinkFrame frame) {
        // Link-loss scenario black-holes BOTH directions, like a real radio
        // link going down: inbound GCS packets are dropped too, so the
        // datalink failsafe (silence timer) sees exactly what a real vehicle
        // would see. Without this the 1Hz GCS heartbeat would keep the
        // failsafe quiet while only telemetry was black-holed.
        double bootSec = (System.currentTimeMillis() - bootUnixMs) / 1000.0;
        if (scenario.linkLost(bootSec)) {
            return;
        }
        // Any GCS packet (heartbeat, mission traffic, commands) counts as
        // "the datalink is alive" for the failsafe layer.
        lastGcsRxMs = System.currentTimeMillis();
        // C5 签名验证：签名启用时验证帧签名 + timestamp，失败则丢弃帧 + WARN 日志
        MavlinkMessage msg;
        try {
            if (signingEnabled) {
                msg = MavlinkMessage.decode(frame, signer, timestampTracker);
            } else {
                msg = MavlinkMessage.decode(frame);
            }
        } catch (RuntimeException e) {
            // 签名验证失败、timestamp 重放检测失败、或 malformed payload：丢弃帧
            SimLog.warn("frame rejected: " + e.getMessage());
            return;
        }
        if (msg == null) {
            return;
        }
        // 只处理发给本机（或广播地址 0）的帧。PX4/ArduPilot 会按 target_system /
        // target_component 过滤；旧实现完全忽略这两个字段 ⇒ 多机共用广播链路或网关
        // 未学到路由而泛发时，一帧 ARM/RTL 会被所有模拟机同时执行。把这层语义补在
        // 分发前，同一套定向测试才真正能测多机安全。
        if (!isAddressedToThisVehicle(msg)) {
            return;
        }
        try {
            synchronized (this) {
                if (msg instanceof MissionCountMsg mc) {
                    handleMissionCount(mc, frame.getSystemId());
                } else if (msg instanceof MissionItemInt item) {
                    handleMissionItem(item, frame.getSystemId());
                } else if (msg instanceof io.aerofleet.mavlink.messages.MissionRequestList rl) {
                    handleMissionRequestList(rl, frame.getSystemId());
                } else if (msg instanceof io.aerofleet.mavlink.messages.MissionRequestInt mr) {
                    // Download direction: GCS asks for stored item #seq.
                    handleMissionItemRequest(mr, frame.getSystemId());
                } else if (msg instanceof io.aerofleet.mavlink.messages.CommandInt ci) {
                    // 2026-10-30：带位置命令的 INT 口径（与真实固件对齐——AP 对 DO_REPOSITION
                    // 强制 COMMAND_INT，LONG 回 MAV_RESULT=8）。复用 LONG 处理链：x/y 还原为度、
                    // z 作为 param7。float 还原在 1e-7 度级约 0.1m，sim 内部判定足够；
                    // 真机侧精度由 int32 字段本身保证。
                    handleCommandLong(new CommandLong(ci.targetSystem, ci.targetComponent, ci.command,
                            0, ci.param1, ci.param2, ci.param3, ci.param4,
                            (float) (ci.x / 1e7), (float) (ci.y / 1e7), ci.z),
                            frame.getSystemId());
                } else if (msg instanceof CommandLong cmd) {
                    handleCommandLong(cmd, frame.getSystemId());
                } else if (msg instanceof ManualControl mc) {
                    handleManualControl(mc);
                } else if (msg instanceof Heartbeat) {
                    // A GCS heartbeat means somebody is listening: push home once.
                    onFirstPeerSeen();
                } else if (msg instanceof LedControlMsg led) {
                    // FR-12 灯光控制消息：更新 ledState + 回 COMMAND_ACK
                    handleLedControl(led);
                }
                // M5 mesh 路由消息分发（msgId 30030-30033，FR-01~22a）
                // 注意 MeshNeighborTableMsg(30034) 不在 drone-sim 内部处理（仅发送不接收）
                if (meshEnabled) {
                    java.net.InetSocketAddress meshSrcAddr =
                            (java.net.InetSocketAddress) transport.getLastPeer();
                    int meshRssi = (int) Math.round(currentRssiDbm());
                    if (msg instanceof MeshHeartbeatMsg mhb) {
                        meshRouter.onMeshHeartbeat(mhb, meshSrcAddr, meshRssi);
                    } else if (msg instanceof MeshRouteRequestMsg mrq) {
                        meshRouter.onRouteRequest(mrq, meshSrcAddr, meshRssi, frame.getSystemId());
                    } else if (msg instanceof MeshRouteReplyMsg mrp) {
                        meshRouter.onRouteReply(mrp, meshSrcAddr, meshRssi, frame.getSystemId());
                    } else if (msg instanceof MeshRouteErrorMsg mer) {
                        meshRouter.onRouteError(mer, meshSrcAddr, frame.getSystemId());
                    } else if (msg instanceof MeshPayloadMsg mp) {
                        meshRouter.onMeshPayload(mp, meshSrcAddr, meshRssi);
                    }
                }
                // M6 移动基站载荷消息分发（msgId 30036-30038，FR-CT-05 / FR-TERM-06 / FR-HO-03）
                if (celltowerEnabled) {
                    if (msg instanceof io.aerofleet.mavlink.messages.CellTowerConfigMsg ctc) {
                        handleCellTowerConfig(ctc, frame.getSystemId());
                    } else if (msg instanceof io.aerofleet.mavlink.messages.GroundTerminalRegisterMsg gtr) {
                        handleGroundTerminalRegister(gtr);
                    } else if (msg instanceof io.aerofleet.mavlink.messages.CellHandoverMsg chm) {
                        handleCellHandover(chm);
                    }
                }
                // F6 / NTRIP：差分改正数注入（GPS_RTCM_DATA #233）。
                // 记录到达时刻与累计字节，并驱动 rtkFixType() 的上界语义
                // （GAPS §十.10-1，2026-10-26 裁决 B 案）：--rtk 只声明能力上界，
                // 5/6 只有在新鲜度窗口内收到过改正数才上报，断链掉回 3D_FIX。
                if (msg instanceof io.aerofleet.mavlink.messages.GpsRtcmData rtcm) {
                    lastRtcmAtMs = System.currentTimeMillis();
                    rtcmBytes += rtcm.len;
                    SimLog.info("RTCM 差分数据到达：seq=" + rtcm.sequenceId()
                            + " frag=" + rtcm.fragmentId() + "/" + (rtcm.fragmented() ? "多片" : "单片")
                            + " len=" + rtcm.len + " 累计=" + rtcmBytes + "B");
                }
            }
        } catch (IOException e) {
            SimLog.error("send failed", e);
        }
    }

    // ------------------------------------------------------------------
    // Mission Protocol (server role)
    // ------------------------------------------------------------------

    /**
     * 上传会话超时（ms）：GCS 宣告 MISSION_COUNT 后长时间收不到下一项，就认为这次上传
     * 已经死了（对端掉线/被取消），主动中止会话。
     *
     * 为什么必须有：旧逻辑里 reRequestIfStalled() 每 3s 无限重发 MISSION_REQUEST，
     * GCS 中途消失则会话永久挂着——飞机每 3 秒空喊一次要下一项，且 uploadSessionActive
     * 一直为真，**同一条链路上的下载请求也全被吞掉**，直到新的 MISSION_COUNT 到达。
     *
     * <p>默认 60s，可用系统属性 {@code -Daerofleet.sim.upload-session-timeout-ms=<n>}
     * 覆盖（测试据此把 60s 缩到几百毫秒，避免把回归拖成一分钟）。
     */
    private static final long DEFAULT_UPLOAD_SESSION_TIMEOUT_MS = 60_000L;

    /**
     * 本实例的上传会话超时（构造时读一次，见 {@link #DEFAULT_UPLOAD_SESSION_TIMEOUT_MS}）。
     * <p>
     * 刻意不用 static final：那个在类加载时定值，别的测试类先加载 {@code VirtualDrone}
     * 就把默认 60s 钉死了，之后设系统属性也不生效——顺序敏感的测试污染。实例字段
     * 让"构造前设属性"始终可靠。
     */
    private final long uploadSessionTimeoutMs;

    /** GCS requested stored item #seq during a download: serve it. */
    private void handleMissionItemRequest(
            io.aerofleet.mavlink.messages.MissionRequestInt mr, int gcsSysid)
            throws IOException {
        if (missions.isUploading()) {
            // An upload session is active on this link: a REQUEST_INT arriving
            // now belongs to it (loss recovery re-request), not a download.
            return;
        }
        MissionItemInt item = missions.get(mr.seq);
        if (item != null) {
            // Re-target the stored item at the requesting GCS.
            send(new MissionItemInt(gcsSysid, COMPONENT_ID, item.seq, item.frame,
                    item.command, item.current, item.autocontinue,
                    item.param1, item.param2, item.param3, item.param4,
                    item.x, item.y, item.z, item.missionType));
        } else {
            // Unknown seq: end the transfer with an error ack.
            send(new MissionAckMsg(gcsSysid, COMPONENT_ID,
                    MavEnums.MAV_MISSION_INVALID, mr.missionType, 0));
        }
    }

    /**
     * GCS wants to READ the stored mission (mission download): reply with a
     * MISSION_COUNT of what we have; the GCS then requests items by seq.
     */
    private void handleMissionRequestList(io.aerofleet.mavlink.messages.MissionRequestList rl,
                                          int gcsSysid) throws IOException {
        // GCS 主动要求读任务 = 明确的下行意图。若此时还挂着一个上传会话（大概率是
        // 上一次没走完的死会话），先中止它，否则这个下载请求会被"正在上传"的判断
        // 无条件吞掉，操作员在界面上看到的是"点了没反应"。
        if (missions.isUploading()) {
            SimLog.warn("download request while uploading: aborting stale upload session");
            missions.abortUpload();
            uploadingGcsSysid = 0;
            lastUploadProgressMs = 0;
        }
        if (state == FlightState.CRASHED) {
            send(new MissionAckMsg(gcsSysid, COMPONENT_ID,
                    MavEnums.MAV_MISSION_DENIED, rl.missionType, 0));
            return;
        }
        int count = missions.hasMission() ? missions.size() : 0;
        SimLog.info("MISSION_REQUEST_LIST: replying count=" + count);
        send(new MissionCountMsg(count, gcsSysid, COMPONENT_ID, rl.missionType, 0));
    }

    private void handleMissionCount(MissionCountMsg mc, int gcsSysid) throws IOException {
        // Mission upload is allowed both before and after arming (PX4 behavior).
        if (mc.count <= 0) {
            SimLog.info("MISSION_COUNT 0 received: clearing mission");
            uploadingGcsSysid = 0;
            missions.abortUpload();
            send(new MissionAckMsg(gcsSysid, COMPONENT_ID,
                    MavEnums.MAV_MISSION_ACCEPTED, mc.missionType, 0));
            return;
        }
        uploadingGcsSysid = gcsSysid;
        uploadStartedAtMs = System.currentTimeMillis();
        int first = missions.beginUpload(mc.count);
        SimLog.info("MISSION_COUNT received: " + mc.count + " items from gcs=" + gcsSysid + ", requesting seq 0");
        if (first < 0) {
            send(new MissionAckMsg(gcsSysid, COMPONENT_ID,
                    MavEnums.MAV_MISSION_NO_SPACE, mc.missionType, 0));
            uploadingGcsSysid = 0;
            missions.abortUpload();
            return;
        }
        lastUploadProgressMs = System.currentTimeMillis();
        sendMissionRequest(first, mc.missionType);
    }

    /** Loss recovery: while an upload session is open, re-request the current
     *  seq every 3s without progress (a GCS behind a lossy link resends items). */
    private void reRequestIfStalled() throws IOException {
        if (!missions.isUploading()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastUploadProgressMs > 3_000) {
            // 整个会话静默太久：对端大概已经不在了。中止会话并回一个失败 ACK，
            // 否则 reRequest 永远空转、下载请求也一直被这个死会话吞掉。
            if (now - uploadStartedAtMs > uploadSessionTimeoutMs) {
                SimLog.warn("upload session timed out, aborting (waiting seq=" + missions.nextExpectedSeq() + ")");
                int gcs = uploadingGcsSysid;
                missions.abortUpload();
                uploadingGcsSysid = 0;
                lastUploadProgressMs = 0;
                if (gcs != 0) {
                    // OPERATION_CANCELLED：会话是我们主动中止的，不是飞机能力不足
                    send(new MissionAckMsg(gcs, COMPONENT_ID,
                            MavEnums.MAV_MISSION_OPERATION_CANCELLED, 0, 0));
                }
                return;
            }
            int want = missions.nextExpectedSeq();
            SimLog.info("upload stalled, re-requesting seq " + want);
            sendMissionRequest(want, 0);
            lastUploadProgressMs = now;
        }
    }

    /** 当前上传会话的开始时间（用于 {@link #UPLOAD_SESSION_TIMEOUT_MS} 判定）。 */
    private long uploadStartedAtMs = 0;

    private long lastUploadProgressMs = 0;

    private void handleMissionItem(MissionItemInt item, int gcsSysid) throws IOException {
        int next = missions.onItem(item);
        lastUploadProgressMs = System.currentTimeMillis();
        if (next < 0) {
            // All items received: accept and store.
            SimLog.info("mission upload complete: " + missions.size() + " items stored");
            SimLog.info(missions.summary());
            send(new MissionAckMsg(gcsSysid, COMPONENT_ID,
                    MavEnums.MAV_MISSION_ACCEPTED, 0, 0));
            missions.commit();
            uploadingGcsSysid = 0;
            missionNotifiedComplete = false;
            pushStatus(MavEnums.MAV_SEVERITY_INFO,
                    "Mission uploaded: " + missions.size() + " waypoints");
        } else {
            if (item.seq != next) {
                SimLog.info("duplicate/out-of-order item seq=" + item.seq
                        + ", re-requesting seq=" + next);
            }
            sendMissionRequest(next, 0);
        }
    }

    private void sendMissionRequest(int seq, int missionType) throws IOException {
        send(new MissionRequestInt(seq, uploadingGcsSysid, COMPONENT_ID, missionType));
    }

    /**
     * 当前上传会话的请求方（GCS）sysid。0 = 无会话。
     * <p>
     * 上传方向是"GCS 推、飞机收"：飞机发的 MISSION_REQUEST / MISSION_ACK 的
     * targetSystem 都该指向这个 GCS。此前两处都填成 config.sysid（飞机自己），
     * 严格 GCS（按 target_system 路由的 QGC/PX4 类）会认为这些帧不是发给自己的
     * ——任务上传握手永远等不到最终 ACK。
     */
    private int uploadingGcsSysid = 0;

    // ------------------------------------------------------------------
    // COMMAND_LONG handling
    // ------------------------------------------------------------------

    private void handleCommandLong(CommandLong cmd, int senderSysid) throws IOException {
        int result;
        switch (cmd.command) {
            case MavEnums.MAV_CMD_COMPONENT_ARM_DISARM -> result = handleArmDisarm(cmd);
            case MavEnums.MAV_CMD_NAV_TAKEOFF -> result = handleTakeoff(cmd);
            case MavEnums.MAV_CMD_MISSION_START -> result = handleMissionStart();
            case MavEnums.MAV_CMD_NAV_RETURN_TO_LAUNCH -> result = handleRtl();
            case MavEnums.MAV_CMD_NAV_LAND -> {
                // Not required, but easy: descend in place from wherever we are.
                result = handleLand();
            }
            case MavEnums.MAV_CMD_DO_REPOSITION -> result = handleDoReposition(cmd);
            case io.aerofleet.mavlink.enums.MavEnums.MAV_CMD_IMAGE_START_CAPTURE -> {
                // Camera trigger: capture a shot of the synthetic world.
                result = handleImageCapture(senderSysid);
            }
            case io.aerofleet.mavlink.enums.MavEnums.MAV_CMD_REQUEST_CAMERA_INFORMATION -> {
                sendCameraInformation(senderSysid);
                result = MavEnums.MAV_RESULT_ACCEPTED;
            }
            case io.aerofleet.mavlink.enums.MavEnums.MAV_CMD_REQUEST_CAMERA_SETTINGS -> {
                sendCameraSettings(senderSysid);
                result = MavEnums.MAV_RESULT_ACCEPTED;
            }
            case io.aerofleet.mavlink.enums.MavEnums.MAV_CMD_REQUEST_CAMERA_CAPTURE_STATUS -> {
                sendCameraCaptureStatus(senderSysid);
                result = MavEnums.MAV_RESULT_ACCEPTED;
            }
            case io.aerofleet.mavlink.enums.MavEnums.MAV_CMD_REQUEST_MESSAGE -> {
                // Generic once-shot request: param1 names the message id.
                int wanted = Math.round(cmd.param1);
                if (wanted == io.aerofleet.mavlink.messages.CameraInformation.ID) {
                    sendCameraInformation(senderSysid);
                    result = MavEnums.MAV_RESULT_ACCEPTED;
                } else if (wanted == io.aerofleet.mavlink.messages.CameraSettings.ID) {
                    sendCameraSettings(senderSysid);
                    result = MavEnums.MAV_RESULT_ACCEPTED;
                } else if (wanted == io.aerofleet.mavlink.messages.CameraCaptureStatus.ID) {
                    sendCameraCaptureStatus(senderSysid);
                    result = MavEnums.MAV_RESULT_ACCEPTED;
                } else {
                    SimLog.info("REQUEST_MESSAGE for unsupported id " + wanted);
                    result = MavEnums.MAV_RESULT_UNSUPPORTED;
                }
            }
            // M0b 环境配置命令（FR-28）：NEXUS 私有区命令 30080-30082
            //（原 310/311/312，2026-10-04 搬出 MAVLink 官方/方言分配带，见 MavEnums）
            case MavEnums.MAV_CMD_NEXUS_ENV_SET_WIND -> result = handleEnvSetWind(cmd, senderSysid);
            case MavEnums.MAV_CMD_NEXUS_ENV_SET_WEATHER -> result = handleEnvSetWeather(cmd, senderSysid);
            case MavEnums.MAV_CMD_NEXUS_ENV_SET_THRESHOLDS -> result = handleEnvSetThresholds(cmd, senderSysid);
            // M2 喷洒/抛投控制命令（FR-14/FR-20/FR-21）：NEXUS 私有区命令 30083-30085
            //（原 320/321/322，2026-10-04 搬出 MAVLink 官方/方言分配带）
            case MavEnums.MAV_CMD_NEXUS_SPRAY_CONTROL -> result = handleSprayControl(cmd, senderSysid);
            case MavEnums.MAV_CMD_NEXUS_GRIPPER_CONTROL -> result = handleGripperControl(cmd, senderSysid);
            case MavEnums.MAV_CMD_NEXUS_PAYLOAD_QUERY -> result = handlePayloadQuery(senderSysid);
            // M4 硬件配置命令（FR-03/FR-26）：NEXUS 私有区命令 30086/30087
            //（原 420/421，曾与 ArduPilot 方言 NAV_GUIDED_ENABLE /
            // NAV_CONTINUE_AND_CHANGE_ALT 实锤冲突，2026-10-04 整带搬迁）
            case MavEnums.MAV_CMD_NEXUS_RADAR_CONFIG -> result = handleRadarConfig(cmd, senderSysid);
            case MavEnums.MAV_CMD_NEXUS_ROTOR_CONFIG -> result = handleRotorConfigCmd(cmd, senderSysid);
            default -> {
                SimLog.info("unsupported command " + cmd.command);
                result = MavEnums.MAV_RESULT_UNSUPPORTED;
            }
        }
        send(new CommandAck(cmd.command, result, 255, 0, senderSysid, 0));
    }

    /**
     * MAV_CMD_IMAGE_START_CAPTURE: "take a photo" - project the synthetic
     * world through the current drone pose into the image plane and store
     * the shot metadata. Accepted only in flight (like a real camera that
     * cannot shoot from the ground). Every successful shot BROADCASTS a
     * CAMERA_IMAGE_CAPTURED (the protocol's authoritative photo event).
     */
    private int handleImageCapture(int gcsSysid) throws java.io.IOException {
        if (!state.armed()) {
            return MavEnums.MAV_RESULT_DENIED;
        }
        CameraModel.Shot shot = camera.capture(physics.north(), physics.east(),
                physics.alt(), physics.rollRad(), physics.pitchRad(), physics.yawRad(),
                groundTargets, config.lat, config.lon);
        // E4: a photo costs energy (camera + gimbal + storage load).
        physics.drainForPhoto();
        // Debug line kept: one line per shot is cheap and this chain (sim pose
        // -> projection -> detected targets) is the one thing e2e cannot
        // inspect any other way.
        SimLog.info(String.format(
                "IMAGE inputs: drone n=%.2f e=%.2f alt=%.2f r=%.3f p=%.3f y=%.3f; %d targets in world (first: %s)",
                physics.north(), physics.east(), physics.alt(),
                Math.toDegrees(physics.rollRad()), Math.toDegrees(physics.pitchRad()),
                Math.toDegrees(physics.yawRad()),
                groundTargets.size(),
                groundTargets.isEmpty() ? "none"
                        : String.format("n=%.2f e=%.2f",
                                groundTargets.listTargets().get(0).north,
                                groundTargets.listTargets().get(0).east)));
        shots.add(shot);
        while (shots.size() > MAX_SHOTS) {
            shots.removeFirst();
        }
        // E2: render the shot to a real JPEG so the detector can eat pixels.
        byte[] jpeg = ShotImageWriter.render(shot);
        shotJpegs.put(shot.frameSeq, jpeg);
        while (shotJpegs.size() > MAX_JPEGS) {
            shotJpegs.keySet().stream().min(Long::compareTo).ifPresent(shotJpegs::remove);
        }
        broadcastImageCaptured(shot);
        SimLog.info("IMAGE captured: frame " + shot.frameSeq + ", "
                + shot.targets.size() + " target(s) in frame");
        return MavEnums.MAV_RESULT_ACCEPTED;
    }

    // ------------------------------------------------------------------
    // Camera Protocol v2 server role
    // ------------------------------------------------------------------

    /** Camera identity: AeroFleet synthetic mapping camera. */
    private void sendCameraInformation(int gcsSysid) throws java.io.IOException {
        send(new io.aerofleet.mavlink.messages.CameraInformation(
                physics.bootMillis(),
                0x01000001L,                     // v1.0.0
                3.5f, 5.6f, 3.15f,               // focal/sensor from the 90deg FOV model
                0x03FFL,                          // captures images + video-ish flags
                camera.imageWidth, camera.imageHeight,
                0, "AeroFleet", "SIM-CAM-90", 0,
                "", 0, 0));
    }

    private void sendCameraSettings(int gcsSysid) throws java.io.IOException {
        send(new io.aerofleet.mavlink.messages.CameraSettings(
                physics.bootMillis(), 0, 0f, 0f, 0));
    }

    private void sendCameraCaptureStatus(int gcsSysid) throws java.io.IOException {
        send(new io.aerofleet.mavlink.messages.CameraCaptureStatus(
                physics.bootMillis(), 0f, 0L, 1024.0f,
                0, 0, (int) camera.frameCount(), 0));
    }

    /**
     * Broadcast the photo event after each capture: position, attitude
     * quaternion, image index, and the truth-HTTP URL as the "file".
     */
    private void broadcastImageCaptured(CameraModel.Shot shot) throws java.io.IOException {
        double[] ll = TargetSimulator.neToLatLonStatic(config.lat, config.lon,
                physics.north(), physics.east());
        send(new io.aerofleet.mavlink.messages.CameraImageCaptured(
                shot.timeMs * 1000L,
                physics.bootMillis(),
                (int) Math.round(ll[0] * 1e7),
                (int) Math.round(ll[1] * 1e7),
                0,                                 // MSL alt: ground is 0 in the sim world
                (int) Math.round(shot.altM * 1000),
                attitudeQuaternion(),
                (int) shot.frameSeq,
                0, 1,                              // camera 0, capture ok
                "http://127.0.0.1:" + truthPort + "/camera/shots"));
    }

    /** RPY (aerospace ZYX, radians) -> quaternion (w, x, y, z). */
    private float[] attitudeQuaternion() {
        double cr = Math.cos(physics.rollRad() / 2), sr = Math.sin(physics.rollRad() / 2);
        double cp = Math.cos(physics.pitchRad() / 2), sp = Math.sin(physics.pitchRad() / 2);
        double cy = Math.cos(physics.yawRad() / 2), sy = Math.sin(physics.yawRad() / 2);
        return new float[]{
                (float) (cr * cp * cy + sr * sp * sy),
                (float) (sr * cp * cy - cr * sp * sy),
                (float) (cr * sp * cy + sr * cp * sy),
                (float) (cr * cp * sy - sr * sp * cy)};
    }

    /** Truth-HTTP port for file URLs (0 when the sidecar is off). */
    private int truthPort;

    private int handleArmDisarm(CommandLong cmd) {
        // A crashed vehicle rejects everything until a process restart.
        if (state == FlightState.CRASHED) {
            pushStatus(MavEnums.MAV_SEVERITY_ERROR, "Vehicle crashed: reboot required");
            return MavEnums.MAV_RESULT_DENIED;
        }
        boolean wantArm = cmd.param1 > 0.5f;
        if (wantArm) {
            if (state.armed()) {
                return MavEnums.MAV_RESULT_ACCEPTED; // idempotent
            }
            state = FlightState.ARMED;
            SimLog.info("vehicle ARMED");
            pushStatus(MavEnums.MAV_SEVERITY_INFO, "Armed");
            return MavEnums.MAV_RESULT_ACCEPTED;
        }
        // disarm
        if (!state.armed()) {
            return MavEnums.MAV_RESULT_ACCEPTED; // already disarmed
        }
        if (isFlying()) {
            SimLog.warn("disarm denied while flying (alt=" + String.format("%.1f", physics.alt()) + "m)");
            pushStatus(MavEnums.MAV_SEVERITY_WARNING, "Disarm denied: vehicle is flying");
            return MavEnums.MAV_RESULT_DENIED;
        }
        state = FlightState.STANDBY;
        SimLog.info("vehicle DISARMED");
        pushStatus(MavEnums.MAV_SEVERITY_INFO, "Disarmed");
        return MavEnums.MAV_RESULT_ACCEPTED;
    }

    private int handleTakeoff(CommandLong cmd) {
        if (!state.armed()) {
            SimLog.warn("takeoff rejected: not armed");
            return MavEnums.MAV_RESULT_DENIED;
        }
        float targetAlt = cmd.param7;
        if (targetAlt <= 0) {
            targetAlt = 10.0f; // sensible default if GCS sends 0
        }
        physics.holdAt(targetAlt);
        // Stay in ARMED (hover climb) unless already in mission.
        if (state == FlightState.ARMED) {
            pushStatus(MavEnums.MAV_SEVERITY_INFO,
                    "Takeoff to " + String.format("%.1f", (double) targetAlt) + "m");
            SimLog.info("takeoff: climbing to " + targetAlt + " m");
        }
        return MavEnums.MAV_RESULT_ACCEPTED;
    }

    private int handleMissionStart() {
        if (!state.armed()) {
            SimLog.warn("mission start rejected: not armed");
            pushStatus(MavEnums.MAV_SEVERITY_WARNING, "Mission start denied: not armed");
            return MavEnums.MAV_RESULT_DENIED;
        }
        if (!missions.hasMission()) {
            SimLog.warn("mission start rejected: no mission");
            pushStatus(MavEnums.MAV_SEVERITY_WARNING, "Mission start denied: no mission");
            return MavEnums.MAV_RESULT_DENIED;
        }
        state = FlightState.MISSION;
        currentSeq = 0;
        lastAnnouncedSeq = -1;
        holdSecondsLeft = 0;
        missionNotifiedComplete = false;
        beginCurrentLeg();
        SimLog.info("mission START: flying " + missions.size() + " items");
        pushStatus(MavEnums.MAV_SEVERITY_INFO, "Mission started");
        return MavEnums.MAV_RESULT_ACCEPTED;
    }

    private int handleRtl() {
        if (!state.armed()) {
            SimLog.warn("RTL rejected: not armed");
            return MavEnums.MAV_RESULT_DENIED;
        }
        startRtl();
        return MavEnums.MAV_RESULT_ACCEPTED;
    }

    private int handleLand() {
        if (!state.armed()) {
            return MavEnums.MAV_RESULT_DENIED;
        }
        physics.holdAt(0.0);
        return MavEnums.MAV_RESULT_ACCEPTED;
    }

    /**
     * MAV_CMD_DO_REPOSITION (192)：引导飞到指定经纬高并悬停保持。
     *
     * <p>编队后端（FR-04 队形变换逐点引导 / FR-08 偏差修正）把每个成员的目标位
     * 用这条命令下发。此前模拟器不认识它 ⇒ "unsupported command 192"、变换与
     * 保持链路在真机侧完全空转。
     *
     * <p>语义贴近 PX4 guided 模式：允许在任务执行中下发，立即把本机切到位置保持
     * （ARMED），朝目标位飞行，到位后悬停；再次收到 DO_REPOSITION 就更新目标继续飞。
     * 退出 MISSION 是必要的——否则 {@code advanceMission} 会把引导点判成"当前航点
     * 已到位"并推进到下一个 item（编队前置任务里就是 RTL 回家），编队当场散架。
     * lat/lon 传 0,0 表示只改高度（保持当前水平位置），与 PX4 同口径。
     */
    private int handleDoReposition(CommandLong cmd) {
        if (state == FlightState.CRASHED) {
            pushStatus(MavEnums.MAV_SEVERITY_ERROR, "Vehicle crashed: reboot required");
            return MavEnums.MAV_RESULT_DENIED;
        }
        if (!state.armed()) {
            SimLog.warn("DO_REPOSITION rejected: not armed");
            pushStatus(MavEnums.MAV_SEVERITY_WARNING, "Reposition denied: not armed");
            return MavEnums.MAV_RESULT_DENIED;
        }
        double lat = cmd.param5;
        double lon = cmd.param6;
        float alt = cmd.param7;
        if (Double.isNaN(alt)) {
            alt = (float) physics.alt();
        }
        if (lat == 0.0 && lon == 0.0) {
            physics.holdAt(Math.max(alt, 0.0));
            SimLog.info("DO_REPOSITION: hold at current position, alt="
                    + String.format("%.1f", (double) alt) + "m");
        } else {
            if (lat < -90 || lat > 90 || lon < -180 || lon > 180) {
                SimLog.warn("DO_REPOSITION rejected: lat/lon out of range ("
                        + lat + "," + lon + ")");
                return MavEnums.MAV_RESULT_DENIED;
            }
            double tn = GeoUtil.north(config.lat, config.lon, lat, lon);
            double te = GeoUtil.east(config.lat, config.lon, lat, lon);
            physics.setTarget(tn, te, Math.max(alt, 0.0));
            SimLog.info("DO_REPOSITION: fly to lat=" + lat + " lon=" + lon
                    + " alt=" + String.format("%.1f", (double) alt) + "m");
        }
        state = FlightState.ARMED;
        pushStatus(MavEnums.MAV_SEVERITY_INFO, "Repositioning");
        return MavEnums.MAV_RESULT_ACCEPTED;
    }

    // ------------------------------------------------------------------
    // flight control helpers
    // ------------------------------------------------------------------

    /** Enter RTL: climb to a safe altitude if needed, then fly home and land. */
    private void startRtl() {
        state = FlightState.RTL;
        double rtlAlt = Math.max(physics.alt(), 15.0);
        physics.setTarget(0, 0, rtlAlt);
        SimLog.info("RTL: returning home (target alt " + String.format("%.1f", rtlAlt) + "m)");
        pushStatus(MavEnums.MAV_SEVERITY_INFO, "Return to launch");
    }

    /** Mission leg initialization: set physics target from the current item. */
    private void beginCurrentLeg() {
        MissionItemInt item = missions.get(currentSeq);
        if (item == null) {
            SimLog.warn("mission item " + currentSeq + " missing, finishing mission");
            finishMission();
            return;
        }
        switch (item.command) {
            case MavEnums.MAV_CMD_NAV_TAKEOFF -> {
                // Hold position climb to item z.
                physics.holdAt(Math.max(item.z, 0.1));
                SimLog.info("wp " + item.seq + ": TAKEOFF to " + item.z + "m");
            }
            case MavEnums.MAV_CMD_NAV_WAYPOINT -> {
                double tn = GeoUtil.north(config.lat, config.lon, item.lat(), item.lon());
                double te = GeoUtil.east(config.lat, config.lon, item.lat(), item.lon());
                physics.setTarget(tn, te, Math.max(item.z, 0.0));
                SimLog.info("wp " + item.seq + ": fly to lat=" + item.lat()
                        + " lon=" + item.lon() + " alt=" + item.z + "m");
            }
            case MavEnums.MAV_CMD_NAV_RETURN_TO_LAUNCH -> {
                startRtl();
            }
            case MavEnums.MAV_CMD_NAV_LAND -> {
                double tn = GeoUtil.north(config.lat, config.lon, item.lat(), item.lon());
                double te = GeoUtil.east(config.lat, config.lon, item.lat(), item.lon());
                physics.setTarget(tn, te, 0.0);
            }
            case MavEnums.MAV_CMD_IMAGE_START_CAPTURE -> {
                // In-mission camera trigger (an orbit waypoint's photo item):
                // shoot immediately on reaching this item.
                try {
                    handleImageCapture(0);
                } catch (java.io.IOException e) {
                    SimLog.warn("in-mission capture failed: " + e.getMessage());
                }
                SimLog.info("wp " + item.seq + ": camera triggered in mission");
            }
            default -> {
                // Non-nav item (jump, delay...): no motion target; the tick
                // loop will announce it once and advance immediately.
                SimLog.info("wp " + item.seq + ": non-nav command " + item.command + ", skipping");
            }
        }
    }


    private void finishMission() {
        missionNotifiedComplete = true;
        SimLog.info("mission complete");
        pushStatus(MavEnums.MAV_SEVERITY_INFO, "Mission complete");
        startRtl();
    }

    // ------------------------------------------------------------------
    // 20 Hz tick loop
    // ------------------------------------------------------------------

    private void tickSafe() {
        try {
            synchronized (this) {
                tickOnce();
            }
        } catch (Throwable t) {
            SimLog.error("tick failed", t);
        }
    }

    private void tickOnce() throws IOException {
        // P1-opt: 缓存一次时间戳，避免同一 tick 内多次 JNI 调用 System.currentTimeMillis()。
        long nowMs = System.currentTimeMillis();
        double dt = TICK_MS / 1000.0;
        double bootSec = (nowMs - bootUnixMs) / 1000.0;

        // Fault injection: wind pushes the vehicle; link loss silences ALL
        // outbound MAVLink (telemetry black-hole, exactly like a lost radio).
        // P2-2: 写入复用数组，避免每 tick 分配 new double[2]。
        scenario.windVector(bootSec, reusableScenarioWind);
        if (reusableScenarioWind[0] != 0 || reusableScenarioWind[1] != 0) {
            physics.applyWind(dt, reusableScenarioWind[0], reusableScenarioWind[1]);
        }

        // M0b 环境气象注入（FR-08/09/11/23）：envModel 启用时叠加环境风 + 温度因子 + 告警双通道下传。
        // 与场景风独立叠加（applyWind 被调两次，残差泄漏 0.25 不变）；null 时跳过（DFX 4.5）。
        if (envModel != null && envEnabled) {
            envModel.evolve(dt);
            envModel.windVector(reusableEnvWind);
            physics.applyWind(dt, reusableEnvWind[0], reusableEnvWind[1]);
            physics.setTempDrainFactor(envModel.tempDrainFactor());
            // 告警双通道下传（FR-23）：EnvironmentAlert 消息 + STATUSTEXT（pushStatus 复用）
            for (EnvAlert a : envModel.checkAlerts()) {
                send(a.toMessage());
                pushStatus(a.severity(), a.text());
            }
        }

        // M4 物理模型切换（FR-10/FR-37）：
        // model=aero 时调 rotorAero.compute() → applyAeroThrust() 积分；
        // model=kinematics 时调 physics.tick(dt)（既有，FR-37）。
        // 气动模型异常 try-catch → 回退 physics.tick(dt) + WARN 日志（异常 5.2.2）。
        // M4 代码审查 #8：计算结果缓存到 lastAeroResult，供 sendRotorTelemetry 5Hz 复用。
        if ("aero".equals(physicsModel) && rotorAero != null && rotorConfig != null) {
            try {
                RotorAerodynamics.RotorAeroResult aeroResult = rotorAero.compute(
                        rotorConfig, new RotorAerodynamics.FlightState(
                                DRONE_MASS_KG, physics.vz(), physics.groundSpeed(),
                                physics.pitchRad(), physics.rollRad()));
                lastAeroResult = aeroResult;
                applyAeroThrust(aeroResult, dt);
            } catch (Exception e) {
                SimLog.warn("aero model failed, fallback to kinematics: " + e.getMessage());
                lastAeroResult = null;
                physics.tick(dt);
            }
        } else {
            physics.tick(dt);
        }
        advanceStateMachine(dt);
        reRequestIfStalled();

        // M2 执行机构 tick 驱动（FR-01/FR-07/FR-19）：actuatorsEnabled 时每个 tick 驱动 SprayPump + Gripper。
        // 在物理 tick 后调用，SprayPump 读取 physics.groundSpeed() 做流量耦合（FR-10）。
        if (actuatorsEnabled) {
            sprayPump.tick(dt);
            gripper.tick(dt);
            // 药量告警去重（FR-09）：warning 15% / critical 5% 各触发一次
            checkSprayChemicalAlerts();
            // 侧风禁喷告警去重（FR-17）
            checkCrosswindAlert();
        }

        // The synthetic-target world moves with the same clock as the drone.
        if (!groundTargets.isEmpty()) {
            groundTargets.tick(dt);
        }

        // Ground collision: terminal state. Checked before anything else -
        // a wreck must stop all further flight logic immediately.
        if (state != FlightState.CRASHED
                && terrain.collided(physics.north(), physics.east(), physics.alt())) {
            state = FlightState.CRASHED;
            physics.clearTarget();
            SimLog.error("CRASHED: terrain collision at n=" + physics.north()
                    + " e=" + physics.east() + " alt=" + physics.alt());
            pushStatus(MavEnums.MAV_SEVERITY_EMERGENCY, "Terrain collision - vehicle crashed");
        }

        // Geofence: leaving the polygon or busting the ceiling triggers the
        // fence failsafe (PX4 GF_ACTION=RTL default).
        if (state.armed() && state != FlightState.CRASHED) {
            GeoFence.Violation v = fence.violationAt(
                    physics.north(), physics.east(), physics.alt());
            if (v != null && !fenceViolationActive) {
                fenceViolationActive = true;
                SimLog.warn("FAILSAFE: geofence violation (" + v + ") -> RTL");
                pushStatus(MavEnums.MAV_SEVERITY_CRITICAL,
                        "Geofence violation (" + v + "), returning home");
                startRtl();
            } else if (v == null) {
                fenceViolationActive = false;
            }
        }

        // Autopilot failsafe evaluation (before the link black-hole so the
        // vehicle reacts even while the GCS sees nothing).
        runFailsafe();

        // Manual-stick timeout: revert to position hold when sticks go quiet.
        runManualTimeout();

        // M5 mesh 路由引擎 tick 驱动（FR-09/11/21 周期驱动）：
        // meshEnabled 时每个 tick 调 meshRouter.tick()，并更新本节点位置/电量供 HELLO 组装。
        if (meshEnabled) {
            meshRouter.updateState(
                    (int) Math.round(physics.lat() * 1e7),
                    (int) Math.round(physics.lon() * 1e7),
                    (int) Math.round(physics.alt() * 1000),
                    physics.batteryRemainingPct());
            meshRouter.tick(nowMs);
        }

        // M7 sat-relay 引擎 tick 驱动（FR-5.1 周期驱动）：
        // satRelayEnabled 时每个 tick 调 satRelayEngine.tick()，更新地面点位置供可见性计算。
        if (satRelayEnabled) {
            satRelayEngine.updateGroundPosition(physics.lat(), physics.lon());
            satRelayEngine.tick(nowMs);
        }

        // M6 移动基站载荷 tick 驱动（FR-CT-01 / FR-NFR-PERF-04）：
        // celltowerEnabled 时每个 tick 调 cellTower.tick()，更新位姿，1Hz 调 sendCellTowerStatus()。
        // 异常 try-catch 隔离，不影响 tick 主循环（FR-NFR-REL-01）。
        if (celltowerEnabled) {
            try {
                cellTower.updatePosition(
                        (int) Math.round(physics.lat() * 1e7),
                        (int) Math.round(physics.lon() * 1e7),
                        (int) Math.round(physics.alt() * 1000));
                cellTower.tick(nowMs);
                // 1Hz 状态广播

                if (nowMs - lastCellTowerStatusMs >= 1000) {
                    lastCellTowerStatusMs = nowMs;
                    sendCellTowerStatus();
                }
            } catch (Exception e) {
                SimLog.warn("celltower tick failed: " + e.getMessage());
            }
        }

        if (scenario.linkLost(bootSec)) {
            // Black-hole: skip every outbound message while the link is down.
            // Heartbeat watchdog on the cloud side must flag the drone offline.
            return;
        }
        telemetryRates(dt);

        // GPS loss: degrade the reported fix and warn once per outage.
        boolean gpsLost = scenario.gpsLost(bootSec);
        if (gpsLost && !gpsLossAnnounced) {
            gpsLossAnnounced = true;
            SimLog.warn("GPS fix lost (scenario)");
            pushStatus(MavEnums.MAV_SEVERITY_CRITICAL, "GPS fix lost");
        } else if (!gpsLost && gpsLossAnnounced) {
            gpsLossAnnounced = false;
            SimLog.info("GPS fix restored (scenario)");
            pushStatus(MavEnums.MAV_SEVERITY_NOTICE, "GPS fix restored");
        }
        checkBattery();

        // M11 自主决策（1Hz）：变化沿播报建议 + 下发 DECISION_EVENT(30051) +
        // 执行级门控（--autonomy-exec 开启时 RTL/避障限速生效）。坠毁后不再
        // 评估（对残骸发返航建议没有意义）；链路黑盒期间本段已被上方 return 跳过。
        if (state != FlightState.CRASHED) {
            autonomyAdvisor.tick(nowMs, buildAdvisorySnapshot(nowMs));
        }

        // M9 应急任务编排引擎 tick 驱动（FR-01 周期驱动）：
        // orchEngine 启用时每个 tick 调 orchEngine.tick()，驱动持续服务阶段超时检查。
        if (orchEngine != null) {
            orchEngine.tick(nowMs);
        }

        // C2 RID 遥测更新（FR-RID）：ridBroadcaster 启用时每个 tick 传入当前遥测数据。
        // emergency=true 当 failsafe 触发（RTL/HOLD）或车辆坠毁时。
        if (ridBroadcaster != null) {
            boolean emergency = state == FlightState.CRASHED
                    || state == FlightState.HOLD
                    || state == FlightState.RTL;
            ridBroadcaster.updateTelemetry(
                    physics.lat(), physics.lon(),
                    physics.alt(), physics.alt(),  // altBaro = altGeo（仿真无气压偏差）
                    physics.alt(),                 // height = 离地高度（仿真中 alt 即离地）
                    physics.headingDeg(),
                    physics.groundSpeed(),
                    physics.vz(),
                    state.flying() || physics.alt() > AIRBORNE_ALT,
                    emergency);
        }
    }

    /** True while the scenario black-holes the link (telemetry senders consult this). */
    private boolean linkDown() {
        return scenario.linkLost((System.currentTimeMillis() - bootUnixMs) / 1000.0);
    }

    // ------------------------------------------------------------------
    // autopilot failsafe layer
    // ------------------------------------------------------------------

    /**
     * Evaluate the failsafe triggers once per tick and apply the reaction.
     * Pilot commands received over the (still working) link override the
     * failsafe state until the next trigger edge.
     */
    private void runFailsafe() {
        double bootSec = (System.currentTimeMillis() - bootUnixMs) / 1000.0;
        int batteryPct = physics.batteryRemainingPct();
        if (scenario.batteryFault(bootSec)) {
            batteryPct = (int) scenario.batteryFaultPct(bootSec);
        }
        boolean gpsLost = scenario.gpsLost(bootSec);
        FailsafeController.Action action = failsafe.evaluate(
                state, lastGcsRxMs, System.currentTimeMillis(), batteryPct, gpsLost);
        switch (action) {
            case ENTER_RTL -> {
                // Remember where the mission stood so MISSION_CURRENT keeps
                // reporting a sensible seq after the failsafe RTL.
                if (state == FlightState.MISSION) {
                    missionNotifiedComplete = false;
                }
                SimLog.warn("FAILSAFE: datalink/battery critical -> RTL");
                pushStatus(MavEnums.MAV_SEVERITY_CRITICAL, "Failsafe RTL engaged");
                startRtl();
            }
            case ENTER_HOLD -> {
                // Hover at the current spot; the pre-emergency state is
                // remembered so the mission can resume when GPS returns.
                resumeAfterHold = state;
                SimLog.warn("FAILSAFE: GPS lost -> HOLD (hover)");
                pushStatus(MavEnums.MAV_SEVERITY_CRITICAL, "Failsafe: GPS lost, holding");
                physics.holdAt(physics.alt());
                state = FlightState.HOLD;
            }
            case RESUME_MISSION -> {
                FlightState back = resumeAfterHold;
                resumeAfterHold = null;
                if (back == FlightState.MISSION && missions.hasMission()) {
                    SimLog.info("FAILSAFE: GPS restored -> resume mission at seq " + currentSeq);
                    pushStatus(MavEnums.MAV_SEVERITY_NOTICE, "GPS restored, resuming mission");
                    state = FlightState.MISSION;
                    beginCurrentLeg();
                } else {
                    // Was armed-hover before the loss: return to plain ARMED.
                    SimLog.info("FAILSAFE: GPS restored -> back to ARMED");
                    state = FlightState.ARMED;
                }
            }
            case NONE -> { /* nothing to do */ }
        }
    }

    /** State to return to when a HOLD (GPS-loss failsafe) ends. */
    private FlightState resumeAfterHold;

    /** Last MANUAL_CONTROL arrival; 2s of silence reverts to position hold. */
    private long lastManualRxMs;

    /** Geofence violation edge flag (announce/RTL once per violation). */
    private boolean fenceViolationActive;

    /**
     * Virtual joystick: axes -1000..1000 (z: throttle 0..1000). Valid while
     * armed and not in an autopilot mode (MISSION/RTL/HOLD take precedence -
     * exactly like a PX4 mode switch).
     */
    private void handleManualControl(io.aerofleet.mavlink.messages.ManualControl mc) {
        lastManualRxMs = System.currentTimeMillis();
        if (state == FlightState.CRASHED) {
            return;
        }
        if (!state.armed()) {
            return; // sticks on the ground do nothing (like a real FC)
        }
        if (state == FlightState.MISSION || state == FlightState.RTL
                || state == FlightState.HOLD) {
            return; // autopilot modes own the vehicle
        }
        if (state == FlightState.ARMED) {
            state = FlightState.MANUAL;
            pushStatus(MavEnums.MAV_SEVERITY_NOTICE, "Manual control active");
            SimLog.info("MANUAL control active");
        }
        // Axis mapping (m/s and rad/s), ~8 m/s full deflection like cruise.
        double fwd = (mc.y / 1000.0) * 8.0;
        double right = (mc.x / 1000.0) * 8.0;
        double climb = ((mc.z - 500) / 500.0) * 3.0;
        double yawRate = -(mc.r / 1000.0) * 1.8;
        physics.setManualVelocity(fwd, right, climb, yawRate);
    }

    /** Revert to hover when the sticks go quiet (radio-like RC timeout). */
    private void runManualTimeout() {
        if (state == FlightState.MANUAL
                && System.currentTimeMillis() - lastManualRxMs > 2000) {
            state = FlightState.ARMED;
            physics.clearManual();
            physics.clearTarget();
            pushStatus(MavEnums.MAV_SEVERITY_WARNING, "Manual input timeout - position hold");
            SimLog.info("MANUAL timeout: position hold");
        }
    }

    private void advanceStateMachine(double dt) {
        switch (state) {
            case STANDBY, INIT, ARMED -> {
                // Hover targets are managed by commands; nothing periodic to do.
            }
            case MISSION -> advanceMission(dt);
            case RTL -> advanceRtl();
            case HOLD -> {
                // Hovering: position hold is handled by physics.holdAt; the
                // failsafe layer moves us out of HOLD when the fix returns.
            }
            default -> {
            }
        }
    }

    private void advanceMission(double dt) {
        MissionItemInt item = missions.get(currentSeq);
        if (item == null) {
            finishMission();
            return;
        }
        // Phase 1: hold at the waypoint for param1 seconds after arrival.
        if (holdSecondsLeft > 0) {
            holdSecondsLeft -= dt;
            return;
        }
        // Phase 2: wait until physics reaches this item's target.
        if (physics.hasTarget() && !physics.targetReached()) {
            return;
        }
        // Phase 3: waypoint reached (or instant item): announce once, then advance.
        if (item.seq != lastAnnouncedSeq) {
            lastAnnouncedSeq = item.seq;
            boolean needsHold = item.command == MavEnums.MAV_CMD_NAV_WAYPOINT && item.param1 > 0;
            if (needsHold) {
                holdSecondsLeft = item.param1;
                SimLog.info("wp " + item.seq + " reached, holding " + item.param1 + "s");
            } else {
                SimLog.info("wp " + item.seq + " reached");
            }
            pushStatus(MavEnums.MAV_SEVERITY_INFO, "Waypoint " + item.seq + " reached");
            if (needsHold) {
                return; // hold at the spot, next pass will consume holdSecondsLeft
            }
        }
        if (currentSeq + 1 < missions.size()) {
            currentSeq++;
            beginCurrentLeg();
        } else {
            finishMission();
        }
    }

    private void advanceRtl() {
        if (physics.alt() > ACCEPT_NEAR_GROUND) {
            // Still airborne: target is home at safe altitude, then descend.
            if (physics.targetReached()) {
                if (physics.alt() > RTL_DESCEND_SWITCH) {
                    // Arrived above home: start descending.
                    physics.holdAt(0.0);
                    SimLog.info("RTL: arrived home, descending");
                } else {
                    physics.setTarget(0, 0, 0.0);
                }
            }
        } else {
            // On the ground: mission over, disarm.
            state = FlightState.STANDBY;
            physics.clearTarget();
            SimLog.info("RTL: landed at home, disarm");
            pushStatus(MavEnums.MAV_SEVERITY_INFO, "Landed at home, disarmed");
        }
    }

    /**
     * True when the vehicle is committed to flight: executing a mission/RTL,
     * already airborne, or holding/climbing to a target well above the ground
     * (e.g. takeoff accepted and climbing). Disarm is denied in this state.
     */
    private boolean isFlying() {
        if (state.flying() || physics.alt() > AIRBORNE_ALT) {
            return true;
        }
        return physics.hasTarget() && physics.targetAlt() > AIRBORNE_ALT;
    }

    /** Above this altitude the vehicle counts as airborne (disarm denied). */
    private static final double AIRBORNE_ALT = 0.3;
    /** Above this altitude RTL first flies home, below it the target is the ground. */
    private static final double RTL_DESCEND_SWITCH = 0.5;
    private static final double ACCEPT_NEAR_GROUND = 0.15;

    // ------------------------------------------------------------------
    // telemetry scheduling (rate control on the 20 Hz tick)
    // ------------------------------------------------------------------

    private long tickCount;

    private void telemetryRates(double dt) throws IOException {
        tickCount++;
        // 1 Hz: every 20 ticks
        if (tickCount % 20 == 0) {
            sendHeartbeat();
            sendSysStatus();
            sendGpsRawInt();
            sendSystemTime();
            sendRadioStatus();
            sendLedStatus();
            // 飞行阶段 / 固件版本（2026-10-29 接线）：此前 sim 从不发 245/148，
            // 后端 landedState 恒 -1、flightSwVersion 恒 0，GCS 的「起飞中/降落中」只能靠
            // HEARTBEAT.custom_mode 猜（各固件口径还不同）。
            sendExtendedSysState();
            if (!autopilotVersionSent) {
                autopilotVersionSent = true;
                sendAutopilotVersion();
            }
            // M0b 环境状态上报（FR-24，1Hz）：envModel 启用时下传 ENVIRONMENT_STATUS
            if (envModel != null && envEnabled) {
                sendEnvironmentStatus();
            }
            // M2 负载状态上报（FR-29，1Hz）：actuatorsEnabled 时下传 PAYLOAD_STATUS
            if (actuatorsEnabled) {
                sendPayloadStatus();
            }
            // 遥感载荷设备环境读数（计费第 7 刀，1Hz）：envModel 启用时下传 PAYLOAD_ENV_STATUS
            if (envModel != null && envEnabled) {
                sendPayloadEnvStatus();
            }
            // M4 LiDAR 数据 1Hz（FR-21）：lidarSource 注入时下传 LidarDataMsg(30020)
            if (lidarSource != null) {
                sendLidarData();
            }
            // M3 热成像数据 1Hz（FR-21）：thermalSource 注入时下传 ThermalDataMsg(30012)。
            // 2026-10-24 接线：此前 ThermalDataMsg 在全仓零发送（P2 #19 分诊确证壳到 sim 侧）
            if (thermalSource != null) {
                sendThermalData();
            }
            // M4 雷达扫描（FR-06/FR-18/FR-19）：radar 启用时按 scanPeriodMs 周期扫描
            if (radar != null && radarEnabled && radarConfig != null) {
                runRadarScan();
            }
        }
        // 5 Hz: every 4 ticks
        if (tickCount % 4 == 0) {
            sendGlobalPosition();
            sendAttitude();
            // M3 避障检测 5Hz（FR-14）：obstacleDetector 启用时调 detect() → ObstacleReportMsg(30010) 上报
            // 与既有 5Hz 遥测同分频，未注入时不产生感知上报（DFX 4.5）
            if (obstacleDetector != null && obstacleEnabled) {
                runObstacleDetection();
            }
            // M4 气动遥测 5Hz（FR-20）：rotorAero 启用时下传 RotorTelemetryMsg(30019)
            if (rotorAero != null && rotorConfig != null && "aero".equals(physicsModel)) {
                sendRotorTelemetry();
            }
        }
        // M4 IMU 数据 10Hz（FR-22）：imuSource 注入时下传 ImuDataMsg(30021)
        if (imuSource != null && tickCount % 2 == 0) {
            sendImuData();
        }
        // M12 边缘推理（2026-10-04 接线）：EKF 融合 + 视频分析，被动观测不驱动飞控，
        // 内部自行分频（预测 20Hz / 更新与视觉 2Hz / 下发 1Hz），默认常开。
        edgeInference.tick(System.currentTimeMillis(), dt);
        // 2 Hz: every 10 ticks
        if (tickCount % 10 == 0) {
            sendVfrHud();
            // M2 喷洒状态上报（FR-26，2Hz）：actuatorsEnabled 时下传 SPRAY_STATUS
            if (actuatorsEnabled) {
                sendSprayStatus();
            }
        }
        // 2 Hz during mission
        if (state == FlightState.MISSION && tickCount % 10 == 0) {
            sendMissionCurrent();
        }
    }

    // ------------------------------------------------------------------
    // individual telemetry messages
    // ------------------------------------------------------------------

    /** 模拟器上报的固件版本（PX4 口径 major.minor.patch = 1.14.7）。 */
    static final int FLIGHT_SW_VERSION = (1 << 24) | (14 << 16) | 7;

    /** AUTOPILOT_VERSION 只发一次：真机在启动/被请求时上报，周期重发没有信息增量。 */
    private boolean autopilotVersionSent;

    /** 爬升率超过该值判「起飞中」，低于相反数判「降落中」（m/s）。 */
    private static final double CLIMB_THRESHOLD_MS = 0.5;

    /** 无爬升率且相对高度低于该值判「地面」（m）。 */
    private static final double GROUND_ALT_M = 0.5;

    /**
     * EXTENDED_SYS_STATE（1Hz）：飞行阶段的与机型无关真值（MAV_LANDED_STATE）。
     * <p>
     * 判据只看「是否上锁 / 爬升率 / 相对高度」，刻意不读 custom_mode——那正是这条消息
     * 存在的意义：换固件也不用改映射。
     */
    private void sendExtendedSysState() throws IOException {
        send(new ExtendedSysState(ExtendedSysState.VTOL_UNDEFINED,
                landedStateFor(state, physics.alt(), physics.vz())));
    }

    /** AUTOPILOT_VERSION（启动后一次）：固件版本与能力位，回答「这是哪版固件」。 */
    private void sendAutopilotVersion() throws IOException {
        send(new AutopilotVersion(0L, 0L, FLIGHT_SW_VERSION, 0, 0, 0, 0, 0,
                null, null, null, null));
    }

    /** 飞行状态 → MAV_LANDED_STATE 的纯映射（单测直接钉边界）。 */
    static int landedStateFor(FlightState s, double relAlt, double climb) {
        if (s == FlightState.CRASHED || !s.armed()) {
            return ExtendedSysState.LANDED_ON_GROUND;
        }
        if (climb > CLIMB_THRESHOLD_MS) {
            return ExtendedSysState.LANDED_TAKEOFF;
        }
        if (climb < -CLIMB_THRESHOLD_MS) {
            return ExtendedSysState.LANDED_LANDING;
        }
        if (relAlt <= GROUND_ALT_M) {
            return ExtendedSysState.LANDED_ON_GROUND;
        }
        return ExtendedSysState.LANDED_IN_AIR;
    }

    /** 主动心跳目标（--gcs-host 解析结果）；null=仅被动学习对端。 */
    private final java.net.InetSocketAddress activeGcsAddr;

    /** 解析 --gcs-host（host:port）为主动心跳目标；空/未配置返回 null（保持被动）。 */
    private static java.net.InetSocketAddress parseActiveGcsAddr(String gcsHost) {
        if (gcsHost == null || gcsHost.isBlank()) {
            return null;
        }
        int colon = gcsHost.lastIndexOf(':');
        if (colon <= 0 || colon >= gcsHost.length() - 1) {
            throw new IllegalArgumentException("--gcs-host must be host:port, got: " + gcsHost);
        }
        return new java.net.InetSocketAddress(
                gcsHost.substring(0, colon), Integer.parseInt(gcsHost.substring(colon + 1)));
    }

    private void sendHeartbeat() throws IOException {
        send(new Heartbeat(state.px4NavState(), MavEnums.MAV_TYPE_QUADROTOR, MavEnums.MAV_AUTOPILOT_PX4,
                state.baseMode(), state.mavState()));
        // 主动注册（--gcs-host）：额外向指定地址发一份心跳，让中继学习本机地址——
        // 应急 mesh「经中继被后端发现」的前提（中继须先学到 droneAddr 才转发 discovery）。
        // 被动学习对端的行为不变（send() 仍发向 getLastPeer）。
        if (activeGcsAddr != null) {
            Heartbeat hb = new Heartbeat(state.px4NavState(), MavEnums.MAV_TYPE_QUADROTOR,
                    MavEnums.MAV_AUTOPILOT_PX4, state.baseMode(), state.mavState());
            MavlinkFrame frame = signingEnabled
                    ? hb.toFrame(config.sysid, COMPONENT_ID, frameSeq.getAndIncrement() & 0xFF, signer)
                    : hb.toFrame(config.sysid, COMPONENT_ID, frameSeq.getAndIncrement() & 0xFF);
            transport.send(frame, activeGcsAddr);
        }
    }

    private void sendSysStatus() throws IOException {
        double bootSec = (System.currentTimeMillis() - bootUnixMs) / 1000.0;
        double voltage = physics.batteryVoltage();
        int pct = physics.batteryRemainingPct();
        if (scenario.batteryFault(bootSec)) {
            // Fault: cell failure - voltage sags and remaining % jumps to the
            // scripted critical level regardless of flight time so far.
            pct = (int) scenario.batteryFaultPct(bootSec);
            voltage = DronePhysics.VOLT_EMPTY - 0.15;
        }
        int load = state.flying() ? 600 : 350;
        send(new SysStatus(0, 0, 0, load, (int) (voltage * 1000),
                state.armed() ? 180 : 0, pct));
    }

    // ------------------------------------------------------------------
    // RADIO_STATUS (E1): link quality as geometry sees it
    // ------------------------------------------------------------------

    /** RSSI below this for this long -> one low-link WARNING (throttled). */
    private static final double LINK_WARN_DBM = -90.0;
    private static final long LINK_WARN_SUSTAIN_MS = 5_000;
    private static final long LINK_WARN_THROTTLE_MS = 60_000;
    /** Last RSSI sample [dBm] and low-link state for the warning logic. */
    private double lastRssiDbm = 0;
    private long lowLinkSinceMs;
    private long lastLinkWarnMs;

    /**
     * 1 Hz link report: the radio module's view of the downlink. rssi is
     * SiK-style raw (2x dB), remrssi mirrors it (symmetric link at this
     * abstraction), txbuf is free (UDP has no real buffer pressure), noise
     * is a quiet channel. Also drives the low-link warning: sustained
     * -90 dBm for 5 s emits one WARNING, re-armed after 60 s.
     */
    private void sendRadioStatus() throws IOException {
        double dbm = radio.rssiDbm(physics.north(), physics.east(), physics.alt());
        lastRssiDbm = dbm;
        long now = System.currentTimeMillis();
        if (dbm < LINK_WARN_DBM) {
            if (lowLinkSinceMs == 0) {
                lowLinkSinceMs = now;
            } else if (now - lowLinkSinceMs > LINK_WARN_SUSTAIN_MS
                    && now - lastLinkWarnMs > LINK_WARN_THROTTLE_MS) {
                lastLinkWarnMs = now;
                SimLog.warn(String.format("link quality poor: %.0f dBm", dbm));
                pushStatus(MavEnums.MAV_SEVERITY_WARNING,
                        String.format("Link quality poor: %.0f dBm - check range/terrain", dbm));
            }
        } else {
            lowLinkSinceMs = 0;
        }
        int raw = RadioEnvironment.toSikUnits(dbm);
        send(new RadioStatus(raw, raw, 100, 20, 20, 0, 0));
    }

    /** Truth HTTP exposes the same RSSI for e2e assertions (debug aid). */
    public double currentRssiDbm() {
        return lastRssiDbm;
    }

    private void sendGlobalPosition() throws IOException {
        double bootSec = (System.currentTimeMillis() - bootUnixMs) / 1000.0;
        int hdg = (int) Math.round(Math.toDegrees(DronePhysics.normalizeAngle(physics.yawRad())) * 100);
        // With GPS noise the reported fix wanders; with GPS loss it freezes at
        // the last good spot (an EKF without external aid coasts on dead-reckoning,
        // the position simply stops updating for the fault test's purpose).
        double outLat;
        double outLon;
        if (scenario.gpsLost(bootSec)) {
            outLat = lastGoodLat;
            outLon = lastGoodLon;
        } else {
            double noise = scenario.gpsNoiseRadius(bootSec);
            outLat = physics.reportedLat(noise);
            outLon = physics.reportedLon(noise);
            lastGoodLat = outLat;
            lastGoodLon = outLon;
        }
        // Reported altitude carries the barometer drift scenario offset;
        // a bad baro makes the GCS altitude read slowly diverge from truth.
        double altReported = physics.alt() + scenario.baroDriftM(bootSec);
        send(new GlobalPositionInt((int) physics.bootMillis(),
                (int) Math.round(outLat * 1e7),
                (int) Math.round(outLon * 1e7),
                (int) Math.round(altReported * 1000),
                (int) Math.round(altReported * 1000),
                (int) Math.round(vxNorth() * 100),
                (int) Math.round(vyEast() * 100),
                (int) Math.round(-physics.vz() * 100), // NED: down positive
                hdg == 0 ? 0 : hdg % 36000));
    }

    /** Last valid GPS fix, frozen during GPS loss. */
    private double lastGoodLat;
    private double lastGoodLon;

    private void sendAttitude() throws IOException {
        double bootSec = (System.currentTimeMillis() - bootUnixMs) / 1000.0;
        // Sensor-fault scenarios corrupt the REPORTED attitude only; the
        // vehicle keeps flying on true values (an EKF with a biased gyro).
        double biasRad = Math.toRadians(scenario.imuBiasDeg(bootSec));
        double magRad = Math.toRadians(scenario.magWanderDeg(bootSec));
        send(new Attitude((int) physics.bootMillis(),
                (float) (physics.rollRad() + biasRad * 0.3),
                (float) (physics.pitchRad() + biasRad * 0.2),
                (float) DronePhysics.normalizeAngle(physics.yawRad() + biasRad + magRad),
                0f, 0f, 0f));
    }

    private void sendVfrHud() throws IOException {
        double bootSec = (System.currentTimeMillis() - bootUnixMs) / 1000.0;
        int throttle = state.flying() ? 55 : (state.armed() ? 10 : 0);
        double altReported = physics.alt() + scenario.baroDriftM(bootSec);
        send(new VfrHud((float) physics.groundSpeed(), (float) physics.groundSpeed(),
                (float) altReported, (float) physics.vz(), physics.headingDeg(), throttle));
    }

    private void sendGpsRawInt() throws IOException {
        double bootSec = (System.currentTimeMillis() - bootUnixMs) / 1000.0;
        boolean lost = scenario.gpsLost(bootSec);
        double noise = lost ? 0 : scenario.gpsNoiseRadius(bootSec);
        // fixType 0 = NO_FIX, satellites drop to 0 while lost.
        send(new GpsRawInt(System.currentTimeMillis() * 1000L,
                (int) Math.round((lost ? lastGoodLat : physics.reportedLat(noise)) * 1e7),
                (int) Math.round((lost ? lastGoodLon : physics.reportedLon(noise)) * 1e7),
                (int) Math.round(physics.alt() * 1000),
                lost ? (short) 9999 : 90,
                lost ? (short) 9999 : 80,
                (int) Math.round(physics.groundSpeed() * 100),
                (int) Math.round(Math.toDegrees(DronePhysics.normalizeAngle(physics.yawRad())) * 100),
                lost ? 0 : rtkFixType(),
                lost ? 0 : 12, 0));
    }

    /**
     * F6 RTK：GPS_FIX_TYPE 口径——3=3D_FIX(单点) / 5=RTK_FLOAT / 6=RTK_FIXED
     *（MAVLink common.xml；PX4 同口径）。
     * <p>
     * <b>上界语义</b>（GAPS §十.10-1 裁决 B 案，2026-10-26）：{@code --rtk} 声明的是
     * 能力**上界**而非事实——只有在新鲜度窗口（{@link #rtcmFreshWindowMs}）内真的
     * 收到过 {@code GPS_RTCM_DATA} 改正数，才按上界上报 5/6；否则一律 3D_FIX。
     * 未配置 {@code --rtk} 的机器收到改正数也**不**抬升——上界是 3。
     * 这样 NTRIP 断链会立刻在界面上「掉精度」，而不是继续显示厘米级（假绿）。
     */
    int rtkFixType() {
        int ceiling = switch (config.rtkMode) {
            case "fixed" -> 6;
            case "float" -> 5;
            default -> 3;
        };
        if (ceiling < 5) {
            return 3;   // 未配置 RTK：上界即 3，改正数不越过 --rtk 声明的能力
        }
        long last = lastRtcmAtMs;
        boolean fresh = last > 0
                && System.currentTimeMillis() - last <= rtcmFreshWindowMs;
        return fresh ? ceiling : 3;
    }

    private void sendSystemTime() throws IOException {
        send(new SystemTimeMsg((System.currentTimeMillis() - bootUnixMs) * 1000L,
                (int) physics.bootMillis()));
    }

    private void sendMissionCurrent() throws IOException {
        int missionState = switch (state) {
            case MISSION -> MavEnums.MISSION_STATE_ACTIVE;
            case RTL -> missionNotifiedComplete
                    ? MavEnums.MISSION_STATE_COMPLETE : MavEnums.MISSION_STATE_ACTIVE;
            // Failsafe hover pauses the mission until GPS returns.
            case HOLD -> MavEnums.MISSION_STATE_PAUSED;
            default -> missions.hasMission()
                    ? MavEnums.MISSION_STATE_NOT_STARTED : MavEnums.MISSION_STATE_NO_MISSION;
        };
        send(new MissionCurrent(currentSeq, missions.size(), missionState, 0,
                0, 0, 0));
    }

    /** Send HOME_POSITION once a peer connects (common GCS convenience). */
    private void maybeSendHome() throws IOException {
        send(new HomePosition((int) Math.round(config.lat * 1e7),
                (int) Math.round(config.lon * 1e7), 0));
    }

    // ------------------------------------------------------------------
    // LED control (FR-12) + status text + battery warning
    // ------------------------------------------------------------------

    /**
     * FR-12 灯光命令处理：更新 ledState + 记日志 + 回 COMMAND_ACK。
     * 在 onFrame 的 synchronized block 内调用，与既有消息处理一致。
     */
    private void handleLedControl(LedControlMsg led) throws IOException {
        ledState = new LedState(
                led.on, led.pattern, led.brightness, led.freq,
                led.phaseStartUs, led.colorR, led.colorG, led.colorB);
        String patternName = (led.pattern >= 0
                && led.pattern < io.aerofleet.mavlink.enums.LightPattern.values().length)
                ? io.aerofleet.mavlink.enums.LightPattern.values()[led.pattern].name()
                : ("#" + led.pattern);
        SimLog.info("LED: on=" + led.on + " pattern=" + patternName
                + " brightness=" + led.brightness + "% freq=" + led.freq + "Hz"
                + " rgb=" + led.colorR + "/" + led.colorG + "/" + led.colorB);
        // 回 COMMAND_ACK（灯光命令 fire-and-forget，但模拟器回 ACK 便于后端聚合）
        send(new CommandAck(LedControlMsg.ID, MavEnums.MAV_RESULT_ACCEPTED, 255, 0, 0, 0));
    }

    // ------------------------------------------------------------------
    // M0b 环境配置命令（FR-28，NEXUS 私有区命令 30080-30082）
    // ------------------------------------------------------------------

    /** MAV_CMD 30080（原 310）：设置风速/风向（FR-28）。param1=风速 m/s，param2=风向 deg。 */
    private int handleEnvSetWind(CommandLong cmd, int senderSysid) {
        if (envModel == null) return MavEnums.MAV_RESULT_UNSUPPORTED;
        if (senderSysid != GCS_SYSID) return MavEnums.MAV_RESULT_DENIED;
        double speed = cmd.param1;
        double dir = cmd.param2;
        if (speed < 0 || speed > 50 || dir < 0 || dir >= 360) {
            return MavEnums.MAV_RESULT_DENIED;
        }
        envModel.overrideWind(speed, dir);
        return MavEnums.MAV_RESULT_ACCEPTED;
    }

    /** MAV_CMD 30081（原 311）：设置天气/降雨率（FR-28）。param1=weatherCode[0-4]，param2=rainRate[0-255]。 */
    private int handleEnvSetWeather(CommandLong cmd, int senderSysid) {
        if (envModel == null) return MavEnums.MAV_RESULT_UNSUPPORTED;
        if (senderSysid != GCS_SYSID) return MavEnums.MAV_RESULT_DENIED;
        int weatherCode = (int) Math.round(cmd.param1);
        int rainRate = (int) Math.round(cmd.param2);
        if (weatherCode < 0 || weatherCode > 4 || rainRate < 0 || rainRate > 255) {
            return MavEnums.MAV_RESULT_DENIED;
        }
        envModel.overrideWeather(Weather.of(weatherCode), rainRate);
        return MavEnums.MAV_RESULT_ACCEPTED;
    }

    /** MAV_CMD 30082（原 312）：设置告警阈值（FR-28）。param1=windWarn，param2=windCrit。 */
    private int handleEnvSetThresholds(CommandLong cmd, int senderSysid) {
        if (envModel == null) return MavEnums.MAV_RESULT_UNSUPPORTED;
        if (senderSysid != GCS_SYSID) return MavEnums.MAV_RESULT_DENIED;
        double windWarn = cmd.param1;
        double windCrit = cmd.param2;
        if (windWarn >= windCrit) {
            return MavEnums.MAV_RESULT_DENIED;
        }
        envModel.overrideThresholds(windWarn, windCrit);
        return MavEnums.MAV_RESULT_ACCEPTED;
    }

    /**
     * FR-12 灯光状态上报（1Hz，复用 STATUSTEXT 通道）。
     * 未开灯不上报（DFX 4.5 既有模拟器行为不变）。
     */
    private void sendLedStatus() throws IOException {
        LedState s = ledState;
        if (!s.on) {
            return;  // 未开灯不上报
        }
        String status = String.format("LED:on:%d:%d:%d:%d:%d",
                s.pattern, s.colorR, s.colorG, s.colorB, s.brightness);
        send(new Statustext(MavEnums.MAV_SEVERITY_INFO, status, 0, 0));
    }

    /**
     * M0b 环境状态上报（FR-24，1Hz）：下传 ENVIRONMENT_STATUS 消息。
     * 由 telemetryRates 1Hz 分频块调用，envModel != null 时生效。
     */
    private void sendEnvironmentStatus() throws IOException {
        send(envModel.toStatusMessage());
    }

    // ------------------------------------------------------------------
    // M2 喷洒/抛投控制命令（FR-14/FR-20/FR-21，NEXUS 私有区命令 30083-30085）
    // ------------------------------------------------------------------

    /**
     * MAV_CMD 30083（原 320）：喷洒控制（FR-14）。
     * param1=command 枚举（0=ENABLE/1=DISABLE/2=SET_RATE/3=EMERGENCY_STOP），
     * param2=targetRate mL/s，param3=sprayWidth cm。
     */
    private int handleSprayControl(CommandLong cmd, int senderSysid) {
        if (sprayPump == null) return MavEnums.MAV_RESULT_UNSUPPORTED;
        if (senderSysid != GCS_SYSID) return MavEnums.MAV_RESULT_DENIED;
        int subCmd = (int) Math.round(cmd.param1);
        switch (subCmd) {
            case 0 -> {  // ENABLE
                sprayPump.enable();
                return MavEnums.MAV_RESULT_ACCEPTED;
            }
            case 1 -> {  // DISABLE
                sprayPump.disable();
                return MavEnums.MAV_RESULT_ACCEPTED;
            }
            case 2 -> {  // SET_RATE
                double rate = cmd.param2;
                if (rate < 0 || rate > sprayPump.rateMax()) {
                    return MavEnums.MAV_RESULT_DENIED;  // 流量双向校验（FR-03 安全性）
                }
                sprayPump.setRate(rate);
                return MavEnums.MAV_RESULT_ACCEPTED;
            }
            case 3 -> {  // EMERGENCY_STOP
                sprayPump.emergencyStop();
                SimLog.warn("Spray emergency stop invoked");
                return MavEnums.MAV_RESULT_ACCEPTED;
            }
            default -> {
                return MavEnums.MAV_RESULT_UNSUPPORTED;
            }
        }
    }

    /**
     * MAV_CMD 30084（原 321）：抛投控制（FR-20/FR-21）。
     * param1=command 枚举（0=GRAB/1=RELEASE/2=RESET），
     * param2=payloadId，param3=payloadWeight kg，param4=payloadVolume L。
     */
    private int handleGripperControl(CommandLong cmd, int senderSysid) {
        if (gripper == null) return MavEnums.MAV_RESULT_UNSUPPORTED;
        if (senderSysid != GCS_SYSID) return MavEnums.MAV_RESULT_DENIED;
        int subCmd = (int) Math.round(cmd.param1);
        switch (subCmd) {
            case 0 -> {  // GRAB
                int payloadId = (int) Math.round(cmd.param2);
                double weightKg = cmd.param3;
                double volumeL = cmd.param4;
                PayloadItem item = new PayloadItem(payloadId, weightKg, volumeL, 0);
                boolean ok = gripper.grab(item);
                if (!ok) {
                    SimLog.warn("Gripper grab rejected: state=" + gripper.gripperState()
                            + " weight=" + weightKg + "kg max=" + gripper.payloadMax() + "kg");
                    return MavEnums.MAV_RESULT_DENIED;
                }
                return MavEnums.MAV_RESULT_ACCEPTED;
            }
            case 1 -> {  // RELEASE
                double[] ll = currentLatLon();
                boolean ok = gripper.release(ll[0], ll[1]);
                if (!ok) {
                    SimLog.warn("Gripper release rejected: state=" + gripper.gripperState());
                    return MavEnums.MAV_RESULT_DENIED;
                }
                return MavEnums.MAV_RESULT_ACCEPTED;
            }
            case 2 -> {  // RESET
                gripper.reset();
                return MavEnums.MAV_RESULT_ACCEPTED;
            }
            default -> {
                return MavEnums.MAV_RESULT_UNSUPPORTED;
            }
        }
    }

    /** MAV_CMD 30085（原 322）：负载查询（FR-34）→ 立即发送 PAYLOAD_STATUS 消息。 */
    private int handlePayloadQuery(int senderSysid) throws java.io.IOException {
        if (gripper == null) return MavEnums.MAV_RESULT_UNSUPPORTED;
        sendPayloadStatus();
        return MavEnums.MAV_RESULT_ACCEPTED;
    }

    // ------------------------------------------------------------------
    // M2 喷洒/负载遥测上报（FR-26/FR-29）
    // ------------------------------------------------------------------

    /**
     * FR-26 2Hz 喷洒状态上报：下传 SPRAY_STATUS(30003) 消息。
     * 由 telemetryRates 2Hz 分频块调用，actuatorsEnabled 时生效。
     */
    private void sendSprayStatus() throws IOException {
        send(new io.aerofleet.mavlink.messages.SprayStatus(
                sprayPump.getState().enabled(),
                (int) Math.round(sprayPump.actualRate()),
                (int) Math.round(sprayPump.remainingChemical()),
                (int) Math.round(sprayPump.coveragePercent()),
                sprayPump.lowChemical(),
                (int) Math.round(sprayPump.driftOffsetAngle() * 100),  // cdeg
                (int) Math.round(sprayPump.flowCorrection() * 100)));  // %
    }

    /**
     * FR-29 1Hz 负载状态上报：下传 PAYLOAD_STATUS(30006) 消息。
     * 由 telemetryRates 1Hz 分频块调用，actuatorsEnabled 时生效。
     */
    private void sendPayloadStatus() throws IOException {
        PayloadModel payload = gripper.payload();
        send(new io.aerofleet.mavlink.messages.PayloadStatus(
                gripper.gripperState().ordinal(),
                (int) Math.round(payload.totalWeight() * 1000),  // cg（克，×10 实际是 cg=centigram，这里用 g×10=cg）
                (int) Math.round(payload.totalVolume() * 100),   // cL（厘升，×10）
                0,  // remainingSites（配送站点数由 cloud-backend DeliverySequence 管理，sim 侧不持有）
                0,  // currentSiteIndex
                0));  // dropAccuracyCm
    }

    /**
     * 遥感载荷设备环境读数上报（计费第 7 刀，1Hz）：下传 PAYLOAD_ENV_STATUS(30065)。
     * 由 telemetryRates 1Hz 分频块调用，envModel 启用时生效。
     * 风阻口径 A（机载计算）：0.5·ρ·v²·Cd·A，v 取环境风速 m/s。
     */
    private void sendPayloadEnvStatus() throws IOException {
        EnvironmentState s = envModel.snapshot();
        double windSpeed = s.windSpeed();
        double windResistance = 0.5 * AIR_DENSITY_KG_M3 * windSpeed * windSpeed
                * PAYLOAD_DRAG_CD * PAYLOAD_FRONTAL_AREA_M2;
        send(new PayloadEnvStatus(
                (int) Math.round((s.temperature() + DEVICE_SELF_HEAT_C) * 100), // 0.01℃
                (int) Math.round(s.humidity()),                                 // %
                (int) Math.round(windResistance * 100),                         // 0.01N
                payloadTypeCode()));
    }

    /** 载荷类型枚举码（0=热成像/1=多光谱/2=激光雷达/3=RGB），按已装配的遥感源推断。 */
    private int payloadTypeCode() {
        if (lidarSource != null) return 2;
        if (thermalSource != null) return 0;
        return 3;
    }

    /**
     * FR-09 药量低告警去重：chemicalPercent < 15 → WARNING；< 5 → CRITICAL。
     * 由 tickOnce 在 actuatorsEnabled 块内调用。
     */
    private void checkSprayChemicalAlerts() {
        double pct = sprayPump.chemicalPercent();
        if (pct < 5.0 && !sprayLowCriticalWarned) {
            sprayLowCriticalWarned = true;
            sprayLowWarned = true;  // critical 隐含 warning
            SimLog.warn(String.format("Spray chemical CRITICAL: %.1f%% < 5%%", pct));
            pushStatus(MavEnums.MAV_SEVERITY_CRITICAL,
                    String.format("Spray chemical critical: %.1f%%", pct));
        } else if (pct < 15.0 && !sprayLowWarned) {
            sprayLowWarned = true;
            SimLog.warn(String.format("Spray chemical LOW: %.1f%% < 15%%", pct));
            pushStatus(MavEnums.MAV_SEVERITY_WARNING,
                    String.format("Spray chemical low: %.1f%%", pct));
        }
    }

    /**
     * FR-17 侧风禁喷告警去重：crosswindPaused 变为 true 时触发 WARNING。
     * 由 tickOnce 在 actuatorsEnabled 块内调用。
     */
    private void checkCrosswindAlert() {
        if (sprayPump.crosswindPaused() && !crosswindWarned) {
            crosswindWarned = true;
            SimLog.warn("Crosswind no-spray: wind speed exceeds threshold, spray paused");
            pushStatus(MavEnums.MAV_SEVERITY_WARNING,
                    "Crosswind no-spray: spray paused");
        } else if (!sprayPump.crosswindPaused() && crosswindWarned) {
            crosswindWarned = false;
            SimLog.info("Crosswind no-spray cleared: spray resumed");
        }
    }

    /** 当前无人机经纬度（投放位置记录用）。 */
    private double[] currentLatLon() {
        double bootSec = (System.currentTimeMillis() - bootUnixMs) / 1000.0;
        double noise = scenario.gpsNoiseRadius(bootSec);
        return new double[]{physics.reportedLat(noise), physics.reportedLon(noise)};
    }

    // ------------------------------------------------------------------
    // M3 感知成像增强（FR-12/FR-14）：避障检测 + 感知数据源注入
    // ------------------------------------------------------------------

    /**
     * FR-14 5Hz 避障检测：调 obstacleDetector.detect() → ObstacleReportMsg(30010) 上报。
     * 异常 try-catch + WARN 日志，不中断 tick 循环（异常 5.4.2）。
     */
    private void runObstacleDetection() {
        try {
            // 先给超声波喂一次读数。缺这一步，UltrasonicSource.lastReadings 永远是 null，
            // detect() 便恒返回 threat=NONE（FR-13 的"无障碍"分支）——M3 避障在生产里
            // 从来没真正工作过，而单测因为自己调了 measure() 看不出来。
            feedUltrasonicFromScenario();
            ObstacleDetector.ObstacleReport report = obstacleDetector.detect();
            // 经 ObstacleReportMsg(30010) 上报至 cloud-backend
            float dist = report.distance() == Double.MAX_VALUE
                    ? Float.MAX_VALUE : (float) report.distance();
            send(new ObstacleReportMsg(
                    dist,
                    (float) report.directionDeg(),
                    System.currentTimeMillis(),
                    report.threat().ordinal(),
                    report.type().ordinal(),
                    config.sysid));
        } catch (Exception e) {
            SimLog.warn("obstacle detect failed: " + e.getMessage());
        }
    }

    /**
     * 把 {@code obstacle:} 场景事件换算成 4 路超声波读数喂给 {@link UltrasonicSource}。
     * <p>
     * 方位角按<b>相对机头</b>定义，所以这里不需要把无人机位姿接进感知层：
     * 事件本身就是"机头正前方偏 X 度、r 米处"。无 obstacle 事件时也照样喂一次
     * 满量程读数，让 {@code lastReadings} 从 null 变为"确实测过、确实没障碍"，
     * 这样 {@code detect()} 走的是真实路径而不是 null 早退分支。
     * <p>
     * {@code obstacleDetector} 可能被 {@code setObstacleDetector} 换成别的 DepthSource
     * （standard 模式允许注入高端传感器作冗余），那种情况下超声波不该覆盖它 ——
     * 只有当超声波确实是当前数据源时才喂。
     */
    private void feedUltrasonicFromScenario() {
        if (ultrasonicSource == null) {
            return;
        }
        if (obstacleDetector != null && obstacleDetector.source() != ultrasonicSource) {
            return;   // 上层已换成别的 DepthSource，别去覆盖它
        }
        double bootSec = (System.currentTimeMillis() - bootUnixMs) / 1000.0;
        double rangeM = scenario.obstacleRangeM(bootSec);
        double bearing = scenario.obstacleBearingDeg(bootSec);
        ultrasonicSource.measureFromBearing(
                Double.isNaN(rangeM) ? ultrasonicSource.maxRangeM() : rangeM,
                Double.isNaN(bearing) ? 0.0 : bearing);
    }

    /**
     * 注入深度数据源（FR-12）。null 表示不启用深度感知。
     * <p>
     * budget toy 模式下忽略注入（toy 模式强制使用超声波避障，DFX 4.5）；
     * standard 模式下允许注入高端 DepthSource 作为双冗余补充（超声波仍作为主避障源）。
     */
    public void setDepthSource(DepthSource depthSource) {
        if (BudgetMode.TOY == budgetMode) {
            SimLog.warn("Budget mode toy: ultrasonic forced, ignoring setDepthSource");
            return;
        }
        this.depthSource = depthSource;
    }

    /**
     * 注入避障检测器（FR-13/FR-14）。null 表示不启用避障检测。
     * <p>
     * budget toy 模式下忽略注入（toy 模式自动装配超声波避障，DFX 4.5）；
     * standard 模式下允许注入自定义检测器（覆盖超声波默认检测器）。
     */
    public void setObstacleDetector(ObstacleDetector obstacleDetector) {
        if (BudgetMode.TOY == budgetMode) {
            SimLog.warn("Budget mode toy: ultrasonic detector forced, ignoring setObstacleDetector");
            return;
        }
        this.obstacleDetector = obstacleDetector;
    }

    /** 启用/禁用避障检测（FR-14）。 */
    public void setObstacleEnabled(boolean enabled) {
        this.obstacleEnabled = enabled;
    }

    // ------------------------------------------------------------------
    // M4 硬件抽象（FR-01~FR-22）：数据源注入 + 气动切换 + 硬件数据上报
    // ------------------------------------------------------------------

    /** 注入相控阵雷达（FR-01）。null 表示不启用雷达。budget toy/standard 模式下忽略注入（DFX 4.5）。 */
    public void setRadar(PhasedArrayRadar radar) {
        if (BudgetMode.TOY == budgetMode || BudgetMode.STANDARD == budgetMode) {
            SimLog.warn("Budget mode " + budgetMode.cliValue() + ": radar disabled, ignoring setRadar");
            return;
        }
        this.radar = radar;
    }

    /** 注入雷达扫描配置（FR-03）。 */
    public void setRadarConfig(RadarScanConfig radarConfig) {
        this.radarConfig = radarConfig;
    }

    /** 启用/禁用雷达扫描（FR-06）。 */
    public void setRadarEnabled(boolean enabled) {
        this.radarEnabled = enabled;
    }

    /** 注入旋翼气动模型（FR-07）。null 表示不启用气动模型。 */
    public void setRotorAero(RotorAerodynamics rotorAero) {
        this.rotorAero = rotorAero;
    }

    /** 注入旋翼气动配置（FR-26）。 */
    public void setRotorConfig(RotorConfig rotorConfig) {
        this.rotorConfig = rotorConfig;
    }

    /** 注入 LiDAR 数据源（FR-12）。null 表示不启用 LiDAR。budget toy 模式下忽略注入（DFX 4.5）。 */
    public void setLidarSource(LiDARSource lidarSource) {
        if (BudgetMode.TOY == budgetMode) {
            SimLog.warn("Budget mode toy: lidar disabled, ignoring setLidarSource");
            return;
        }
        this.lidarSource = lidarSource;
    }

    /** 注入 IMU 数据源（FR-15）。null 表示不启用 IMU。 */
    public void setImuSource(ImuSource imuSource) {
        this.imuSource = imuSource;
    }

    /** 注入热成像数据源（FR-04）。null 表示不启用热成像。budget toy/standard 模式下忽略注入（DFX 4.5）。 */
    public void setThermalSource(ThermalSource thermalSource) {
        if (BudgetMode.TOY == budgetMode || BudgetMode.STANDARD == budgetMode) {
            SimLog.warn("Budget mode " + budgetMode.cliValue() + ": thermal disabled, ignoring setThermalSource");
            return;
        }
        this.thermalSource = thermalSource;
    }

    /** 当前热成像数据源（供 tickOnce 读取，null 表示未注入）。 */
    public ThermalSource getThermalSource() {
        return thermalSource;
    }

    /** 实际绑定的本地 UDP 端口（`--port=0` 时由内核分配，供测试读回）。 */
    public int getLocalPort() {
        return transport.getLocalPort();
    }

    // ------------------------------------------------------------------
    // 丐版模式（budget）传感器查询接口（供集成测试/监控验证装配状态）
    // ------------------------------------------------------------------

    /** 当前 budget 模式（null=完整版，TOY/STANDARD/ADVANCED/EMERGENCY_TOY/EMERGENCY_STANDARD=丐版模式）。 */
    public BudgetMode getBudgetMode() {
        return budgetMode;
    }

    /** 当前深度数据源（供测试验证，null 表示未注入）。 */
    public DepthSource getDepthSource() {
        return depthSource;
    }

    /** 当前避障检测器（供测试验证，null 表示未注入）。 */
    public ObstacleDetector getObstacleDetector() {
        return obstacleDetector;
    }

    /** 丐版超声波传感器（budget toy/standard 模式自动实例化，null 表示未启用）。 */
    public UltrasonicSource getUltrasonicSource() {
        return ultrasonicSource;
    }

    /** 丐版红外阵列热源（budget toy/standard 模式自动实例化，null 表示未启用）。 */
    public BudgetThermalSource getBudgetThermalSource() {
        return budgetThermalSource;
    }

    /** 丐版光流定位数据源（budget toy 模式自动实例化，null 表示未启用）。 */
    public OpticalFlowSource getOpticalFlowSource() {
        return opticalFlowSource;
    }

    /**
     * 切换物理模型（FR-10/FR-37）。
     *
     * @param model "kinematics"=运动学（默认），"aero"=气动模型
     */
    public void setPhysicsModel(String model) {
        if (!"kinematics".equals(model) && !"aero".equals(model)) {
            throw new IllegalArgumentException(
                    "physicsModel must be 'kinematics' or 'aero', got " + model);
        }
        this.physicsModel = model;
    }

    /** 当前物理模型。 */
    public String getPhysicsModel() {
        return physicsModel;
    }

    /**
     * FR-10 气动模型推力积分：将气动计算结果应用到 physics。
     * <p>
     * M4 代码审查 #7：当前为设计简化阶段，气动模型仅产生遥测上报（RotorTelemetryMsg），
     * 不影响物理积分。此处仍调用 physics.tick(dt) 维持运动学积分。
     * 真实实现应通过 result 中的推力 → 加速度 → 速度积分，但 DronePhysics.java 不修改约束，
     * 故气动推力暂不注入物理模型。result 参数已缓存到 lastAeroResult 供遥测复用（审查 #8）。
     *
     * @param result 气动计算结果（各旋翼推力/转速/功耗 + 汇总），当前仅用于缓存
     * @param dt     时间步长（秒）
     */
    private void applyAeroThrust(RotorAerodynamics.RotorAeroResult result, double dt) {
        // 简化：总推力 → 等效爬升率 → 通过 physics.holdAt 维持高度
        // 真实实现应通过 force → acceleration → velocity 积分
        // 此处保持 physics.tick 的运动学积分，气动仅用于遥测上报
        physics.tick(dt);
    }

    /**
     * FR-06 雷达扫描：调 radar.scan() → RadarTargetMsg(30018) + RadarScanMsg(30017) 上报。
     * 按 scanPeriodMs 周期触发（由 telemetryRates 1Hz 分频块调用时检查周期）。
     */
    private void runRadarScan() {
        long now = System.currentTimeMillis();
        if (now - lastRadarScanMs < radarConfig.scanPeriodMs()) {
            return;
        }
        lastRadarScanMs = now;
        try {
            // 从 TargetSimulator 获取合成目标并转换为 SyntheticTarget
            java.util.List<SyntheticTarget> targets = new java.util.ArrayList<>();
            for (var t : groundTargets.listTargets()) {
                String kindStr = switch (t.kind) {
                    case VEHICLE -> "vehicle";
                    case PEDESTRIAN -> "person";
                    case STATIC -> "building";
                };
                double velN = t.speedMps * Math.cos(t.headingRad);
                double velE = t.speedMps * Math.sin(t.headingRad);
                targets.add(new SyntheticTarget(t.id, t.north, t.east, 0, velN, velE, 0, kindStr));
            }
            java.util.List<RadarTargetReport> reports = radar.scan(radarConfig, targets);
            // 上报每个目标 → RadarTargetMsg(30018)
            for (RadarTargetReport r : reports) {
                send(new RadarTargetMsg(
                        r.targetId(), (float) r.distance(), (float) r.azimDeg(),
                        (float) r.elevDeg(), (float) r.radialVelocity(), (float) r.rcs(),
                        r.trackState().ordinal(), config.sysid,
                        r.timestamp()));
            }
            // 上报扫描状态 → RadarScanMsg(30017)
            send(new RadarScanMsg(
                    radarConfig.mode().ordinal(),
                    (float) radarConfig.azimCenter(), (float) radarConfig.elevCenter(),
                    radarConfig.scanPeriodMs(), reports.size(), config.sysid, now));
        } catch (Exception e) {
            SimLog.warn("radar scan failed: " + e.getMessage());
        }
    }

    /**
     * FR-20 气动遥测上报 5Hz：下传 RotorTelemetryMsg(30019)。
     * <p>
     * M4 代码审查 #8：复用 tickOnce 缓存的 lastAeroResult 而非重新调 rotorAero.compute()，
     * 避免 20Hz tick + 5Hz 遥测重复计算。缓存为空时跳过本次上报。
     */
    private void sendRotorTelemetry() {
        try {
            RotorAerodynamics.RotorAeroResult result = lastAeroResult;
            if (result == null) {
                return;  // 尚未计算或已回退运动学，跳过
            }
            // 上报第一个旋翼的遥测 + 总推力/总功耗
            if (!result.rotors().isEmpty()) {
                RotorAerodynamics.RotorResult r0 = result.rotors().get(0);
                send(new RotorTelemetryMsg(
                        r0.rotorIndex(), (float) r0.rpm(), (float) r0.thrust(),
                        (float) r0.powerConsumption(), (float) result.totalThrust(),
                        (float) result.totalPower(), config.sysid));
            }
        } catch (Exception e) {
            SimLog.warn("rotor telemetry failed: " + e.getMessage());
        }
    }

    /**
     * FR-21 LiDAR 数据上报 1Hz：下传 LidarDataMsg(30020)。
     */
    private void sendLidarData() {
        try {
            LiDARSource.LidarStats stats = lidarSource.pointCloudStats();
            send(new LidarDataMsg(
                    (float) stats.nearestDistance(), stats.pointCount(),
                    (float) stats.density(), (float) stats.avgIntensity(), config.sysid));
        } catch (Exception e) {
            SimLog.warn("lidar data failed: " + e.getMessage());
        }
    }

    /**
     * M3 热成像数据上报 1Hz（FR-21）：合成机下视温度场 → 热像源分析 →
     * ThermalDataMsg(30012)。此前的"壳任务"诊断：消息定义/解码/载荷源三件齐备，
     * 唯独没有任何发送点——这里补上最后一个环节。
     *
     * <p>P2 #19 条件③（2026-10-26）：同帧附带 THERMAL_HOTSPOT(30064) 逐热点像素
     * 坐标，让云端能把每个热源反投影成 lat/lon（只有聚合量的话，
     * "热源在地面哪个位置"在链路层就丢了）。
     */
    private void sendThermalData() {
        try {
            long nowMs = System.currentTimeMillis();
            ThermalSource.ThermalResult r = thermalSource.analyze(synthesizeThermalScene(config.sysid, nowMs));
            send(new ThermalDataMsg(
                    (float) r.mean(), (float) r.min(), (float) r.max(), (float) r.stdDev(),
                    nowMs, r.hotspots().size(), config.sysid));
            sendThermalHotspots(r.hotspots(), nowMs);
        } catch (Exception e) {
            SimLog.warn("thermal data failed: " + e.getMessage());
        }
    }

    /**
     * P2 #19 条件③：热点按峰值温度降序截断。
     *
     * <p>{@link ThermalHotspotMsg#MAX_HOTSPOTS} 装不下时保留哪个：取峰值最热的。
     * 理由：截掉"较冷的"比静默丢弃任意一个都更可解释——云端至少看到的是
     * 最危险的那几个，且 {@code truncated} 标志让缺口显式可见。静态 + 无副作用，
     * 供测试直接钉契约（走 UDP 只能断言"到达"，断言不了"选了谁"）。
     *
     * @param hotspots 检测结果，null/空按空处理
     * @param max      保留个数（≤0 返回空）
     * @return 新列表（不改入参），长度 ≤ min(size, max)，按峰值降序
     */
    static java.util.List<ThermalSource.Hotspot> hottestFirst(
            java.util.List<ThermalSource.Hotspot> hotspots, int max) {
        if (hotspots == null || hotspots.isEmpty() || max <= 0) {
            return java.util.List.of();
        }
        java.util.List<ThermalSource.Hotspot> sorted = new java.util.ArrayList<>(hotspots);
        sorted.sort((a, b) -> Double.compare(b.tempC(), a.tempC()));
        return sorted.subList(0, Math.min(sorted.size(), max));
    }

    /**
     * P2 #19 条件③：逐热点像素坐标下发 THERMAL_HOTSPOT(30064)。
     *
     * <p>ThermalDataMsg(30012) 只带热点<b>数量</b>，像素坐标一个字节都没有——
     * 于是"热源在地面哪个位置"在链路层就丢了，云端 {@code GeolocationSolver}
     * 有像素→lat/lon 反投影能力却拿不到输入。这里把
     * {@code SimulatedThermalSource.detectHotspots} 产出的 (u, v, 峰值温度)
     * 逐条补上，与同帧 30012 共用一个时间戳（云端据此配对两帧）。
     *
     * <p>容量 MAX_HOTSPOTS=3 装不下时按峰值温度降序保留最热的，并置
     * {@code truncated=true}：截断优先丢"较冷的"总比静默丢弃好——静默丢的那几个
     * 会变成云端眼里<b>根本不存在的热源</b>，而 truncated 至少让云端能说出来。
     */
    private void sendThermalHotspots(java.util.List<ThermalSource.Hotspot> hotspots, long timestampMs)
            throws java.io.IOException {
        java.util.List<ThermalSource.Hotspot> src =
                hotspots == null ? List.of() : hotspots;
        java.util.List<ThermalSource.Hotspot> byPeak = hottestFirst(src, ThermalHotspotMsg.MAX_HOTSPOTS);
        int[][] carry = new int[byPeak.size()][];
        for (int i = 0; i < byPeak.size(); i++) {
            ThermalSource.Hotspot h = byPeak.get(i);
            carry[i] = new int[]{h.u(), h.v(), (int) Math.round(h.tempC() * 10)};
        }
        send(new ThermalHotspotMsg(config.sysid, timestampMs,
                src.size() > ThermalHotspotMsg.MAX_HOTSPOTS, carry));
    }

    /**
     * 合成机下视温度场：基线 22℃ + 两个缓变热源（位置由 sysid 派生——不同机看到
     * 不同场景；强度按 60s 周期正弦缓变——读数非平凡但不抖）。分辨率 32×24：
     * 与 AMG8833 8×8 同量级、远小于模拟 640×480，1Hz 分析成本可忽略。
     * static 供测试断言场景确定性（同 sysid 同时刻同场景）。
     */
    static double[][] synthesizeThermalScene(int sysid, long nowMs) {
        final int w = 32;
        final int h = 24;
        double[][] field = new double[h][w];
        double phase = (nowMs % 60_000) / 60_000.0 * 2 * Math.PI;
        double i1 = 30 + 20 * (0.5 + 0.5 * Math.sin(phase));
        double i2 = 26 + 18 * (0.5 + 0.5 * Math.cos(phase + 1.3));
        int x1 = 4 + (sysid * 7) % (w - 8);
        int y1 = 3 + (sysid * 5) % (h - 6);
        int x2 = (x1 + w / 2) % w;
        int y2 = (y1 + h / 3) % h;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                double v = 22.0
                        + i1 * Math.exp(-((x - x1) * (double) (x - x1) + (y - y1) * (double) (y - y1)) / 18.0)
                        + i2 * Math.exp(-((x - x2) * (double) (x - x2) + (y - y2) * (double) (y - y2)) / 12.0);
                field[y][x] = v;
            }
        }
        return field;
    }

    /**
     * FR-22 IMU 数据上报 10Hz：下传 ImuDataMsg(30021)。
     */
    private void sendImuData() {
        try {
            ImuSource.ImuSample s = imuSource.sample();
            send(new ImuDataMsg(
                    (float) s.accelX(), (float) s.accelY(), (float) s.accelZ(),
                    (float) s.gyroX(), (float) s.gyroY(), (float) s.gyroZ(),
                    (float) s.magX(), (float) s.magY(), (float) s.magZ(),
                    (float) s.tempC(), config.sysid));
        } catch (Exception e) {
            SimLog.warn("imu data failed: " + e.getMessage());
        }
    }

    /**
     * MAV_CMD 30086（原 420）：雷达扫描配置命令（FR-03）。
     * param1=mode, param2=azimCenter, param3=azimWidth, param4=elevCenter,
     * param5=beamWidth, param6=range, param7=scanPeriodMs。
     */
    private int handleRadarConfig(CommandLong cmd, int senderSysid) {
        if (radar == null) return MavEnums.MAV_RESULT_UNSUPPORTED;
        if (senderSysid != GCS_SYSID) return MavEnums.MAV_RESULT_DENIED;
        try {
            int modeOrdinal = (int) Math.round(cmd.param1);
            if (modeOrdinal < 0 || modeOrdinal > 2) return MavEnums.MAV_RESULT_DENIED;
            ScanMode mode = ScanMode.values()[modeOrdinal];
            RadarScanConfig cfg = new RadarScanConfig(
                    config.sysid, mode, cmd.param2, cmd.param3, cmd.param4,
                    cmd.param5, cmd.param6, (int) Math.round(cmd.param7), true);
            this.radarConfig = cfg;
            this.radarEnabled = true;
            SimLog.info("radar config via command: mode=" + mode + " range=" + cmd.param6 + "m");
            return MavEnums.MAV_RESULT_ACCEPTED;
        } catch (IllegalArgumentException e) {
            return MavEnums.MAV_RESULT_DENIED;
        }
    }

    /**
     * MAV_CMD 30087（原 421）：旋翼气动配置命令（FR-26）。
     * param1=rotorCount, param2=diameter, param3=pitch, param4=maxRpm, param5=airDensity。
     */
    private int handleRotorConfigCmd(CommandLong cmd, int senderSysid) {
        if (rotorAero == null) return MavEnums.MAV_RESULT_UNSUPPORTED;
        if (senderSysid != GCS_SYSID) return MavEnums.MAV_RESULT_DENIED;
        try {
            RotorConfig cfg = new RotorConfig(
                    config.sysid, (int) Math.round(cmd.param1), cmd.param2, cmd.param3,
                    cmd.param4, cmd.param5);
            this.rotorConfig = cfg;
            SimLog.info("rotor config via command: rotors=" + (int) Math.round(cmd.param1)
                    + " diameter=" + cmd.param2 + "m");
            return MavEnums.MAV_RESULT_ACCEPTED;
        } catch (IllegalArgumentException e) {
            return MavEnums.MAV_RESULT_DENIED;
        }
    }

    private void pushStatus(int severity, String text) {
        try {
            send(new Statustext(severity, text, 0, 0));
            lastStatus = text;
        } catch (IOException e) {
            SimLog.error("statustext send failed", e);
        }
    }

    // ------------------------------------------------------------------
    // M11 决策变化沿消费：DECISION_EVENT 下发 + 执行级门控
    // ------------------------------------------------------------------

    /**
     * 主决策变化沿回调（{@link AutonomyAdvisor} decisionListener，含清除沿）：
     * <ol>
     *   <li>有决策沿 → 下发 {@code DECISION_EVENT(30051)}。本机是该消息的
     *       <b>第一个生产者</b>——cloud-backend 的 WS 转发与 GCS 侧此前
     *       收不到任何实例；</li>
     *   <li>无条件交给 {@link AutonomyExecutor} 门控（开关/状态/failsafe
     *       仲裁在该类，本方法不做判断）。</li>
     * </ol>
     */
    private void onFusedDecision(FusedDecision fused, AutonomyAdvisor.Snapshot snap) {
        if (fused.hasDecision()) {
            emitDecisionEvent(fused);
        }
        autonomyExecutor.onDecision(fused);
    }

    /** 下发 DECISION_EVENT(30051)；发送失败只记日志，不影响变化沿链路。 */
    private void emitDecisionEvent(FusedDecision fused) {
        try {
            send(new DecisionEventMsg(
                    (float) fused.primary.triggerValue,
                    (float) fused.primary.confidence,
                    System.currentTimeMillis(),
                    config.sysid,
                    decisionTypeCodeOf(fused.primary.decisionType),
                    reasonCodeOf(fused.primary.reason)));
        } catch (IOException e) {
            SimLog.warn("decision event send failed: " + e.getMessage());
        }
    }

    /**
     * DecisionEventMsg.decisionType 码：0=RTL, 1=避障(AVOID),
     * 2=自适应航径(ADAPT_PATH), 3=紧急降落(EMERGENCY_LAND), 255=未知。
     */
    static int decisionTypeCodeOf(String decisionType) {
        switch (decisionType) {
            case "RTL":            return 0;
            case "AVOID":          return 1;
            case "ADAPT_PATH":     return 2;
            case "EMERGENCY_LAND": return 3;
            default:               return 255;
        }
    }

    /**
     * DecisionEventMsg.reason 触发原因码（协议未定义枚举，此处固定映射表，
     * 与 ai 策略的 reason 字符串一一对应，255=未知）：
     * 0=low battery, 1=link lost, 2=GPS degraded, 3=strong wind,
     * 4=obstacle ahead, 5=battery optimization。
     */
    static int reasonCodeOf(String reason) {
        if (reason == null) {
            return 255;
        }
        switch (reason) {
            case "low battery":          return 0;
            case "link lost":            return 1;
            case "GPS degraded":         return 2;
            case "strong wind":          return 3;
            case "battery optimization": return 5;
            default: return reason.startsWith("obstacle") ? 4 : 255;
        }
    }

    // ------------------------------------------------------------------
    // M11 执行级：ADAPT_PATH 自适应航线改写（2026-10-04 接线）
    // ------------------------------------------------------------------

    /**
     * 执行 ADAPT_PATH 决策（包内可见：{@code AdaptivePathExecutionTest} 直调，
     * 生产入口是 {@link AutonomyExecutor} 的门控回调）。
     *
     * <p><b>语义</b>：对剩余任务的<b>头部连续 NAV_WAYPOINT 段</b>（前置当前
     * 实际位置）跑 {@link AdaptivePathStrategy#adaptPath}——Dubins 平滑（&gt;5°
     * 尖角以 {@link #ADAPT_TURN_RADIUS_M} 半径圆弧替换）+ 风修正航向 + 能耗最优
     * 速度。结果分两路落地：
     * <ol>
     *   <li><b>路径改写</b>：平滑在尖角处插点（点数必增，Dubins 不改直段坐标），
     *       此时用平滑段 + 原样后缀（仅重编 seq）替换任务尾部并重定位当前段
     *       目标，随后经 ADAPTIVE_PATH(30052) 公告第一个新航点——该消息的
     *       <b>第一个生产者</b>（此前全仓零生产者，属刻意边界）；未插点（无
     *       尖角）则任务原样保留，也不发 30052——没有真实变化就不公告；</li>
     *   <li><b>当前段调速</b>：按能耗最优速度下调全局速度因子（顺风提速在
     *       物理层不可表达：{@code setSpeedFactor} 上限 1.0，只能降不能升）。</li>
     * </ol>
     *
     * <p><b>守卫（任一不满足即静默返回，advisory 链路不受影响）</b>：
     * 非 MISSION 态（ARMED 无任务几何可改）；任务上传会话进行中；剩余<b>头部
     * 连续 NAV_WAYPOINT 段</b> &lt; 2（复合任务尾语义，2026-10-05：非航点指令
     * ——拍照/悬停/RTL/LAND/JUMP——是段终点，位置与参数原样保留，段之后的
     * 航点不再平滑；此前含任何非航点指令的尾整体跳过，一条拍照指令就废掉
     * 全部适配）。
     *
     * <p>风向语义：策略要「风吹来的方向」（气象惯例），而仿真风向量
     * （{@code windVector}/{@code applyWind}）是空气推进方向，二者相差 180°。
     *
     * <p>包内可见 + 异常就地吞掉：执行级失败只损失本次适配，不得影响
     * tickOnce 链路（与 {@code AutonomyExecutor#onDecision} 同口径）。
     */
    void executeAdaptivePath(String reason) {
        try {
            if (state != FlightState.MISSION || missions.isUploading()) {
                return;
            }
            // 复合任务尾：只平滑剩余头部连续 NAV_WAYPOINT 段 [currentSeq, wpEnd)
            int wpEnd = currentSeq;
            while (wpEnd < missions.size()) {
                MissionItemInt it = missions.get(wpEnd);
                if (it == null || it.command != MavEnums.MAV_CMD_NAV_WAYPOINT) {
                    break;
                }
                wpEnd++;
            }
            int wpRun = wpEnd - currentSeq;
            if (wpRun < 2) {
                return;
            }
            // 段内路径 = [当前位置, 段首航点, ..., 段末航点]，坐标 [lat, lon, alt]
            List<double[]> path = new ArrayList<>(wpRun + 1);
            path.add(new double[]{physics.lat(), physics.lon(), physics.alt()});
            for (int i = currentSeq; i < wpEnd; i++) {
                MissionItemInt it = missions.get(i);
                path.add(new double[]{it.lat(), it.lon(), it.z});
            }
            // 合成风与 buildAdvisorySnapshot 同源：场景风 + 环境风向量叠加
            double windN = reusableScenarioWind[0];
            double windE = reusableScenarioWind[1];
            if (envModel != null && envEnabled) {
                windN += reusableEnvWind[0];
                windE += reusableEnvWind[1];
            }
            double windSpeed = Math.hypot(windN, windE);
            double windDirDeg = windSpeed < 1e-9 ? 0.0
                    : (Math.toDegrees(Math.atan2(-windE, -windN)) + 360.0) % 360.0;

            AdaptivePathResult result = adaptivePath.adaptPath(path, windSpeed, windDirDeg,
                    physics.cruiseSpeed(), physics.batteryRemainingPct(), ADAPT_TURN_RADIUS_M);
            List<double[]> smoothed = result.correctedPath;
            if (smoothed.size() < wpRun + 1) {
                return;   // 策略对非法输入返回空表：防御，正常不会走到
            }
            // Dubins 只在尖角处插点：段内点数不变 = 未触发平滑 = 任务无变化
            if (smoothed.size() - 1 != wpRun) {
                // 新段 = 平滑结果去掉首点（首点是当前位置，不是航点）
                MissionItemInt template = missions.get(currentSeq);
                List<MissionItemInt> newTail = new ArrayList<>(
                        smoothed.size() - 1 + (missions.size() - wpEnd));
                for (int i = 1; i < smoothed.size(); i++) {
                    double[] p = smoothed.get(i);
                    newTail.add(new MissionItemInt(config.sysid, COMPONENT_ID, currentSeq + i - 1,
                            template.frame, MavEnums.MAV_CMD_NAV_WAYPOINT, template.current,
                            template.autocontinue, 0f, 0f, 0f, 0f,
                            (int) Math.round(p[0] * 1e7), (int) Math.round(p[1] * 1e7),
                            (float) p[2], template.missionType));
                }
                // 段终点之后的项原样拼接：仅重编 seq，指令/坐标/参数一字不动
                for (int i = wpEnd; i < missions.size(); i++) {
                    MissionItemInt it = missions.get(i);
                    if (it == null) {
                        return;   // 病态任务（上传会话外不应有 null）：宁可放弃本次适配
                    }
                    newTail.add(new MissionItemInt(it.targetSystem, it.targetComponent,
                            currentSeq + newTail.size(), it.frame, it.command, it.current,
                            it.autocontinue, it.param1, it.param2, it.param3, it.param4,
                            it.x, it.y, it.z, it.missionType));
                }
                int oldTailSize = missions.size() - currentSeq;
                missions.replaceTail(currentSeq, newTail);
                beginCurrentLeg();
                double[] first = smoothed.get(1);
                send(new AdaptivePathMsg(
                        (int) Math.round(first[0] * 1e7),
                        (int) Math.round(first[1] * 1e7),
                        (float) windSpeed,
                        currentSeq,
                        (int) Math.round(first[2]),
                        (int) Math.round(windDirDeg * 100.0),
                        config.sysid,
                        adjustmentReasonOf(reason)));
                SimLog.info("AI EXECUTION: path adapted, mission tail " + oldTailSize
                        + " -> " + newTail.size() + " items (seq " + currentSeq + "+)");
                pushStatus(MavEnums.MAV_SEVERITY_NOTICE,
                        "AI execution: path adapted (" + (newTail.size() - oldTailSize)
                                + " smoothing waypoints inserted)");
            }
            // 当前段能耗最优速度：物理层因子上限 1.0，顺风提速不可表达
            if (!result.segmentSpeeds.isEmpty() && result.segmentSpeeds.get(0) > 0.0) {
                physics.setSpeedFactor(Math.min(1.0,
                        result.segmentSpeeds.get(0) / physics.cruiseSpeed()));
            }
        } catch (Exception e) {
            SimLog.warn("adaptive path execution failed: " + e.getMessage());
        }
    }

    /**
     * 任务项快照（包内可见：{@code AdaptivePathExecutionTest} 断言复合尾
     * 保留/seq 连续性用）。生产代码应走 {@link MissionStore} 的正规 API，
     * 不要经此绕过上传会话守卫。
     */
    List<MissionItemInt> missionItemsSnapshot() {
        return java.util.Collections.unmodifiableList(new ArrayList<>(missions.all()));
    }

    /**
     * 决策原因 → AdaptivePathMsg.adjustmentReason 码（{@link AdjustmentReason}
     * 的 ordinal）。当前 ADAPT_PATH 决策源只有
     * {@code AdaptivePathStrategy.evaluate} 的两种 reason；未知原因回退 WIND
     * 而不是发明协议外的码值。
     */
    static int adjustmentReasonOf(String reason) {
        if (reason != null && reason.contains("battery")) {
            return AdjustmentReason.BATTERY.ordinal();
        }
        return AdjustmentReason.WIND.ordinal();
    }

    /**
     * M11 执行级飞控原语：{@link AutonomyExecutor.FlightControl} 的
     * VirtualDrone 实现（非静态内部类，直接触达状态机与物理层）。
     */
    private final class AutonomyFlightControl implements AutonomyExecutor.FlightControl {
        @Override
        public boolean autonomyExecEnabled() {
            return config.autonomyExecEnabled;
        }

        @Override
        public boolean inExecutableState() {
            return state == FlightState.ARMED || state == FlightState.MISSION;
        }

        @Override
        public boolean failsafeActive() {
            return failsafe.linkFailActive() || failsafe.battFailActive()
                    || failsafe.gpsFailActive();
        }

        @Override
        public void engageRtl(String aiReason) {
            if (state == FlightState.MISSION) {
                // 与 failsafe RTL 同口径：任务被打断后 MISSION_CURRENT 保持合理 seq
                missionNotifiedComplete = false;
            }
            SimLog.warn("AI EXECUTION: " + aiReason + " -> RTL");
            pushStatus(MavEnums.MAV_SEVERITY_WARNING,
                    "AI execution: RTL engaged (" + aiReason + ")");
            startRtl();
        }

        @Override
        public void adaptPath(String aiReason) {
            executeAdaptivePath(aiReason);
        }

        @Override
        public void setAvoidSpeedFactor(double factor) {
            physics.setSpeedFactor(factor);
        }
    }

    /**
     * M12 边缘推理宿主：把机载观测/真值喂给 {@link EdgeInferenceRunner}。
     * GPS 走 reportedLat/Lon（含 3m 噪声，与 EKF 的 R_gps 量级一致）；
     * 伪 IMU 用速度差分；LiDAR 位 = 注入式 LiDARSource 在环。
     */
    private final class EdgeHostImpl implements EdgeInferenceRunner.Host {
        @Override
        public int sysid() {
            return config.sysid;
        }

        @Override
        public double gpsLat() {
            return physics.reportedLat(EdgeInferenceRunner.GPS_ACCURACY_M);
        }

        @Override
        public double gpsLon() {
            return physics.reportedLon(EdgeInferenceRunner.GPS_ACCURACY_M);
        }

        @Override
        public double gpsAltM() {
            return physics.alt();
        }

        @Override
        public double velNorthMps() {
            return physics.groundSpeed() * Math.cos(physics.yawRad());
        }

        @Override
        public double velEastMps() {
            return physics.groundSpeed() * Math.sin(physics.yawRad());
        }

        @Override
        public double velUpMps() {
            return physics.vz();
        }

        @Override
        public Double lidarAltM() {
            // 点云 nearestDistance 依赖波束几何（可能打到障碍物），高度通道取真实 AGL；
            // sensorMask 的 LiDAR 位语义是「注入式 LiDAR 硬件在环」。
            return lidarSource != null ? physics.alt() : null;
        }

        @Override
        public CameraModel.Shot captureShot() {
            // 与 handleImageCapture 同一投影链，但不 drainForPhoto（被动观测不耗能）
            return camera.capture(physics.north(), physics.east(), physics.alt(),
                    physics.rollRad(), physics.pitchRad(), physics.yawRad(),
                    groundTargets, config.lat, config.lon);
        }

        @Override
        public void send(MavlinkMessage msg) throws IOException {
            VirtualDrone.this.send(msg);
        }
    }

    private void checkBattery() throws IOException {
        double bootSec = (System.currentTimeMillis() - bootUnixMs) / 1000.0;
        int pct = physics.batteryRemainingPct();
        if (scenario.batteryFault(bootSec)) {
            pct = (int) scenario.batteryFaultPct(bootSec);
        }
        if (pct <= 20 && !batteryWarned) {
            batteryWarned = true;
            SimLog.warn("battery low: " + pct + "%");
            pushStatus(MavEnums.MAV_SEVERITY_WARNING, "Battery low: " + pct + "%");
        }
    }

    /**
     * M11 advisory 态势快照：电量（含场景电量故障覆盖，与 checkBattery/
     * runFailsafe 同口径）、链路静默（与 {@code FailsafeController} 共用
     * {@code FailsafeThresholds.LINK_LOSS_AFTER_MS} 判据）、GPS、位置、
     * 障碍报告（检测器未注入/未启用时视为无障碍）与合成风（场景风+环境风
     * 向量叠加，即本 tick 实际作用在机体上的风）。missionUrgency 无自然
     * 来源，由 {@link AutonomyAdvisor} 固定填 0。
     */
    private AutonomyAdvisor.Snapshot buildAdvisorySnapshot(long nowMs) {
        double bootSec = (nowMs - bootUnixMs) / 1000.0;
        int batteryPct = physics.batteryRemainingPct();
        if (scenario.batteryFault(bootSec)) {
            batteryPct = (int) scenario.batteryFaultPct(bootSec);
        }
        long silence = lastGcsRxMs > 0 ? nowMs - lastGcsRxMs : 0;
        double windN = reusableScenarioWind[0];
        double windE = reusableScenarioWind[1];
        if (envModel != null && envEnabled) {
            windN += reusableEnvWind[0];
            windE += reusableEnvWind[1];
        }
        boolean obstacleSeen = false;
        double obstacleDistM = Double.MAX_VALUE;
        if (obstacleDetector != null && obstacleEnabled) {
            try {
                ObstacleDetector.ObstacleReport report = obstacleDetector.detect();
                if (report.distance() != Double.MAX_VALUE) {
                    obstacleSeen = true;
                    obstacleDistM = report.distance();
                }
            } catch (Exception e) {
                SimLog.warn("advisory obstacle detect failed: " + e.getMessage());
            }
        }
        boolean gpsLost = scenario.gpsLost(bootSec);
        return new AutonomyAdvisor.Snapshot(
                batteryPct,
                silence <= FailsafeThresholds.LINK_LOSS_AFTER_MS,
                !gpsLost,
                physics.alt(),
                Math.hypot(physics.north(), physics.east()),
                obstacleSeen,
                obstacleDistM,
                Math.hypot(windN, windE));
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    /** Horizontal velocity NED north component (m/s). */
    private double vxNorth() {
        return physics.groundSpeed() * Math.cos(physics.yawRad());
    }

    /** Horizontal velocity NED east component (m/s). */
    private double vyEast() {
        return physics.groundSpeed() * Math.sin(physics.yawRad());
    }

    /**
     * Telemetry goes to the last known peer (learned from any inbound packet).
     * 签名启用时使用 {@link MavlinkMessage#toFrame(int, int, int, MavlinkSigner)} 附加签名。
     */
    private void send(MavlinkMessage msg) throws IOException {
        MavlinkFrame frame = signingEnabled
                ? msg.toFrame(config.sysid, COMPONENT_ID,
                        frameSeq.getAndIncrement() & 0xFF, signer)
                : msg.toFrame(config.sysid, COMPONENT_ID,
                        frameSeq.getAndIncrement() & 0xFF);
        SocketAddress peer = transport.getLastPeer();
        if (peer != null) {
            transport.send(frame, peer);
        }
    }

    /** True when a GCS has been seen (used for one-shot home position push). */
    private boolean homeSent;

    /** Called from onFrame when a heartbeat from a GCS arrives for the first time. */
    private void onFirstPeerSeen() {
        if (homeSent) {
            return;
        }
        homeSent = true;
        try {
            maybeSendHome();
        } catch (IOException e) {
            SimLog.error("home position send failed", e);
        }
    }

    public synchronized FlightState state() {
        return state;
    }

    public UdpMavlinkTransport transport() {
        return transport;
    }

    /**
     * 注册本机为目标的 MESH_PAYLOAD 业务载荷监听器；mesh 未开启时忽略。
     */
    public void addMeshPayloadListener(java.util.function.Consumer<MeshPayloadMsg> listener) {
        if (meshRouter != null) {
            meshRouter.addPayloadListener(listener);
        }
    }

    // ------------------------------------------------------------------
    // M6 移动基站载荷（FR-CT-01~06 / FR-TERM-01~07 / FR-HO-01~07）
    // ------------------------------------------------------------------

    /**
     * 处理基站配置指令（FR-CT-05 制式切换）。
     * 仅接受来自 GCS（sysid=255）的配置（FR-NFR-SEC-01）。
     */
    private void handleCellTowerConfig(io.aerofleet.mavlink.messages.CellTowerConfigMsg msg, int senderSysid) {
        if (senderSysid != GCS_SYSID) {
            SimLog.warn("celltower config rejected: unauthorized sender sysid=" + senderSysid);
            return;
        }
        try {
            cellTower.applyConfig(msg);
        } catch (Exception e) {
            SimLog.warn("celltower applyConfig failed: " + e.getMessage());
        }
    }

    /**
     * 处理终端注册请求（FR-TERM-06）。
     */
    private void handleGroundTerminalRegister(io.aerofleet.mavlink.messages.GroundTerminalRegisterMsg msg) {
        try {
            io.aerofleet.sim.celltower.TerminalType type =
                    io.aerofleet.sim.celltower.TerminalType.fromOrdinal(msg.terminalType);
            io.aerofleet.sim.celltower.GroundTerminal terminal =
                    io.aerofleet.sim.celltower.GroundTerminal.fromRegister(
                            msg.terminalId, type, msg.gpsLat, msg.gpsLon, System.currentTimeMillis());
            io.aerofleet.sim.celltower.AccessResult result = cellTower.handleRegister(terminal);
            SimLog.info("celltower register: terminal=" + msg.terminalId
                    + " result=" + result.success + " code=" + result.errorCode);
        } catch (IllegalArgumentException e) {
            SimLog.warn("celltower register rejected: " + e.getMessage());
        }
    }

    /**
     * 处理漫游切换信令（FR-HO-03 目标机侧）。
     */
    private void handleCellHandover(io.aerofleet.mavlink.messages.CellHandoverMsg msg) {
        // 简化处理：目标机收到后尝试注册终端
        SimLog.info("celltower handover received: terminal=" + msg.terminalId
                + " from=" + msg.fromSysid + " to=" + msg.toSysid);
    }

    /**
     * 发送基站状态广播（FR-CAP-05 / FR-MSG-02）。
     */
    private void sendCellTowerStatus() throws IOException {
        if (cellTower == null || cellTower.currentCoverage() == null) {
            return;
        }
        io.aerofleet.sim.celltower.CoverageArea cov = cellTower.currentCoverage();
        int utilPct = (int) Math.round(cellTower.capacityUtilization() * 100);
        io.aerofleet.mavlink.messages.CellTowerStatusMsg status =
                new io.aerofleet.mavlink.messages.CellTowerStatusMsg(
                        config.sysid,
                        cellTower.cellType().ordinalCode(),
                        cov.centerLatE7,
                        cov.centerLonE7,
                        (int) cov.radiusM,
                        cellTower.connectedTerminals(),
                        utilPct);
        send(status);
    }
}
