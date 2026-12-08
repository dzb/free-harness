package com.jujin.harness.app.chat;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** 图片输入规范化：缩放、格式转换、alpha、损坏保留、扩展名替换。 */
class ImageInputTest {

    private static byte[] image(String format, int w, int h, boolean alpha) throws Exception {
        BufferedImage img = new BufferedImage(w, h,
            alpha ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setColor(alpha ? new Color(255, 0, 0, 120) : Color.BLUE);
            g.fillRect(0, 0, w, h);
        } finally {
            g.dispose();
        }
        var out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(img, format, out), "ImageIO 应支持 " + format);
        return out.toByteArray();
    }

    @Test
    void smallStandardImageIsKeptAsIs() throws Exception {
        byte[] jpeg = image("jpeg", 320, 200, false);
        assertNull(ImageInput.normalize(jpeg, "kline.jpg", "image/jpeg"),
            "小尺寸标准 JPEG 不必重编码");
    }

    @Test
    void nonStandardExtensionIsNormalizedEvenWhenSmall() throws Exception {
        byte[] jpeg = image("jpeg", 320, 200, false);
        var n = ImageInput.normalize(jpeg, "photo.jfif", "image/jpeg");
        assertNotNull(n);
        assertEquals(".jpg", n.extension());
        assertEquals("image/jpeg", n.mime());
    }

    @Test
    void oversizedOpaqueImageScalesAndConvertsToJpeg() throws Exception {
        byte[] png = image("png", 2600, 900, false);
        var n = ImageInput.normalize(png, "huge.png", "image/png");
        assertNotNull(n);
        assertEquals("image/jpeg", n.mime());
        assertEquals(".jpg", n.extension());
        BufferedImage decoded = ImageIO.read(new java.io.ByteArrayInputStream(n.bytes()));
        assertEquals(1600, decoded.getWidth());
        assertTrue(decoded.getHeight() <= 900);
    }

    @Test
    void oversizedTransparentImageStaysPng() throws Exception {
        byte[] png = image("png", 2400, 1200, true);
        var n = ImageInput.normalize(png, "chart.png", "image/png");
        assertNotNull(n);
        assertEquals("image/png", n.mime());
        assertEquals(".png", n.extension());
        BufferedImage decoded = ImageIO.read(new java.io.ByteArrayInputStream(n.bytes()));
        assertTrue(decoded.getColorModel().hasAlpha(), "透明通道必须保留");
        assertEquals(1600, decoded.getWidth());
    }

    @Test
    void gifIsConvertedToSupportedFormat() throws Exception {
        byte[] gif = image("gif", 240, 160, false);
        var n = ImageInput.normalize(gif, "old.gif", "image/gif");
        assertNotNull(n);
        assertEquals("image/jpeg", n.mime());
    }

    @Test
    void corruptBytesKeepOriginalForModelFallback() {
        byte[] bad = "not an image".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertNull(ImageInput.normalize(bad, "bad.png", "image/png"));
        assertNull(ImageInput.normalize(null, "x.png", "image/png"));
        assertNull(ImageInput.normalize(bad, "report.pdf", "application/pdf"));
    }

    @Test
    void extensionReplacementIsSafe() {
        assertEquals("a.jpg", ImageInput.replaceExtension("a.png", ".jpg"));
        assertEquals("noext.jpg", ImageInput.replaceExtension("noext", ".jpg"));
        assertEquals("a.b.jpg", ImageInput.replaceExtension("a.b.png", ".jpg"));
        assertEquals("a.png", ImageInput.replaceExtension("a.png", ""));
    }
}
