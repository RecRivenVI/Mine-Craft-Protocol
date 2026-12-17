package io.github.recrivenvi.minecraftprotocol.runtime;

import java.util.function.BooleanSupplier;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import org.lwjgl.glfw.GLFW;

/** A keyboard/narration entry for a slot whose normal mouse path remains on the container. */
public final class NativeSlotControl extends AbstractWidget {
    private final Slot slot;
    private final Runnable activate;
    private final BooleanSupplier live;

    public NativeSlotControl(
            Slot slot, int left, int top, BooleanSupplier live, Runnable activate) {
        super(left + slot.x, top + slot.y, 16, 16, Component.empty());
        this.slot = slot;
        this.live = live;
        this.activate = activate;
    }

    ItemStack stack() {
        return slot.getItem();
    }

    public void updatePosition(int left, int top) {
        setX(left + slot.x);
        setY(top + slot.y);
    }

    String nativeClass() {
        return slot.getClass().getName();
    }

    boolean available() {
        return live.getAsBoolean() && slot.isActive();
    }

    @Override
    public Component getMessage() {
        return stack().getHoverName();
    }

    @Override
    protected void updateWidgetNarration(NarrationElementOutput output) {
        output.add(
                NarratedElementType.TITLE, Component.translatable("narrator.select", getMessage()));
    }

    @Override
    public boolean keyPressed(int key, int scanCode, int modifiers) {
        if (!isFocused()
                || !available()
                || key != GLFW.GLFW_KEY_ENTER
                        && key != GLFW.GLFW_KEY_KP_ENTER
                        && key != GLFW.GLFW_KEY_SPACE) return false;
        activate.run();
        return true;
    }

    @Override
    protected boolean isValidClickButton(int button) {
        return false;
    }

    @Override
    protected void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {}
}
