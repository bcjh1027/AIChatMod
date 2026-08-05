import com.example.aichat.chat.PixelArtService;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.HashMap;
import java.util.Map;

public class PreviewRender {
    private static final Map<String, Color> COLORS = new HashMap<>();

    static {
        COLORS.put("minecraft:white_concrete", new Color(207, 213, 214));
        COLORS.put("minecraft:light_gray_concrete", new Color(125, 125, 115));
        COLORS.put("minecraft:gray_concrete", new Color(55, 58, 62));
        COLORS.put("minecraft:black_concrete", new Color(8, 10, 15));
        COLORS.put("minecraft:brown_concrete", new Color(96, 60, 32));
        COLORS.put("minecraft:red_concrete", new Color(142, 33, 33));
        COLORS.put("minecraft:orange_concrete", new Color(224, 97, 1));
        COLORS.put("minecraft:yellow_concrete", new Color(241, 175, 21));
        COLORS.put("minecraft:lime_concrete", new Color(128, 199, 31));
        COLORS.put("minecraft:green_concrete", new Color(94, 169, 24));
        COLORS.put("minecraft:cyan_concrete", new Color(21, 137, 145));
        COLORS.put("minecraft:light_blue_concrete", new Color(36, 137, 199));
        COLORS.put("minecraft:blue_concrete", new Color(45, 47, 143));
        COLORS.put("minecraft:purple_concrete", new Color(100, 32, 156));
        COLORS.put("minecraft:magenta_concrete", new Color(169, 48, 159));
        COLORS.put("minecraft:pink_concrete", new Color(214, 101, 143));
        COLORS.put("minecraft:air", new Color(255, 255, 255, 0));
    }

    public static void main(String[] args) throws Exception {
        File src = new File(System.getenv("TEMP"), "yuexia_full.png");
        BufferedImage img = ImageIO.read(src);
        PixelArtService.Result r = PixelArtService.createPlanFromImage(img, "preview", 48, "concrete");
        if (r.error != null) {
            throw new IllegalStateException(r.error);
        }
        int scale = 10;
        int w = r.width * scale;
        int h = r.height * scale;
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        g.setColor(new Color(245, 245, 245));
        g.fillRect(0, 0, w, h);
        String[][] cells = new String[r.height][r.width];
        for (PixelArtService.FillRun run : r.runs) {
            for (int i = run.xStart(); i <= run.xEnd(); i++) {
                cells[run.j()][i] = run.block();
            }
        }
        for (int j = 0; j < r.height; j++) {
            for (int i = 0; i < r.width; i++) {
                Color c = COLORS.get(cells[j][i]);
                if (c == null) {
                    c = new Color(180, 180, 180);
                }
                g.setColor(c);
                g.fillRect(i * scale, j * scale, scale, scale);
                g.setColor(new Color(0, 0, 0, 35));
                g.drawRect(i * scale, j * scale, scale, scale);
            }
        }
        g.dispose();
        File dst = new File(System.getenv("TEMP"), "aichat_preview_yuexia.png");
        ImageIO.write(out, "png", dst);
        System.out.println("saved=" + dst.getAbsolutePath() + " size=" + r.width + "x" + r.height
                + " blocks=" + r.blocks);
    }
}
