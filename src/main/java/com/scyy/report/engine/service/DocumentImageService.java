package com.scyy.report.engine.service;

import com.scyy.report.engine.util.MultipartFileUtil;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.xwpf.usermodel.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.util.*;

/**
 * 文档图片提取服务
 * 从 Word 文档中提取图片，并可选择调用 OCR 识别文字
 */
@Slf4j
@Service
public class DocumentImageService {

    @Autowired
    private OcrService ocrService;

    /**
     * 文档中的图片信息
     */
    @Data
    public static class DocumentImage {
        private int index;                    // 图片索引
        private String imageId;             // 图片唯一ID
        private byte[] imageBytes;          // 图片字节数据
        private String contentType;         // MIME类型
        private int width;                  // 宽度（像素，兼容旧字段）
        private int height;                  // 高度（像素，兼容旧字段）
        private Double widthCm;             // 原始宽度（厘米，导出时照用，保证版式一致）
        private Double heightCm;            // 原始高度（厘米）
        private String ocrText;             // OCR 识别文字（如果有）
        private double ocrConfidence;       // OCR 置信度
        private boolean ocrSuccess;         // OCR 是否成功
        private String sourceParagraph;    // 来源段落
        private String context;             // 上下文（前后文字）
    }

    /**
     * 文档图片分析结果
     */
    @Data
    public static class DocumentImageAnalysis {
        private String documentName;
        private int totalImages;
        private List<DocumentImage> images;
        private int ocrSuccessCount;
        private int ocrFailedCount;
        private String summary;
    }

    /**
     * 从 Word 文档中提取所有图片
     */
    public DocumentImageAnalysis extractImagesFromDocument(MultipartFile file, boolean performOcr) {
        log.info("开始提取文档图片: {}, 是否OCR: {}", file.getOriginalFilename(), performOcr);

        DocumentImageAnalysis analysis = new DocumentImageAnalysis();
        analysis.setDocumentName(file.getOriginalFilename());
        analysis.setImages(new ArrayList<>());
        analysis.setOcrSuccessCount(0);
        analysis.setOcrFailedCount(0);

        try (InputStream is = file.getInputStream();
             XWPFDocument document = new XWPFDocument(is)) {

            int imageIndex = 0;
            // 去重：同一张图片可能同时出现在「外层段落遍历」与「表格单元格遍历」里
            // （POI 的 getParagraphs() 在部分文档中会包含表格段落），
            // 旧实现因此把每张图提取两遍（实测 9 张图 → 18 条记录）。
            // 这里用图片字节的 MD5 + 段落文本作为身份键，保证一张图只提一次。
            java.util.Set<String> seenKeys = new java.util.HashSet<>();

            // 遍历所有段落中的图片
            List<XWPFParagraph> allParas = document.getParagraphs();
            for (int pi = 0; pi < allParas.size(); pi++) {
                XWPFParagraph paragraph = allParas.get(pi);
                String paragraphText = paragraph.getText();
                String neighbor = neighborContext(allParas, pi);
                List<XWPFRun> runs = paragraph.getRuns();

                for (XWPFRun run : runs) {
                    List<XWPFPicture> pictures = run.getEmbeddedPictures();
                    if (pictures != null) {
                        for (XWPFPicture picture : pictures) {
                            String key = pictureKey(picture, paragraphText);
                            if (!seenKeys.add(key)) continue;   // 已提取过，跳过
                            DocumentImage image = extractPicture(picture, paragraph, imageIndex, paragraphText, neighbor);
                            analysis.getImages().add(image);

                            // 执行 OCR
                            if (performOcr && ocrService.isAvailable()) {
                                performOcrOnImage(image);
                                if (image.isOcrSuccess()) {
                                    analysis.setOcrSuccessCount(analysis.getOcrSuccessCount() + 1);
                                } else {
                                    analysis.setOcrFailedCount(analysis.getOcrFailedCount() + 1);
                                }
                            }

                            imageIndex++;
                        }
                    }
                }
            }

            // 遍历表格中的图片
            for (XWPFTable table : document.getTables()) {
                for (XWPFTableRow row : table.getRows()) {
                    for (XWPFTableCell cell : row.getTableCells()) {
                        for (XWPFParagraph para : cell.getParagraphs()) {
                            String ctx = neighborContext(cell.getParagraphs(),
                                    cell.getParagraphs().indexOf(para));
                            for (XWPFRun run : para.getRuns()) {
                                List<XWPFPicture> pictures = run.getEmbeddedPictures();
                                if (pictures != null) {
                                    for (XWPFPicture picture : pictures) {
                                        String key = pictureKey(picture, para.getText());
                                        if (!seenKeys.add(key)) continue;
                                        DocumentImage image = extractPicture(picture, para, imageIndex, para.getText(), ctx);
                                        analysis.getImages().add(image);

                                        if (performOcr && ocrService.isAvailable()) {
                                            performOcrOnImage(image);
                                            if (image.isOcrSuccess()) {
                                                analysis.setOcrSuccessCount(analysis.getOcrSuccessCount() + 1);
                                            } else {
                                                analysis.setOcrFailedCount(analysis.getOcrFailedCount() + 1);
                                            }
                                        }

                                        imageIndex++;
                                    }
                                }
                            }
                        }
                    }
                }
            }

            analysis.setTotalImages(imageIndex);

            // 生成摘要
            StringBuilder summary = new StringBuilder();
            summary.append("文档共包含 ").append(imageIndex).append(" 张图片");
            if (performOcr) {
                summary.append("，成功识别 ").append(analysis.getOcrSuccessCount()).append(" 张");
                if (analysis.getOcrFailedCount() > 0) {
                    summary.append("，失败 ").append(analysis.getOcrFailedCount()).append(" 张");
                }
            }
            analysis.setSummary(summary.toString());

            log.info("文档图片提取完成: {} 张图片", imageIndex);

        } catch (Exception e) {
            log.error("提取文档图片失败: {}", e.getMessage(), e);
            analysis.setSummary("图片提取失败: " + e.getMessage());
        }

        return analysis;
    }

