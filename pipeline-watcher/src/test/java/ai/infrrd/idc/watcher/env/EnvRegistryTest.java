package ai.infrrd.idc.watcher.env;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.mongodb.ServerAddress;
import com.mongodb.connection.ClusterConnectionMode;
import com.mongodb.connection.ClusterDescription;
import com.mongodb.connection.ClusterType;
import com.mongodb.connection.ServerConnectionState;
import com.mongodb.connection.ServerDescription;
import com.mongodb.connection.ServerType;

class EnvRegistryTest {

    private static ServerDescription server(int port, ServerType type) {
        return ServerDescription.builder().address(new ServerAddress("h", port)).state(ServerConnectionState.CONNECTED).type(type).build();
    }

    @Test
    void neverSelectsThePrimaryEvenOnADirectConnection() {
        // directConnection=true makes the driver ignore the read preference (checked against a local replica set
        // 2026-11-03: a "secondary" read ran on the primary), so this filter is what keeps us off the primary.
        var direct = new ClusterDescription(ClusterConnectionMode.SINGLE, ClusterType.REPLICA_SET,
                List.of(server(1, ServerType.REPLICA_SET_PRIMARY)));
        assertEquals(List.of(), EnvRegistry.SECONDARY_ONLY.select(direct));
        var set = new ClusterDescription(ClusterConnectionMode.MULTIPLE, ClusterType.REPLICA_SET,
                List.of(server(1, ServerType.REPLICA_SET_PRIMARY), server(2, ServerType.REPLICA_SET_SECONDARY),
                        server(3, ServerType.REPLICA_SET_ARBITER)));
        assertEquals(List.of(new ServerAddress("h", 2)),
                EnvRegistry.SECONDARY_ONLY.select(set).stream().map(ServerDescription::getAddress).toList());
    }
}
