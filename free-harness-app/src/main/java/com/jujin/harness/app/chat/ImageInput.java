package com.jujin.harness.app.chat;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Locale;

/**
 * 图片输入规范化 — 多模态输入的第一道关。
 *
 * <p>不同模型对图片格式/尺寸的容忍度不同：WebP/GIF、超大截图、EXIF 旋转都可能 400。
 * 上传时统一解码、限制像素、按最长边缩放到 1600、转成 JPEG（不透明）或 PNG（有 alpha），
 * 从源头减少「模型不支持视觉」类失败。
 *
 * <p>不做 OCR，也不做 EXIF 方向校正（ImageIO 无内置方向读取；需要时再接元数据库）。
 * 无法解码的图片保留原样，由模型/fallback 决定。
 */
final class ImageInput {

    static final int MAX_DIMENSION = 1600;
    static final int MAX_RETAIN_BYTES = 1_500_000;
    static final long MAX_PIXELS = 40_000_000L;
    static final float JPEG_QUALITY = 0.85f;

    record Normalized(byte[] bytes, String mime, String extension) {}

    private ImageInput() {}

    /**
     * @return null = 保持原样（已足够小/已是安全格式/解码器不支持）
     * @throws IllegalArgumentException 图片像素超过解压保护上限
     */
    static Normalized normalize(byte[] raw, String fileName, String mime) {
        if (raw == null || raw.length == 0 || !looksImage(fileName, mime)) return null;
        try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(raw))) {
            if (iis == null) return null;
            var readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) return null;   // WebP 等本机无解码器：保留原样
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0) return null;
                if ((long) width * height > MAX_PIXELS) {
                    throw new IllegalArgumentException(
                        "图片像素过大（" + width + "x" + height + "，上限 4000 万像素）");
                }
                boolean standard = isStandard(reader.getFormatName())
                    && hasStandardExtension(fileName)
                    && width <= MAX_DIMENSION && height <= MAX_DIMENSION
                    && raw.length <= MAX_RETAIN_BYTES;
                if (standard) return null;

                BufferedImage image = reader.read(0);
                if (image == null) return null;
                BufferedImage scaled = scale(image, MAX_DIMENSION);
                boolean alpha = scaled.getColorModel().hasAlpha();
                byte[] encoded = alpha ? png(scaled) : jpeg(scaled);
                if (encoded == null || encoded.length == 0) return null;
                return new Normalized(encoded, alpha ? "image/png" : "image/jpeg",
                    alpha ? ".png" : ".jpg");
            } catch (IllegalArgumentException e) {
                throw e;
            } catch (Exception e) {
                // 解码失败：保留原样，交给模型侧/去图降级处理
                return null;
            } finally {
                reader.dispose();
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            return null;
        }
    }

    static String replaceExtension(String fileName, String extension) {
        if (fileName == null || fileName.isBlank() || extension == null || extension.isBlank()) {
            return fileName;
        }
        int dot = fileName.lastIndexOf('.');
        String base = dot > 0 ? fileName.substring(0, dot) : fileName;
        return base + extension;
    }

    private static boolean looksImage(String fileName, String mime) {
        String name = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        String type = mime == null ? "" : mime.toLowerCase(Locale.ROOT);
        return type.startsWith("image/") || name.endsWith(".png") || name.endsWith(".jpg")
            || name.endsWith(".jpeg") || name.endsWith(".gif") || name.endsWith(".webp")
            || name.endsWith(".bmp");
    }

    private static boolean hasStandardExtension(String fileName) {
        if (fileName == null) return false;
        String name = fileName.toLowerCase(Locale.ROOT);
        return name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".png");
    }

    private static boolean isStandard(String formatName) {
        if (formatName == null) return false;
        String f = formatName.toLowerCase(Locale.ROOT);
        return f.contains("jpeg") || f.contains("jpg") || f.contains("png");
    }

    private static BufferedImage scale(BufferedImage source, int maxDimension) {
        int w = source.getWidth();
        int h = source.getHeight();
        int longest = Math.max(w, h);
        boolean alpha = source.getColorModel().hasAlpha();
        if (longest <= maxDimension) {
            return convert(source, alpha);
        }
        double ratio = (double) maxDimension / longest;
        int nw = Math.max(1, (int) Math.round(w * ratio));
        int nh = Math.max(1, (int) Math.round(h * ratio));
        BufferedImage target = new BufferedImage(nw, nh,
            alpha ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        Graphics2D g = target.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(RenderingHints.KEY_RENDERING,
                RenderingHints.VALUE_RENDER_QUALITY);
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
                RenderingHints.VALUE_ANTIALIAS_ON);
            g.drawImage(source, 0, 0, nw, nh, null);
        } finally {
            g.dispose();
        }
        return target;
    }

    private static BufferedImage convert(BufferedImage source, boolean alpha) {
        if (alpha && source.getType() == BufferedImage.TYPE_INT_ARGB) return source;
        if (!alpha && source.getType() == BufferedImage.TYPE_INT_RGB) return source;
        BufferedImage target = new BufferedImage(source.getWidth(), source.getHeight(),
            alpha ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        Graphics2D g = target.createGraphics();
        try { g.drawImage(source, 0, 0, null); }
        finally { g.dispose(); }
        return target;
    }

    private static byte[] jpeg(BufferedImage image) {
        try {
            ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
            ImageWriteParam param = writer.getDefaultWriteParam();
            if (param.canWriteCompressed()) {
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(JPEG_QUALITY);
            }
            var out = new ByteArrayOutputStream();
            try (ImageOutputStream ios = ImageIO.createImageOutputStream(out)) {
                writer.setOutput(ios);
                writer.write(null, new IIOImage(image, null, null), param);
            } finally {
                writer.dispose();
            }
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] png(BufferedImage image) {
        try {
            var out = new ByteArrayOutputStream();
            if (!ImageIO.write(image, "png", out)) return null;
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }
}
