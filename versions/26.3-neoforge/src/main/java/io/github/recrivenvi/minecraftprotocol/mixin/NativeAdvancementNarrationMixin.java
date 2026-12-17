package io.github.recrivenvi.minecraftprotocol.mixin;

import io.github.recrivenvi.minecraftprotocol.runtime.NativeAdvancementControl;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.advancements.AdvancementsScreen;
import net.minecraft.client.multiplayer.ClientAdvancements;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(AdvancementsScreen.class)
abstract class NativeAdvancementNarrationMixin extends Screen {
    @Shadow @Final private ClientAdvancements advancements;

    @Unique
    private final List<NativeAdvancementControl> mineCraftProtocol$controls = new ArrayList<>();

    @Unique private boolean mineCraftProtocol$dirty;

    protected NativeAdvancementNarrationMixin(Component title) {
        super(title);
    }

    @Inject(method = "init", at = @At("RETURN"))
    private void mineCraftProtocol$populate(CallbackInfo callback) {
        mineCraftProtocol$dirty = true;
        mineCraftProtocol$refresh();
    }

    @Inject(
            method = {"onAdvancementsCleared", "onAdvancementsUpdated"},
            at = @At("RETURN"))
    private void mineCraftProtocol$invalidate(CallbackInfo callback) {
        mineCraftProtocol$dirty = true;
    }

    @Inject(method = "tick", at = @At("RETURN"))
    private void mineCraftProtocol$tick(CallbackInfo callback) {
        if (mineCraftProtocol$dirty) mineCraftProtocol$refresh();
    }

    @Unique
    private void mineCraftProtocol$refresh() {
        mineCraftProtocol$dirty = false;
        if (getFocused() instanceof NativeAdvancementControl) setFocused(null);
        mineCraftProtocol$controls.forEach(this::removeWidget);
        mineCraftProtocol$controls.clear();
        var screen = (AdvancementsUiAccessor) this;
        screen.mineCraftProtocol$tabs()
                .forEach(
                        (holder, tab) -> {
                            for (var widget :
                                    ((AdvancementTabUiAccessor) tab)
                                            .mineCraftProtocol$widgets()
                                            .values()) {
                                var control =
                                        addWidget(
                                                new NativeAdvancementControl(
                                                        tab,
                                                        widget,
                                                        () ->
                                                                advancements.setSelectedTab(
                                                                        holder, true)));
                                mineCraftProtocol$controls.add(control);
                            }
                        });
    }
}
