package io.github.mcdrsingleplayer;

import java.nio.file.Path;
import java.util.function.Consumer;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.LoadingDotsText;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * Menu-time MCDR download prompt. Closing it never installs anything and never blocks a save,
 * so the main-menu button can reopen the same information later.
 */
final class McdrSetupScreen extends Screen {
    /** What the menu shows; the runtime is prepared while no save is open, never for one world. */
    enum Status { CHECKING, READY, INSTALLING, FAILED, NEEDS_INSTALL, NEEDS_PYTHON }

    record View(Status status, String reason, InstallProgress progress, int stalledSeconds) {
        View(Status status, String reason, InstallProgress progress) {
            this(status, reason, progress, 0);
        }
    }

    interface Behaviour {
        View view();
        void install();
        void openPython();
        void dismiss();
        /** Ends MCDR although it is still finishing a backup or restore. */
        default void terminate() { }
        /** Shows the running MCDR console. */
        default void openConsole() { }
        /** 在客户端线程回调，失败时返回 null。 */
        default void exportError(Consumer<Path> finished) { finished.accept(null); }
    }

    private final Behaviour behaviour;
    private Button terminateButton;
    private Button pythonButton;
    private Button downloadButton;
    private Button exportButton;
    private boolean retryLabel;
    private boolean exporting;
    private Component exportResult;

    McdrSetupScreen(Behaviour behaviour) {
        super(Component.translatable("mcdr-singleplayer.setup.title"));
        this.behaviour = behaviour;
    }

    @Override
    protected void init() {
        int buttonWidth = Math.min(260, panelWidth() - 24);
        int left = (width - buttonWidth) / 2;
        int half = (buttonWidth - 4) / 2;
        terminateButton = addRenderableWidget(Button.builder(Component.translatable("mcdr-singleplayer.setup.terminate"),
                button -> behaviour.terminate()).bounds(left, primaryY(), buttonWidth, 20).build());
        pythonButton = addRenderableWidget(Button.builder(Component.translatable("mcdr-singleplayer.setup.python_download"),
                button -> behaviour.openPython()).bounds(left, primaryY(), buttonWidth, 20).build());
        downloadButton = addRenderableWidget(Button.builder(Component.translatable("mcdr-singleplayer.setup.download"),
                button -> behaviour.install()).bounds(left, primaryY(), buttonWidth, 20).build());
        exportButton = addRenderableWidget(Button.builder(Component.translatable("mcdr-singleplayer.setup.export_error"),
                button -> exportError()).bounds(left, primaryY(), half, 20).build());
        exportButton.setTooltip(Tooltip.create(Component.translatable("mcdr-singleplayer.setup.export_hint")));
        addRenderableWidget(Button.builder(Component.translatable("mcdr-singleplayer.console.button"),
                button -> behaviour.openConsole()).bounds(left, secondaryY(), half, 20).build());
        addRenderableWidget(Button.builder(Component.translatable("mcdr-singleplayer.setup.close"),
                button -> onClose()).bounds(left + half + 4, secondaryY(), half, 20).build());
        retryLabel = false;
        updateButtons(behaviour.view());
    }

    @Override public void tick() {
        updateButtons(behaviour.view());
    }

    private void updateButtons(View view) {
        boolean stalled = view.stalledSeconds() > 0;
        boolean failed = view.status() == Status.FAILED;
        show(terminateButton, stalled && !failed);
        show(pythonButton, !stalled && view.status() == Status.NEEDS_PYTHON);
        show(downloadButton, failed || !stalled && view.status() == Status.NEEDS_INSTALL);
        if (retryLabel != failed) {
            retryLabel = failed;
            int buttonWidth = Math.min(260, panelWidth() - 24);
            int left = (width - buttonWidth) / 2;
            int half = (buttonWidth - 4) / 2;
            downloadButton.setWidth(failed ? half : buttonWidth);
            downloadButton.setX(failed ? left + half + 4 : left);
            downloadButton.setMessage(Component.translatable(failed
                    ? "mcdr-singleplayer.setup.retry" : "mcdr-singleplayer.setup.download"));
        }
        show(exportButton, failed);
        exportButton.active = exportButton.visible && !exporting;
        if (!failed) exportResult = null;
    }

    private static void show(Button button, boolean visible) {
        button.visible = visible;
        button.active = visible;
    }

    private void exportError() {
        exporting = true;
        exportResult = Component.translatable("mcdr-singleplayer.setup.exporting");
        updateButtons(behaviour.view());
        behaviour.exportError(path -> {
            exporting = false;
            exportResult = path == null ? Component.translatable("mcdr-singleplayer.setup.export_failed")
                    : Component.translatable("mcdr-singleplayer.setup.export_saved", path.getFileName().toString());
            exportButton.setTooltip(Tooltip.create(path == null ? exportResult : Component.literal(path.toString())));
            updateButtons(behaviour.view());
        });
    }

