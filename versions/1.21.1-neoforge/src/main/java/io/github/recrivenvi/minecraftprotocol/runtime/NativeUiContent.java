package io.github.recrivenvi.minecraftprotocol.runtime;

import com.google.gson.JsonElement;
import com.google.gson.JsonPrimitive;
import io.github.recrivenvi.minecraftprotocol.mixin.*;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Optional;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.*;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.advancements.AdvancementsScreen;
import net.minecraft.client.gui.screens.inventory.BookEditScreen;
import net.minecraft.client.gui.screens.inventory.BookViewScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.Style;

/** Native content whose vanilla presentation is drawn directly instead of via Screen.children. */
final class NativeUiContent {
    @FunctionalInterface
    interface Sink {
        void add(String parent, String key, String type, Component title, JsonElement value);
    }

    private final Minecraft client;
    private final Sink sink;

    NativeUiContent(Minecraft client, Sink sink) {
        this.client = client;
        this.sink = sink;
    }

    void hud(String root) {
        var gui = (HudUiAccessor) client.gui;
        String hud = root;
        addText(hud, "title", gui.mineCraftProtocol$title());
        addText(hud, "subtitle", gui.mineCraftProtocol$subtitle());
        addText(hud, "actionbar", gui.mineCraftProtocol$actionbar());
        var player = client.player;
        if (player == null) return;
        hudText(root);
        sink.add(
                hud,
                "health",
                player.getClass().getName(),
                null,
                new JsonPrimitive(player.getHealth()));
        sink.add(
                hud,
                "armor",
                player.getClass().getName(),
                null,
                new JsonPrimitive(player.getArmorValue()));
        sink.add(
                hud,
                "food",
                player.getFoodData().getClass().getName(),
                null,
                new JsonPrimitive(player.getFoodData().getFoodLevel()));
        sink.add(
                hud,
                "experienceLevel",
                player.getClass().getName(),
                null,
                new JsonPrimitive(player.experienceLevel));
        sink.add(
                hud,
                "experienceProgress",
                player.getClass().getName(),
                null,
                new JsonPrimitive(player.experienceProgress));
    }

    private void hudText(String root) {
        var bosses =
                ((BossOverlayUiAccessor) client.gui.getBossOverlay()).mineCraftProtocol$events();
        bosses.forEach(
                (uuid, bar) ->
                        sink.add(
                                root,
                                "boss/" + uuid,
                                bar.getClass().getName(),
                                bar.getName(),
                                new JsonPrimitive(bar.getProgress())));
        var messages =
                ((CommandFeedbackChatAccessor) client.gui.getChat()).mineCraftProtocol$messages();
        for (int i = 0; i < messages.size(); i++)
            addText(root, "chat/" + i, messages.get(i).content());
    }

    private void addText(String parent, String key, Component text) {
        if (text != null) sink.add(parent, key, text.getClass().getName(), text, null);
    }

    void screen(Screen screen, String root) {
        if (screen instanceof BookViewScreen) {
            var book = ((BookViewUiAccessor) screen).mineCraftProtocol$book();
            for (int i = 0; i < book.getPageCount(); i++)
                addText(root, "page/" + i, asComponent(book.getPage(i)));
        } else if (screen instanceof BookEditScreen) {
            var book = (BookUiAccessor) screen;
            addText(root, "title", Component.literal(book.mineCraftProtocol$title()));
            var pages = book.mineCraftProtocol$pages();
            for (int i = 0; i < pages.size(); i++)
                addText(root, "page/" + i, Component.literal(pages.get(i)));
        } else if (screen instanceof AdvancementsScreen) {
            var tabs = ((AdvancementsUiAccessor) screen).mineCraftProtocol$tabs();
            tabs.forEach(
                    (id, tab) -> {
                        String key = "advancement-tab/" + id.id();
                        sink.add(
                                root,
                                key,
                                tab.getClass().getName(),
                                tab.getTitle(),
                                new JsonPrimitive(id.id().toString()));
                        ((AdvancementTabUiAccessor) tab)
                                .mineCraftProtocol$widgets()
                                .forEach(
                                        (holder, widget) -> {
                                            var display =
                                                    ((AdvancementWidgetUiAccessor) widget)
                                                            .mineCraftProtocol$display();
                                            String child = "advancement/" + holder.id();
                                            sink.add(
                                                    root + "/" + key,
                                                    child,
                                                    widget.getClass().getName(),
                                                    display.getTitle(),
                                                    new JsonPrimitive(holder.id().toString()));
                                            addText(
                                                    root + "/" + key + "/" + child,
                                                    "description",
                                                    display.getDescription());
                                        });
                    });
        }
        if (screen instanceof net.minecraft.client.gui.screens.ChatScreen) hudText(root);
        toasts(root);
    }

    void toasts(String root) {
        var manager = (ToastManagerUiAccessor) client.getToasts();
        var seen = Collections.newSetFromMap(new IdentityHashMap<Toast, Boolean>());
        for (Object instance : manager.mineCraftProtocol$visible()) {
            if (instance != null)
                addToast(
                        root, ((ToastInstanceUiAccessor) instance).mineCraftProtocol$toast(), seen);
        }
        for (Toast toast : manager.mineCraftProtocol$queued()) addToast(root, toast, seen);
    }

    private void addToast(String root, Toast toast, java.util.Set<Toast> seen) {
        if (!seen.add(toast)) return;
        Component title = null;
        Component message = null;
        if (toast instanceof SystemToast) {
            var system = (SystemToastUiAccessor) toast;
            title = system.mineCraftProtocol$title();
            var lines = Component.empty();
            for (var line : system.mineCraftProtocol$message()) {
                if (!lines.getSiblings().isEmpty()) lines.append("\n");
                line.accept(
                        (index, style, codepoint) -> {
                            lines.append(
                                    Component.literal(Character.toString(codepoint))
                                            .withStyle(style));
                            return true;
                        });
            }
            message = lines;
        } else if (toast instanceof TutorialToast) {
            var tutorial = (TutorialToastUiAccessor) toast;
            title = tutorial.mineCraftProtocol$title();
            message = tutorial.mineCraftProtocol$message();
        } else if (toast instanceof AdvancementToast) {
            var holder = ((AdvancementToastUiAccessor) toast).mineCraftProtocol$advancement();
            var display = holder.value().display().orElse(null);
            if (display != null) {
                title = display.getType().getDisplayName();
                message = display.getTitle();
            }
        } else if (toast instanceof RecipeToast) {
            title = Component.translatable("recipe.toast.title");
            message = Component.translatable("recipe.toast.description");
        }
        String key = "toast/" + Integer.toHexString(System.identityHashCode(toast));
        sink.add(root, key, toast.getClass().getName(), title, null);
        addText(root + "/" + key, "message", message);
    }

    private static Component asComponent(FormattedText text) {
        if (text instanceof Component component) return component;
        var result = Component.empty();
        text.visit(
                (style, value) -> {
                    result.append(Component.literal(value).withStyle(style));
                    return Optional.empty();
                },
                Style.EMPTY);
        return result;
    }
}
