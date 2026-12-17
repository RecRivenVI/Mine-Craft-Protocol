package io.github.recrivenvi.minecraftprotocol.mixin;

import io.github.recrivenvi.minecraftprotocol.runtime.NativeSlotControl;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(AbstractContainerScreen.class)
abstract class NativeContainerNarrationMixin extends Screen {
    protected NativeContainerNarrationMixin(Component title) {
        super(title);
    }

    @Shadow protected int leftPos;
    @Shadow protected int topPos;

    @Shadow
    protected abstract void slotClicked(Slot slot, int slotIndex, int button, ContainerInput type);

    @Unique private final List<NativeSlotControl> mineCraftProtocol$controls = new ArrayList<>();
    @Unique private List<Slot> mineCraftProtocol$slots = List.of();

    @Inject(method = "init", at = @At("RETURN"))
    private void mineCraftProtocol$addSlotNarration(CallbackInfo callback) {
        mineCraftProtocol$syncSlots(true);
    }

    @Inject(method = "tick", at = @At("RETURN"))
    private void mineCraftProtocol$updateSlotNarration(CallbackInfo callback) {
        mineCraftProtocol$syncSlots(false);
    }

    @Unique
    private void mineCraftProtocol$syncSlots(boolean reinitializing) {
        var container = (AbstractContainerScreen<?>) (Object) this;
        if (!container
                .getClass()
                .getPackageName()
                .equals(AbstractContainerScreen.class.getPackageName())) return;
        var slots = container.getMenu().slots;
        var geometry = (AbstractContainerScreenAccessor) container;
        int left = geometry.mineCraftProtocol$getLeftPos();
        int top = geometry.mineCraftProtocol$getTopPos();
        if (!reinitializing && mineCraftProtocol$slots.equals(slots)) {
            mineCraftProtocol$controls.forEach(control -> control.updatePosition(left, top));
            return;
        }
        if (getFocused() instanceof NativeSlotControl) setFocused(null);
        mineCraftProtocol$controls.forEach(this::removeWidget);
        mineCraftProtocol$controls.clear();
        mineCraftProtocol$slots = List.copyOf(slots);
        for (Slot slot : slots) {
            var control =
                    addWidget(
                            new NativeSlotControl(
                                    slot,
                                    left,
                                    top,
                                    () -> container.getMenu().slots.contains(slot),
                                    () -> slotClicked(slot, slot.index, 0, ContainerInput.PICKUP)));
            mineCraftProtocol$controls.add(control);
        }
    }
}