    // UI_POLISH_2026
    private int panelWidth() { return Math.min(440, Math.max(180, width - 20)); }
    private int panelHeight() { return Math.min(224, Math.max(160, height - 16)); }
    private int panelX() { return (width - panelWidth()) / 2; }
    private int panelY() { return (height - panelHeight()) / 2; }
    private int primaryY() { return panelY() + panelHeight() - 56; }
    private int secondaryY() { return panelY() + panelHeight() - 30; }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        // UI_POLISH_2026
        int panelX = panelX();
        int panelY = panelY();
        int panelWidth = panelWidth();
        int panelHeight = panelHeight();
        VanillaConfluxUi.backdrop(graphics, width, height, 0x90000000);
        VanillaConfluxUi.panel(graphics, panelX, panelY, panelWidth, panelHeight);
        VanillaConfluxUi.accent(graphics, panelX, panelY, panelWidth);

        View view = behaviour.view();
        VanillaConfluxUi.center(graphics, font, Component.translatable("mcdr-singleplayer.mod_name"),
                width / 2, panelY + 12, 0xffaaaaaa);
        VanillaConfluxUi.center(graphics, font, title, width / 2, panelY + 28, 0xffffffff);
        VanillaConfluxUi.divider(graphics, panelX + 12, panelY + 42, panelWidth - 24);

        int textWidth = panelWidth - 36;
        int y = panelY + 54;
        var resultLines = view.status() == Status.FAILED && exportResult != null
                ? font.split(exportResult, textWidth) : java.util.List.<net.minecraft.util.FormattedCharSequence>of();
        int contentBottom = primaryY() - 12 - Math.max(0, resultLines.size() - 1) * 10;
        int statusColor = view.status() == Status.FAILED ? 0xffff7777
                : view.status() == Status.INSTALLING ? 0xffffd866
                : view.status() == Status.READY ? 0xffc6e3c6 : 0xffdddddd;
        for (var line : font.split(message(view), textWidth)) {
            if (y + 10 > contentBottom) break;
            VanillaConfluxUi.center(graphics, font, line, width / 2, y, statusColor);
            y += 10;
        }

        if (view.status() == Status.FAILED || view.status() == Status.INSTALLING) {
            InstallProgress progress = view.progress();
            if (progress != null) {
                Component stage = Component.translatable(progress.translationKey());
                if (progress.attempt() > 0) {
                    stage = stage.copy().append(Component.translatable("mcdr-singleplayer.install.attempt", progress.attempt()));
                }
                for (var line : font.split(stage, textWidth)) {
                    if (y + 10 > contentBottom) break;
                    VanillaConfluxUi.center(graphics, font, line, width / 2, y,
                            view.status() == Status.FAILED ? 0xffff7777 : 0xffffd866);
                    y += 10;
                }
            }
        }
        if (view.status() == Status.INSTALLING && y + 10 <= contentBottom) {
            VanillaConfluxUi.center(graphics, font,
                    LoadingDotsText.get(System.currentTimeMillis()), width / 2, y + 2, 0xffaaaaaa);
            y += 12;
        }

        int hintY = Math.min(y + 6, contentBottom);
        if (!resultLines.isEmpty()) {
            for (var line : resultLines) {
                VanillaConfluxUi.center(graphics, font, line, width / 2, hintY, 0xffdddddd);
                hintY += 10;
            }
        } else {
            VanillaConfluxUi.center(graphics, font,
                    Component.translatable("mcdr-singleplayer.setup.escape_hint"),
                    width / 2, hintY, 0xff888888);
        }
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
    }

    /** The stalled prompt names the wait; every other status has one fixed paragraph. */
    private static Component message(View view) {
        if (view.status() != Status.FAILED && view.stalledSeconds() > 0) {
            return Component.translatable("mcdr-singleplayer.setup.stalled", view.stalledSeconds());
        }
        return Component.translatable(messageKey(view));
    }

    /** One short paragraph per status; the four detected reasons keep their own wording. */
    private static String messageKey(View view) {
        if (view.status() == Status.READY || view.status() == Status.INSTALLING) {
            return "mcdr-singleplayer.setup." + (view.status() == Status.READY ? "ready" : "installing");
        }
        if (view.status() == Status.FAILED) return "mcdr-singleplayer.setup.failed";
        return switch (view.reason()) {
            case McdrSetup.PYTHON_MISSING -> "mcdr-singleplayer.setup.python_missing";
            case McdrSetup.PIP_MISSING -> "mcdr-singleplayer.setup.pip_missing";
            case "missing" -> "mcdr-singleplayer.setup.missing";
            case "outdated" -> "mcdr-singleplayer.setup.outdated";
            case "plugin" -> "mcdr-singleplayer.setup.plugin_outdated";
            case "broken" -> "mcdr-singleplayer.setup.broken";
            default -> "mcdr-singleplayer.setup.checking";
        };
    }

    @Override public void onClose() {
        behaviour.dismiss();
        super.onClose();
    }

    @Override public boolean shouldCloseOnEsc() { return true; }
    @Override public boolean isPauseScreen() { return false; }
}
