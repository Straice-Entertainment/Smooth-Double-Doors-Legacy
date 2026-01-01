package com.straice.smoothdoors.client.ui;

import com.straice.smoothdoors.config.SddConfig;
import com.straice.smoothdoors.config.SddConfigManager;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.SliderWidget;
import net.minecraft.text.Text;

import java.util.Locale;

public class SddConfigScreen extends Screen {
    private final Screen parent;
    private final SddConfig cfg;

    public SddConfigScreen(Screen parent) {
        super(Text.literal("Smooth Double Doors"));
        this.parent = parent;
        this.cfg = SddConfigManager.get();
    }

    @Override
    protected void init() {
        int centerX = this.width / 2;

        int colW = 118;
        int gap = 4;
        int leftX = centerX - colW - gap;
        int rightX = centerX + gap;

        int y = this.height / 4;
        int h = 20;

        // ===== DOUBLE SYNC (2 columns) =====

        // Doors row
        addDrawableChild(toggle(leftX, y, colW, h,
                () -> "Doors | Use: " + (cfg.connectDoors ? "ON" : "OFF"),
                () -> cfg.connectDoors = !cfg.connectDoors));

        addDrawableChild(toggle(rightX, y, colW, h,
                () -> "Doors | Redstone: " + (cfg.redstoneDoubleDoors ? "ON" : "OFF"),
                () -> cfg.redstoneDoubleDoors = !cfg.redstoneDoubleDoors));

        y += 24;

        // Trapdoors row
        addDrawableChild(toggle(leftX, y, colW, h,
                () -> "Traps | Use: " + (cfg.connectTrapdoors ? "ON" : "OFF"),
                () -> cfg.connectTrapdoors = !cfg.connectTrapdoors));

        addDrawableChild(toggle(rightX, y, colW, h,
                () -> "Traps | Redstone: " + (cfg.redstoneDoubleTrapdoors ? "ON" : "OFF"),
                () -> cfg.redstoneDoubleTrapdoors = !cfg.redstoneDoubleTrapdoors));

        y += 24;

        // Fence gates row
        addDrawableChild(toggle(leftX, y, colW, h,
                () -> "Fences | Use: " + (cfg.connectFenceGates ? "ON" : "OFF"),
                () -> cfg.connectFenceGates = !cfg.connectFenceGates));

        addDrawableChild(toggle(rightX, y, colW, h,
                () -> "Fences | Redstone: " + (cfg.redstoneDoubleFenceGates ? "ON" : "OFF"),
                () -> cfg.redstoneDoubleFenceGates = !cfg.redstoneDoubleFenceGates));

        y += 34;

        // ===== ANIMATIONS =====
        addDrawableChild(toggle(centerX - 120, y, 240, h,
                () -> "Animation Doors: " + (cfg.animateDoors ? "ON" : "OFF"),
                () -> cfg.animateDoors = !cfg.animateDoors));
        y += 24;

        addDrawableChild(toggle(centerX - 120, y, 240, h,
                () -> "Animation Traps: " + (cfg.animateTrapdoors ? "ON" : "OFF"),
                () -> cfg.animateTrapdoors = !cfg.animateTrapdoors));
        y += 24;

        addDrawableChild(toggle(centerX - 120, y, 240, h,
                () -> "Animation Fences: " + (cfg.animateFenceGates ? "ON" : "OFF"),
                () -> cfg.animateFenceGates = !cfg.animateFenceGates));
        y += 34;

        // ===== SPEED =====
        addDrawableChild(new SpeedSlider(centerX - 120, y, 240, h,
                "Speed Doors", cfg.doorSpeed, v -> {
            cfg.doorSpeed = v;
            SddConfigManager.save();
        }));
        y += 24;

        addDrawableChild(new SpeedSlider(centerX - 120, y, 240, h,
                "Speed Traps", cfg.trapdoorSpeed, v -> {
            cfg.trapdoorSpeed = v;
            SddConfigManager.save();
        }));
        y += 24;

        addDrawableChild(new SpeedSlider(centerX - 120, y, 240, h,
                "Speed Fences", cfg.fenceGateSpeed, v -> {
            cfg.fenceGateSpeed = v;
            SddConfigManager.save();
        }));
        y += 40;

        addDrawableChild(ButtonWidget.builder(Text.literal("Save and close"), btn -> {
            SddConfigManager.save();
            if (this.client != null) this.client.setScreen(parent);
        }).dimensions(centerX - 120, y, 240, h).build());
    }

    private ButtonWidget toggle(int x, int y, int w, int h, java.util.function.Supplier<String> label,
                                Runnable action) {
        return ButtonWidget.builder(Text.literal(label.get()), btn -> {
            action.run();
            btn.setMessage(Text.literal(label.get()));
            SddConfigManager.save();
        }).dimensions(x, y, w, h).build();
    }

    @Override
    public void close() {
        SddConfigManager.save();
        if (this.client != null) this.client.setScreen(parent);
    }

    private static class SpeedSlider extends SliderWidget {
        private final String label;
        private final java.util.function.Consumer<Float> onApply;

        private static float toSpeed(double v) { return (float) (0.2 + v * 2.8); }
        private static double toValue(float speed) {
            double v = (speed - 0.2) / 2.8;
            if (v < 0) v = 0;
            if (v > 1) v = 1;
            return v;
        }

        SpeedSlider(int x, int y, int w, int h, String label, float speed,
                    java.util.function.Consumer<Float> onApply) {
            super(x, y, w, h, Text.literal(label), toValue(speed));
            this.label = label;
            this.onApply = onApply;
            updateMessage();
        }

        @Override
        protected void updateMessage() {
            float sp = toSpeed(this.value);
            setMessage(Text.literal(label + ": " + String.format(Locale.ROOT, "%.2f", sp) + "x"));
        }

        @Override
        protected void applyValue() {
            onApply.accept(toSpeed(this.value));
        }
    }
}