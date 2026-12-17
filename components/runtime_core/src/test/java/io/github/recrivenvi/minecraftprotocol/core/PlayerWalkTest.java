package io.github.recrivenvi.minecraftprotocol.core;

import static org.junit.jupiter.api.Assertions.*;

import io.github.recrivenvi.minecraftprotocol.nativeprotocol.NativePosition;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PlayerWalkTest {
    @Test
    void walksAroundMissingCellsAndReturnsOnlyObservedCardinalSteps() {
        var start = at(0, 0);
        var first = at(0, 1);
        var second = at(1, 1);
        var third = at(2, 1);
        var end = at(2, 0);
        var terrain =
                new PlayerWalk.Terrain(start, Set.of(start, first, second, third, end), "world");
        assertEquals(List.of(first, second, third, end), PlayerWalk.route(terrain, end));
        assertEquals(List.of(), PlayerWalk.route(terrain, start));
    }

    @Test
    void refusesUnavailableAndDisconnectedDestinations() {
        var start = at(0, 0);
        var end = at(2, 0);
        var disconnected = new PlayerWalk.Terrain(start, Set.of(start, end), "world");
        assertThrows(NativeSurface.Failure.class, () -> PlayerWalk.route(disconnected, end));
        assertThrows(NativeSurface.Failure.class, () -> PlayerWalk.route(disconnected, at(4, 0)));
    }

    @Test
    void acceptsOneBlockHeightChangesAndApproachesNonStandableEntities() {
        var start = at(0, 0);
        var step = new NativePosition(1, 65, 0);
        var target = new NativePosition(2, 65, 0);
        var terrain = new PlayerWalk.Terrain(start, Set.of(start, step), "world");
        assertEquals(List.of(step), PlayerWalk.route(terrain, target, 1));
        assertThrows(NativeSurface.Failure.class, () -> PlayerWalk.route(terrain, target));
        assertThrows(
                NativeSurface.Failure.class,
                () ->
                        PlayerWalk.route(
                                new PlayerWalk.Terrain(
                                        start,
                                        Set.of(start, new NativePosition(1, 66, 0)),
                                        "world"),
                                new NativePosition(1, 66, 0)));
    }

    private static NativePosition at(int x, int z) {
        return new NativePosition(x, 64, z);
    }
}
