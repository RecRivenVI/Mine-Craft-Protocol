package io.github.recrivenvi.minecraftprotocol.runtime;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import io.github.recrivenvi.minecraftprotocol.core.NativeExtensionProjection;
import io.github.recrivenvi.minecraftprotocol.core.NativeSurface;
import io.github.recrivenvi.minecraftprotocol.mixin.SelectionListAccessor;
import io.github.recrivenvi.minecraftprotocol.nativeprotocol.*;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import net.minecraft.client.InputType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.ComponentPath;
import net.minecraft.client.gui.components.AbstractSelectionList;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.narration.NarrationSupplier;
import net.minecraft.client.gui.narration.NarrationThunk;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.item.ItemStack;

/** Captures individual native listeners without invoking the screen's narration lifecycle. */
final class NativeMinecraftUi {
    private final Minecraft client;
    private final HolderLookup.Provider registries;
    private final List<NativeObject> objects = new ArrayList<>();
    private final Map<String, ComponentPath> focusPaths = new LinkedHashMap<>();
    private final Set<GuiEventListener> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    private final List<String> overlay;
    private final ToLongFunction<Object> identify;
    private final Supplier<JsonObject> extensions;
    private final Map<Long, String> nativeHandles = new LinkedHashMap<>();

    NativeMinecraftUi(
            Minecraft client, ToLongFunction<Object> identify, Supplier<JsonObject> extensions) {
        this.client = client;
        this.identify = identify;
        this.extensions = extensions;
        registries =
                client.getConnection() == null
                        ? RegistryAccess.EMPTY
                        : client.getConnection().registryAccess();
        overlay =
                client.getOverlay() == null
                        ? List.of()
                        : List.of(client.getOverlay().getClass().getName());
    }

    NativeSurface.Snapshot snapshot() {
        Screen screen = client.screen;
        if (screen == null) {
            String lifetime = "hud-" + Integer.toHexString(System.identityHashCode(client.level));
            describe(null, lifetime, client.gui.getClass().getName(), null, null);
            var content = new NativeUiContent(client, this::describe);
            content.hud(lifetime);
            content.toasts(lifetime);
            appendExtensions(lifetime);
            return new NativeSurface.Snapshot("screen", lifetime, List.copyOf(objects));
        }
        String menu = null;
        if (screen instanceof AbstractContainerScreen<?> container) {
            try {
                menu = BuiltInRegistries.MENU.getKey(container.getMenu().getType()).toString();
            } catch (UnsupportedOperationException noMenuType) {
                // The inventory menu has no registry-backed MenuType.
            }
        }
        String screenId = Integer.toHexString(System.identityHashCode(screen));
        ScreenRectangle viewport = new ScreenRectangle(0, 0, screen.width, screen.height);
        var name =
                new NativeName(
                        NativeMinecraftWorld.component(registries, screen.getTitle()),
                        screen.getTitle().getString(),
                        screen.getClass().getName(),
                        null,
                        List.of("kind"));
        objects.add(
                new NativeObject(
                        new NativeIdentity(
                                menu == null ? null : "minecraft:menu",
                                menu,
                                null,
                                null,
                                null,
                                screenId),
                        name,
                        null,
                        bounds(viewport),
                        true,
                        false,
                        overlay,
                        screen.isFocused(),
                        List.of(),
                        null,
                        null,
                        null));
        visit(screen, screenId, viewport, List.of());
        new NativeUiContent(client, this::describe).screen(screen, screenId);
        appendExtensions(screenId);
        return new NativeSurface.Snapshot("screen", screenId, List.copyOf(objects));
    }

    private void appendExtensions(String root) {
        var snapshot = extensions.get();
        if (snapshot != null)
            objects.addAll(NativeExtensionProjection.entries(snapshot, root, nativeHandles));
    }

    private void describe(
            String parent, String key, String type, Component title, JsonElement value) {
        var name =
                new NativeName(
                        title == null ? null : NativeMinecraftWorld.component(registries, title),
                        title == null ? null : title.getString(),
                        type,
                        null,
                        title == null ? List.of("display", "kind") : List.of("kind"));
        objects.add(
                new NativeObject(
                        new NativeIdentity(
                                null,
                                null,
                                null,
                                null,
                                null,
                                parent == null ? key : parent + "/" + key),
                        name,
                        parent,
                        null,
                        null,
                        null,
                        overlay,
                        null,
                        List.of(),
                        value,
                        null,
                        null));
    }

    NativeFocusReceipt focus(
            NativeFocusRequest request, Consumer<NativeSurface.Snapshot> check, String version) {
        NativeSurface.Snapshot snapshot = snapshot();
        check.accept(snapshot);
        if (!overlay.isEmpty())
            throw NativeSurface.unsupported("Focus is occluded by " + overlay.get(0));
        ComponentPath path = focusPaths.get(request.handle());
        if (path == null)
            throw NativeSurface.expired("The selected focus path is no longer present");
        ComponentPath previous = client.screen.getCurrentFocusPath();
        if (previous != null) previous.applyFocus(false);
        client.setLastInputType(InputType.KEYBOARD_TAB);
        path.applyFocus(true);
        return new NativeFocusReceipt(request.handle(), true, version);
    }