    /**
     * 图片身份键：同一张图片被两条遍历路径（段落 / 表格）命中时，用它去重。
     * 仅按字节 MD5 不够 —— 文档里确实可能出现完全相同的两张图（如重复的图标），
     * 因此再叠加所在段落文本，保证既去重又不会把「两张真图」误判成一张。
     */
    private static String pictureKey(XWPFPicture picture, String paragraphText) {
        try {
            byte[] data = picture.getPictureData() == null ? null : picture.getPictureData().getData();
            String md5 = "0";
            if (data != null) {
                byte[] d = java.security.MessageDigest.getInstance("MD5").digest(data);
                StringBuilder sb = new StringBuilder(d.length * 2);
                for (byte b : d) sb.append(String.format("%02x", b));
                md5 = sb.toString();
            }
            return md5 + "|" + (paragraphText == null ? "" : paragraphText.trim());
        } catch (Exception e) {
            return String.valueOf(System.identityHashCode(picture));
        }
    }

    /**
     * 提取单个图片
     */
    private DocumentImage extractPicture(XWPFPicture picture, int index, String paragraphText) {
        return extractPicture(picture, null, index, paragraphText);
    }

    /**
     * 提取单个图片（带所在段落上下文，用于读取 drawing 里的 EMU 尺寸）。
     */
    private DocumentImage extractPicture(XWPFPicture picture, XWPFParagraph ownerParagraph,
                                         int index, String paragraphText) {
        return extractPicture(picture, ownerParagraph, index, paragraphText, null);
    }

