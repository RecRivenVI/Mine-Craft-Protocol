package io.github.recrivenvi.minecraftprotocol.core;

import io.github.recrivenvi.minecraftprotocol.nativeprotocol.NativePosition;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Set;

/** Finds a shortest cardinal route through an already loaded native terrain sample. */
public final class PlayerWalk {
    public static final int RADIUS = 12;
    public static final int HEIGHT = 3;
    private static final int[][] DIRECTIONS = {{0, 1}, {1, 0}, {0, -1}, {-1, 0}};

    private PlayerWalk() {}

    public record Pose(
            double x,
            double y,
            double z,
            double yaw,
            double sensitivity,
            int forwardKey,
            int jumpKey,
            boolean grounded,
            boolean nextSafe,
            String context) {}

    public record Terrain(NativePosition start, Set<NativePosition> walkable, String context) {}

    public record FoodUse(
            String context,
            String item,
            int count,
            int foodLevel,
            boolean ready,
            boolean using,
            boolean mouseButton,
            int binding) {}

    public record Pickup(String context, String item, int inventoryCount, int remainingCount) {}

    static List<NativePosition> route(Terrain terrain, NativePosition destination) {
        return route(terrain, destination, 0);
    }

    static List<NativePosition> route(Terrain terrain, NativePosition destination, int distance) {
        NativePosition start = terrain.start();
        if (distance == 0 && !terrain.walkable().contains(destination))
            throw NativeSurface.unsupported(
                    "Destination has no walkable floor in the loaded sample");
        var previous = new HashMap<NativePosition, NativePosition>();
        previous.put(start, start);
        var search = new ArrayDeque<NativePosition>();
        search.add(start);
        while (!search.isEmpty()) {
            NativePosition current = search.removeFirst();
            if (within(current, destination, distance)) {
                var path = new ArrayList<NativePosition>();
                while (!current.equals(start)) {
                    path.add(current);
                    current = previous.get(current);
                }
                Collections.reverse(path);
                return List.copyOf(path);
            }
            for (int[] offset : DIRECTIONS) {
                for (int height = -1; height <= 1; height++) {
                    var next =
                            new NativePosition(
                                    current.x() + offset[0],
                                    current.y() + height,
                                    current.z() + offset[1]);
                    if (terrain.walkable().contains(next)
                            && previous.putIfAbsent(next, current) == null) search.addLast(next);
                }
            }
        }
        throw NativeSurface.unsupported("No connected walkable route in the loaded sample");
    }

    static boolean within(NativePosition current, NativePosition target, int distance) {
        return Math.abs((long) current.x() - target.x())
                        + Math.abs((long) current.y() - target.y())
                        + Math.abs((long) current.z() - target.z())
                <= distance;
    }
}