    private void visit(
            ContainerEventHandler parent,
            String parentHandle,
            ScreenRectangle clip,
            List<ContainerEventHandler> ancestors) {
        List<ContainerEventHandler> path = new ArrayList<>(ancestors);
        path.add(parent);
        var children = parent.children();
        for (int index = 0; index < children.size(); index++) {
            GuiEventListener child = children.get(index);
            if (!seen.add(child)) continue;
            String handle =
                    parentHandle
                            + "/"
                            + index
                            + "-"
                            + Integer.toHexString(System.identityHashCode(child));
            ScreenRectangle rectangle = child.getRectangle();
            nativeHandles.put(identify.applyAsLong(child), handle);
            if (parent instanceof AbstractSelectionList<?> list) {
                SelectionListAccessor geometry = (SelectionListAccessor) list;
                int top = geometry.mineCraftProtocol$rowTop(index);
                rectangle =
                        new ScreenRectangle(
                                list.getRowLeft(),
                                top,
                                list.getRowWidth(),
                                Math.max(0, geometry.mineCraftProtocol$rowBottom(index) - top));
            }
            var narration = new Narration();
            if (child instanceof NarrationSupplier supplier) supplier.updateNarration(narration);
            Component title = narration.title();
            Component visibleText =
                    child instanceof AbstractWidget widget
                                    && !widget.getMessage().getString().isEmpty()
                            ? widget.getMessage()
                            : child instanceof ObjectSelectionList.Entry<?> row
                                    ? row.getNarration()
                                    : title;
            String kind =
                    title != null && title.getContents() instanceof TranslatableContents translated
                            ? translated.getKey()
                            : null;
            List<String> missing = new ArrayList<>();
            if (visibleText == null) missing.add("display");
            if (kind == null) missing.add("kind");
            NativeName name =
                    new NativeName(
                            visibleText == null
                                    ? null
                                    : NativeMinecraftWorld.component(registries, visibleText),
                            visibleText == null ? null : visibleText.getString(),
                            child instanceof NativeSlotControl slot
                                    ? slot.nativeClass()
                                    : child instanceof NativeAdvancementControl advancement
                                            ? advancement.advancementWidget().getClass().getName()
                                            : child.getClass().getName(),
                            kind,
                            List.copyOf(missing));
            ScreenRectangle intersection = clip == null ? null : rectangle.intersection(clip);
            boolean knownBounds = rectangle.width() > 0 && rectangle.height() > 0;
            Boolean onScreen =
                    knownBounds
                            ? intersection != null
                                    && intersection.width() > 0
                                    && intersection.height() > 0
                            : null;
            Boolean clipped = knownBounds ? !rectangle.equals(intersection) : null;
            boolean actionable =
                    child instanceof NativeSlotControl slot
                            ? slot.available()
                            : !(child instanceof AbstractWidget widget)
                                    || widget.active && widget.visible;
            var actions = new ArrayList<String>();
            if (actionable
                    && (child instanceof NarratableEntry
                            || parent instanceof AbstractSelectionList<?>)) {
                focusPaths.put(handle, ComponentPath.path(child, reversePath(path)));
                actions.add("focus");
            }
            var content =
                    child instanceof NativeSlotControl slot
                            ? NbtOps.INSTANCE.convertTo(
                                    JsonOps.INSTANCE, slot.stack().save(new CompoundTag()))
                            : null;
            ItemStack stack = child instanceof NativeSlotControl slot ? slot.stack() : null;
            objects.add(
                    new NativeObject(
                            new NativeIdentity(null, null, null, null, null, handle),
                            name,
                            parentHandle,
                            knownBounds ? bounds(rectangle) : null,
                            onScreen,
                            clipped,
                            overlay,
                            child.isFocused(),
                            List.copyOf(actions),
                            content,
                            stack == null ? null : stack.getCount(),
                            stack == null ? null : stack.getDamageValue()));
            if (child instanceof ContainerEventHandler container)
                visit(
                        container,
                        handle,
                        child instanceof AbstractSelectionList<?> ? intersection : clip,
                        path);
        }
    }

    private static ContainerEventHandler[] reversePath(List<ContainerEventHandler> path) {
        var reversed = new ArrayList<>(path);
        Collections.reverse(reversed);
        return reversed.toArray(ContainerEventHandler[]::new);
    }

    private static NativeBounds bounds(ScreenRectangle rectangle) {
        return new NativeBounds(
                rectangle.left(), rectangle.top(), rectangle.width(), rectangle.height());
    }

    private static final class Narration implements NarrationElementOutput {
        private final Map<NarratedElementType, List<Component>> values;

        Narration() {
            values = new EnumMap<>(NarratedElementType.class);
        }

        private Narration(Map<NarratedElementType, List<Component>> values) {
            this.values = values;
        }

        @Override
        public void add(NarratedElementType type, Component component) {
            values.computeIfAbsent(type, key -> new ArrayList<>()).add(component);
        }

        @Override
        public void add(NarratedElementType type, Component... components) {
            for (var component : components) add(type, component);
        }

        @Override
        public void add(NarratedElementType type, String text) {
            add(type, Component.literal(text));
        }

        @Override
        public void add(NarratedElementType type, NarrationThunk<?> thunk) {
            thunk.getText(text -> add(type, text));
        }

        @Override
        public NarrationElementOutput nest() {
            return new Narration(values);
        }

        Component title() {
            List<Component> titles = values.get(NarratedElementType.TITLE);
            return titles == null || titles.isEmpty() ? null : titles.get(0);
        }
    }
}
