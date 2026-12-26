package io.aerofleet.cloud.api.service;

import io.aerofleet.mavlink.messages.MeshNeighborTableMsg;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Mesh 端口云端实现（PR：M9 四端口接线）单测：
 * <ul>
 *   <li>部署台账 + 几何连通（单跳半径 2000 m）；</li>
 *   <li>移除节点后连通性消失；</li>
 *   <li>遥测邻居表边（机载实测）参与连通图。</li>
 * </ul>
 */
@DisplayName("CloudMeshIntegration 四端口 Mesh 实现")
class CloudMeshIntegrationTest {

    private CloudMeshIntegration adapter() {
        return new CloudMeshIntegration(new MeshTopologyService(), 2000.0);
    }

    @Test
    @DisplayName("两节点距离 ≤ 单跳半径 → 连通 hop=1；超距 → 不可达")
    void deployedNodesConnectByGeometry() {
        CloudMeshIntegration mesh = adapter();
        // 纬度差 0.009° ≈ 1002 m ≤ 2000 m
        mesh.addNode(101, 45.0, -73.0);
        mesh.addNode(102, 45.009, -73.0);
        assertThat(mesh.isReachable(101, 102)).isTrue();
        assertThat(mesh.getHopCount(101, 102)).isEqualTo(1);
        assertThat(mesh.getHopCount(101, 101)).isZero();
        assertThat(mesh.deployedCount()).isEqualTo(2);

        // 103 距 101 ≈ 5.5 km、距 102 ≈ 4.6 km → 不可达
        mesh.addNode(103, 45.05, -73.0);
        assertThat(mesh.isReachable(101, 103)).isFalse();
        assertThat(mesh.getHopCount(101, 103)).isEqualTo(-1);
    }

    @Test
    @DisplayName("removeNode 后几何连通消失")
    void removeNodeBreaksLink() {
        CloudMeshIntegration mesh = adapter();
        mesh.addNode(101, 45.0, -73.0);
        mesh.addNode(102, 45.009, -73.0);
        mesh.removeNode(102);
        assertThat(mesh.isReachable(101, 102)).isFalse();
        assertThat(mesh.deployedCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("遥测邻居表边参与连通图（非部署路径）")
    void telemetryNeighborEdgesJoinGraph() {
        MeshTopologyService topology = new MeshTopologyService();
        CloudMeshIntegration mesh = new CloudMeshIntegration(topology, 2000.0);
        // 未部署节点：靠机载邻居表上报建立边
        topology.onNeighborTable(201, new MeshNeighborTableMsg(201, System.currentTimeMillis(),
                List.of(new MeshNeighborTableMsg.NeighborInfo(202, -60, 1))));
        assertThat(mesh.isReachable(201, 202)).isTrue();
        assertThat(mesh.getHopCount(201, 202)).isEqualTo(1);
    }
}
