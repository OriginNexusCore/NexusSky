package io.aerofleet.cloud.drone;

import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import io.aerofleet.cloud.mission.common.DroneCommandService;
import io.aerofleet.cloud.security.TenantVisibilityGuard;
import io.aerofleet.mavlink.enums.MavEnums;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 无人机远程锁定/解锁服务。
 * <p>
 * 锁定必须先通过 {@link DroneCommandService} 向目标发送真实 MAVLink 动作
 * （DISARM → ARM_DISARM 解锁武装；FORCE_LAND → NAV_LAND；RETURN_TO_LAUNCH → NAV_RETURN_TO_LAUNCH），
 * 收到 ACCEPTED ACK 后才记录本地锁定状态；失败/超时/离线不会假报锁定。
 * 锁定后 {@link DroneCommandService} 的通用出站守卫会拒绝该机后续指令，解锁后恢复。
 * <p>
 * 状态以 {@link LockState} 记录，保存在内存 {@link ConcurrentHashMap} 中，
 * 键为 MAVLink systemId。所有操作均校验无人机是否已在
 * {@link DeviceRegistry} 注册。
 * <p>
 * 线程安全：使用 {@link ConcurrentHashMap} + compute 原子操作。
 */
@Service
public class DroneLockService {

    private static final Logger log = LoggerFactory.getLogger(DroneLockService.class);

    private final Map<Integer, LockState> lockStates = new ConcurrentHashMap<>();
    private final DeviceRegistry registry;
    private final DroneCommandService commands;

    public DroneLockService(DeviceRegistry registry, DroneCommandService commands) {
        this.registry = registry;
        this.commands = commands;
    }

    /**
     * 锁定无人机。
     * <p>
     * 幂等：若无人机已锁定，返回当前锁定状态而不覆盖（保留首次锁定信息）。
     *
     * @param sysid    无人机 systemId
     * @param reason   锁定原因
     * @param lockedBy 操作人/系统标识
     * @param action   锁定动作（DISARM/FORCE_LAND/RETURN_TO_LAUNCH）
     * @return 更新后的锁定状态
     * @throws IllegalStateException 无人机未注册
     */
    public synchronized LockState lock(int sysid, String reason, String lockedBy,
                                        LockState.Action action) {
        requireRegistered(sysid);
        LockState existing = lockStates.get(sysid);
        if (existing != null && existing.isLocked()) {
            log.warn("Drone already locked (idempotent return): sysid={} lockedBy={} reason={}",
                    sysid, existing.getLockedBy(), existing.getLockReason());
            return existing;
        }
        DroneSnapshot snapshot = registry.get(sysid);
        if (snapshot == null || !snapshot.online) {
            throw new IllegalStateException("drone " + sysid + " is offline");
        }
        try {
            int result = switch (action) {
                case DISARM -> commands.disarm(sysid);
                case FORCE_LAND -> commands.land(sysid);
                case RETURN_TO_LAUNCH -> commands.rtl(sysid);
            };
            if (result != MavEnums.MAV_RESULT_ACCEPTED) {
                throw new IllegalStateException("lock action " + action
                        + " rejected (MAV_RESULT=" + result + ")");
            }
        } catch (DroneCommandService.CommandException e) {
            throw new IllegalStateException("lock action " + action + " failed: "
                    + e.getMessage(), e);
        }
        LockState newState = LockState.locked(sysid, reason, lockedBy, action);
        lockStates.put(sysid, newState);
        log.info("Drone locked after MAVLink ACK: sysid={} reason={} by={} action={}",
                sysid, reason, lockedBy, action);
        return newState;
    }

    /**
     * 解锁无人机。
     *
     * @param sysid      无人机 systemId
     * @param unlockedBy 操作人/系统标识
     * @return 更新后的锁定状态
     * @throws IllegalStateException 无人机未注册或未锁定
     */
    public LockState unlock(int sysid, String unlockedBy) {
        requireRegistered(sysid);
        LockState current = lockStates.get(sysid);
        if (current == null || !current.isLocked()) {
            throw new IllegalStateException("drone " + sysid + " is not locked");
        }
        LockState unlocked = new LockState(sysid, false, current.getLockTimeMs(),
                System.currentTimeMillis(), current.getLockReason(),
                current.getLockedBy(), current.getAction());
        lockStates.put(sysid, unlocked);
        log.info("Drone unlocked: sysid={} by={} (was locked by {} at {})",
                sysid, unlockedBy, current.getLockedBy(), current.getLockTimeMs());
        return unlocked;
    }

    /**
     * 获取锁定状态；未记录时返回 {@link LockState#unlocked(int)}。
     */
    public LockState getLockState(int sysid) {
        LockState state = lockStates.get(sysid);
        return state != null ? state : LockState.unlocked(sysid);
    }

    /** 是否已锁定。 */
    public boolean isLocked(int sysid) {
        LockState state = lockStates.get(sysid);
        return state != null && state.isLocked();
    }

    /**
     * 获取调用者可见无人机的锁定状态（口径-6，2026-12-27 二轮 H7：租户域下只见自己可见设备；
     * 全局域不变——调度等内部逻辑跑在没有租户上下文的线程上，仍然看全量）。
     */
    private List<LockState> visibleLockStates() {
        List<LockState> list = new ArrayList<>();
        for (LockState state : lockStates.values()) {
            if (TenantVisibilityGuard.isVisible(registry, state.getSysid())) {
                list.add(state);
            }
        }
        list.sort((a, b) -> Integer.compare(a.getSysid(), b.getSysid()));
        return list;
    }

    /** 获取调用者可见的已锁定无人机（按 sysid 升序；可见性见 {@link #visibleLockStates()}）。 */
    public List<LockState> getLockedDrones() {
        List<LockState> list = new ArrayList<>();
        for (LockState state : visibleLockStates()) {
            if (state.isLocked()) {
                list.add(state);
            }
        }
        return list;
    }

    /** 获取调用者可见无人机的锁定状态（按 sysid 升序；可见性见 {@link #visibleLockStates()}）。 */
    public List<LockState> getAllLockStates() {
        return visibleLockStates();
    }

    /**
     * 清除锁定状态记录（管理端点）。
     * <p>
     * 与 {@link #unlock} 不同：直接删除记录，不生成解锁事件。
     */
    public void clearLockState(int sysid) {
        LockState removed = lockStates.remove(sysid);
        if (removed != null) {
            log.info("Drone lock state cleared: sysid={} wasLocked={}", sysid, removed.isLocked());
        }
    }

    private void requireRegistered(int sysid) {
        if (registry.get(sysid) == null) {
            throw new IllegalStateException("drone " + sysid + " is not registered");
        }
    }
}
