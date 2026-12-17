package io.github.recrivenvi.minecraftprotocol.runtime;

import io.github.recrivenvi.minecraftprotocol.mixin.AdvancementTabUiAccessor;
import io.github.recrivenvi.minecraftprotocol.mixin.AdvancementWidgetUiAccessor;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.screens.advancements.AdvancementTab;
import net.minecraft.client.gui.screens.advancements.AdvancementWidget;
import net.minecraft.client.gui.screens.advancements.AdvancementsScreen;
import net.minecraft.client.input.MouseButtonInfo;

/** Makes the original graph navigable by vanilla keyboard focus and narrator. */
public final class NativeAdvancementControl extends AbstractWidget {
    private final AdvancementTab tab;
    private final AdvancementWidget widget;
    private final Runnable selectTab;

    public NativeAdvancementControl(
            AdvancementTab tab, AdvancementWidget widget, Runnable selectTab) {
        super(
                0,
                0,
                0,
                0,
                ((AdvancementWidgetUiAccessor) widget).mineCraftProtocol$display().getTitle());
        this.tab = tab;
        this.widget = widget;
        this.selectTab = selectTab;
    }

    @Override
    public void setFocused(boolean focused) {
        boolean changed = focused && !isFocused();
        super.setFocused(focused);
        if (changed) {
            selectTab.run();
            var viewport = (AdvancementTabUiAccessor) tab;
            tab.scroll(
                    AdvancementsScreen.WINDOW_INSIDE_WIDTH / 2.0
                            - widget.getX()
                            - viewport.mineCraftProtocol$scrollX(),
                    AdvancementsScreen.WINDOW_INSIDE_HEIGHT / 2.0
                            - widget.getY()
                            - viewport.mineCraftProtocol$scrollY());
        }
    }

    AdvancementWidget advancementWidget() {
        return widget;
    }

    @Override
    protected void updateWidgetNarration(NarrationElementOutput output) {
        var display = ((AdvancementWidgetUiAccessor) widget).mineCraftProtocol$display();
        output.add(NarratedElementType.TITLE, display.getTitle());
        if (isFocused()) output.add(NarratedElementType.USAGE, display.getDescription());
    }

    @Override
    protected boolean isValidClickButton(MouseButtonInfo button) {
        return false;
    }

    @Override
    protected void extractWidgetRenderState(
            GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {}
}
