package ai.frankrail.nav.client.hud;

import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.Font;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Loads the two faces MTR ships and signs its own stations with. Runs once, on the HUD worker, at client start.
 */
public final class HudFonts {

    private static final Logger LOGGER = LoggerFactory.getLogger("frankrail_nav/hud");
    private static final String[] SYSTEM_CJK = {"Noto Serif CJK SC", "Source Han Serif SC", "Songti SC", "SimSun",
            "PingFang SC", "Microsoft YaHei", "Noto Sans CJK SC", "WenQuanYi Micro Hei"};

    private HudFonts() {}

    public static void start() {
        HudSurface.WORKER.execute(() -> {
            try {
                HudType.install(bundled("noto-sans-semibold.ttf"), bundled("noto-serif-cjk-tc-semibold.ttf"));
                return;
            } catch (Throwable t) {
                LOGGER.info("MTR fonts unavailable, using system fonts: {}", t.toString());
            }
            try {
                Font cjk = system();
                HudType.install(new Font(Font.SANS_SERIF, Font.BOLD, 12), cjk);
            } catch (Throwable t) {
                // HudType stays not ready; the callers fall back to plain game text.
                LOGGER.warn("No usable fonts for HUD panels", t);
            }
        });
    }

    /**
     * Java reads a font {@code File} in place but copies a stream to a new temporary file on every launch, which costs
     * 28 MB of writes and a quarter of a second for the Chinese face. So it is unpacked once and reused.
     */
    private static Font bundled(String name) throws Exception {
        Path source = FabricLoader.getInstance().getModContainer("mtr")
                .flatMap(m -> m.findPath("assets/mtr/font/" + name)).orElseThrow();
        Path file = FabricLoader.getInstance().getConfigDir().resolve("frankrail_nav/fonts").resolve(name);
        if (!Files.isRegularFile(file) || Files.size(file) != Files.size(source)) {
            Files.createDirectories(file.getParent());
            Path part = Files.createTempFile(file.getParent(), name, ".part");
            Files.copy(source, part, StandardCopyOption.REPLACE_EXISTING);
            Files.move(part, file, StandardCopyOption.REPLACE_EXISTING);
        }
        return Font.createFont(Font.TRUETYPE_FONT, file.toFile());
    }

    private static Font system() {
        for (String family : SYSTEM_CJK) {
            Font f = new Font(family, Font.BOLD, 12);
            if (f.canDisplay('桃') && f.canDisplay('站')) {
                return f;
            }
        }
        throw new IllegalStateException("no installed font covers Chinese");
    }
}