    /**
     * 提取单个图片（完整版）。
     *
     * @param neighborContext 图片相邻段落的文字（图片常常独占一段，自身文本为空，
     *                        真正能用来「归位到章节」的锚点是它前后的说明文字）。
     */
    private DocumentImage extractPicture(XWPFPicture picture, XWPFParagraph ownerParagraph,
                                         int index, String paragraphText, String neighborContext) {
        DocumentImage image = new DocumentImage();

        try {
            image.setIndex(index);
            image.setImageId(UUID.randomUUID().toString());
            image.setImageBytes(picture.getPictureData().getData());
            image.setContentType(MultipartFileUtil.getImageContentType(picture.getPictureData().getFileName()));

            // 获取图片尺寸。
            // 说明：POI 3.16 的 XWPFPicture 没有 getWidth()，旧实现用反射调用它必然失败，
            // 于是 width/height 恒为 0/1 —— 原始尺寸彻底丢失，导出时只能按内容宽度硬拉，
            // 这正是「图片位置/大小与原文档不一致」的根因之一。
            // 正确做法：从「该图片自身 run」的 drawing XML 里读 <wp:extent cx="" cy="">（EMU）。
            // 注意必须定位到当前 picture 所属的 run，否则一段里多张图会全部读到第一张的尺寸。
            int[] emu = readPictureExtentEmu(ownerParagraph, picture);
            int widthPx = 0;
            int heightPx = 0;
            if (emu != null && emu[0] > 0 && emu[1] > 0) {
                // EMU → 厘米：1 cm = 360000 EMU（同时给出像素，保持旧字段语义）
                image.setWidthCm(round2(emu[0] / 360000.0));
                image.setHeightCm(round2(emu[1] / 360000.0));
                widthPx = (int) Math.round(emu[0] / 9525.0);   // 96 dpi
                heightPx = (int) Math.round(emu[1] / 9525.0);
            } else if (picture.getPictureData() != null && picture.getPictureData().getData() != null) {
                // 兜底：从图片字节本身读像素尺寸
                int[] px = readImagePixelSize(picture.getPictureData().getData());
                if (px != null && px[0] > 0 && px[1] > 0) {
                    widthPx = px[0];
                    heightPx = px[1];
                    image.setWidthCm(round2(px[0] * 2.54 / 96.0));
                    image.setHeightCm(round2(px[1] * 2.54 / 96.0));
                }
            }
            image.setWidth(widthPx);
            image.setHeight(heightPx);

            image.setSourceParagraph(paragraphText);
            // 锚点优先级：图片自身段落文字 → 相邻段落文字。
            // 图片通常独占一段，此时自身文字为空，必须靠邻居（上文说明句/下文图题）才能归位。
            String anchor = (paragraphText != null && paragraphText.trim().length() >= 4)
                    ? paragraphText
                    : (neighborContext == null ? "" : neighborContext);
            image.setContext(extractContext(anchor, 80));

        } catch (Exception e) {
            log.warn("提取图片信息失败: {}", e.getMessage());
        }

        return image;
    }

    /**
     * 从段落中「指定图片所属 run」的 drawing XML 里读 {@code <wp:extent cx="" cy="">}（EMU）。
     *
     * <p>优先按图片文件名定位到对应 run（{@code r:embed} 关联的 targets）；定位不到时
     * 退化为扫描全部 run，取第一个带 extent 的。失败返回 null。
     */
    private int[] readPictureExtentEmu(XWPFParagraph paragraph, XWPFPicture picture) {
        try {
            if (paragraph == null) return null;
            String wantName = null;
            try {
                wantName = picture.getPictureData() == null ? null
                        : picture.getPictureData().getFileName();
            } catch (Exception ignored) {
                // 忽略，走退化路径
            }
            int[] fallback = null;
            for (XWPFRun r : paragraph.getRuns()) {
                String xml = r.getCTR() == null ? null : r.getCTR().xmlText();
                if (xml == null || xml.isEmpty()) continue;
                int ext = xml.indexOf("wp:extent");
                if (ext < 0) continue;
                int end = xml.indexOf('>', ext);
                if (end < 0) continue;
                String tag = xml.substring(ext, end);
                int cx = extractAttr(tag, "cx");
                int cy = extractAttr(tag, "cy");
                if (cx <= 0 || cy <= 0) continue;
                if (wantName != null && xml.contains(wantName)) {
                    return new int[]{cx, cy};      // 命中目标图片的 run
                }
                if (fallback == null) fallback = new int[]{cx, cy};
            }
            return fallback;
        } catch (Exception e) {
            log.debug("读取图片 EMU 尺寸失败: {}", e.getMessage());
        }
        return null;
    }

    private static int extractAttr(String tag, String name) {
        int p = tag.indexOf(name + "=\"");
        if (p < 0) return -1;
        int s = p + name.length() + 2;
        int e = tag.indexOf('"', s);
        if (e < 0) return -1;
        try {
            return Integer.parseInt(tag.substring(s, e).trim());
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    private static int[] readImagePixelSize(byte[] data) {
        try (java.io.InputStream in = new java.io.ByteArrayInputStream(data)) {
            java.awt.image.BufferedImage img = javax.imageio.ImageIO.read(in);
            if (img != null) return new int[]{img.getWidth(), img.getHeight()};
        } catch (Exception ignored) {
            // 忽略
        }
        return null;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    /**
     * 对图片执行 OCR
     */
    private void performOcrOnImage(DocumentImage image) {
        try {
            // 转换为 MultipartFile
            MultipartFile file = MultipartFileUtil.create(
                    image.getImageBytes(),
                    "image_" + image.getIndex() + ".png",
                    image.getContentType()
            );

            // 调用 OCR 服务
            OcrService.OcrResult result = ocrService.recognizeText(file);

            if (result.isSuccess()) {
                image.setOcrText(result.getFullText());
                image.setOcrConfidence(result.getAverageConfidence());
                image.setOcrSuccess(true);
                log.debug("图片 {} OCR 成功: {} 行文字", image.getIndex(), result.getLines().size());
            } else {
                image.setOcrSuccess(false);
                log.warn("图片 {} OCR 失败: {}", image.getIndex(), result.getErrorMessage());
            }

        } catch (Exception e) {
            image.setOcrSuccess(false);
            log.error("图片 OCR 执行失败: {}", e.getMessage());
        }
    }

    /**
     * 取第 i 段的「相邻文字」：优先前一段，其次后一段。
     *
     * <p>图片基本都独占一段（段落文本为空），真正能标识它属于哪一章的是它前后的
     * 说明句或图题；前端据此把图片插回正确的章节，避免所有图都堆到文末。
     */
    private static String neighborContext(List<XWPFParagraph> paras, int i) {
        if (paras == null || i < 0 || i >= paras.size()) return "";
        for (int off = 1; off <= 3; off++) {
            int b = i - off, f = i + off;
            if (b >= 0) {
                String t = paras.get(b).getText();
                if (t != null && t.trim().length() >= 4) return t.trim();
            }
            if (f < paras.size()) {
                String t = paras.get(f).getText();
                if (t != null && t.trim().length() >= 4) return t.trim();
            }
        }
        return "";
    }

    /**
     * 提取上下文
     */
    private String extractContext(String text, int maxLength) {
        if (text == null || text.isEmpty()) return "";
        if (text.length() <= maxLength) return text;
        return text.substring(0, maxLength) + "...";
    }

    /**
     * 将文档图片合并到文本内容中
     * 返回带 OCR 结果的完整文本
     */
    public String mergeOcrTextWithContent(String originalContent, DocumentImageAnalysis analysis) {
        StringBuilder result = new StringBuilder();

        // 原始内容
        result.append("【文档原文】\n").append(originalContent).append("\n\n");

        // OCR 结果
        if (!analysis.getImages().isEmpty()) {
            result.append("【图片内容识别】\n");

            for (DocumentImage img : analysis.getImages()) {
                if (img.isOcrSuccess() && img.getOcrText() != null && !img.getOcrText().isEmpty()) {
                    result.append("--- 图片 ").append(img.getIndex() + 1).append(" ---\n");
                    result.append("来源: ").append(img.getContext()).append("\n");
                    result.append("识别内容:\n").append(img.getOcrText()).append("\n\n");
                }
            }
        }

        return result.toString();
    }
}
