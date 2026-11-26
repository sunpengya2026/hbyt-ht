package com.scyy.report.engine.service;

import com.scyy.report.engine.model.perforation.*;
import com.scyy.report.engine.service.perforation.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.util.*;

/**
 * 射孔方案智能生成 Agent 编排器。
 *
 * <p>职责链条：
 * <pre>
 *   地质设计 docx / 辅助曲线文件
 *     → {@link #extractSourceData} 提取压裂点参数表
 *     → {@link CurveDataParser} 解析辅助曲线
 *     → {@link ClusterStructureGenerator} 生成初始段簇结构
 *     → {@link ClusterDepthOptimizer} MSE+全烃优化簇顶深
 *     → {@link PackerPositionCalculator} 计算封隔器位置并避让套管接箍
 *     → {@link FractureStageTableBuilder} 组装输出表
 * </pre>
 */
@Slf4j
@Service
public class PerforationDesignAgent {

    @Autowired
    private CurveDataParser curveDataParser;

    @Autowired
    private ClusterStructureGenerator clusterStructureGenerator;

    @Autowired
    private ClusterDepthOptimizer clusterDepthOptimizer;

    @Autowired
    private PackerPositionCalculator packerPositionCalculator;

    @Autowired
    private FractureStageTableBuilder fractureStageTableBuilder;

    @Autowired
    private PerforationAgentSpec spec;

    /**
     * 生成过程中的进度回调（流式接口用）。
     */
    public interface ProgressCallback {
        void emit(String event, Map<String, Object> payload);
    }

    /**
     * 主流程：智能生成分段射孔方案。
     *
     * @param sourceDoc          地质设计文档（必选）
     * @param curveFiles         辅助曲线文件数组（可选，下标 0=MSE, 1=套管接箍, 2=全烃, 3=伽马）
     * @param perforationMethod  射孔方式
     * @param avoidDistance      避让距离（m）
     * @param mseThreshold       MSE 阈值
     * @param maxShift           最大偏移量（m）
     * @param progress           进度回调（可为 null）
     * @return 优化结果
     */
    public PerforationOptimizeResult generate(
            MultipartFile sourceDoc,
            MultipartFile[] curveFiles,
            String perforationMethod,
            Double avoidDistance,
            Double mseThreshold,
            Double maxShift,
            ProgressCallback progress) {
        return generate(sourceDoc, curveFiles, perforationMethod, avoidDistance,
                mseThreshold, maxShift, progress, null);
    }

    /**
     * 主流程（带井名）：井名用于在多个压裂点表中挑出本井那张（如 3平1 / 3平2）。
     */
    public PerforationOptimizeResult generate(
            MultipartFile sourceDoc,
            MultipartFile[] curveFiles,
            String perforationMethod,
            Double avoidDistance,
            Double mseThreshold,
            Double maxShift,
            ProgressCallback progress,
            String wellName) {

        long t0 = System.currentTimeMillis();
        PerforationOptimizeResult result = new PerforationOptimizeResult();
        List<String> warnings = new ArrayList<>();

        double avoid = avoidDistance != null ? avoidDistance : 2.0;
        double mseThr = mseThreshold != null ? mseThreshold : 10.0;
        double shift = maxShift != null ? maxShift : 5.0;

        try {
            // 1) 提取源文档压裂点参数表（无源文档时用模拟数据兜底）
            curve(progress, "parsing", "解析地质设计文档", 10);
            if (sourceDoc == null || sourceDoc.isEmpty()) {
                log.warn("设计文档未送达：sourceDoc 为{}", sourceDoc == null ? "null" : "空文件");
            } else {
                log.info("设计文档已送达：name={}, size={} bytes, contentType={}",
                        sourceDoc.getOriginalFilename(), sourceDoc.getSize(), sourceDoc.getContentType());
            }
            List<Map<String, Object>> sourceData = extractSourceData(sourceDoc, wellName);
            if (sourceData.isEmpty()) {
                log.warn("未能从设计文档提取压裂点表，回退模拟数据（若文件已送达，请检查表头是否含「段号/顶深/底深」）");
                warnings.add("未能从设计文档中识别到压裂点参数表（需含「段号」「段顶深」「段底深」列），已使用模拟数据生成示例方案");
                sourceData = buildMockSourceData();
            } else {
                log.info("设计文档提取成功：{} 段", sourceData.size());
            }
            curve(progress, "parsing", "解析地质设计文档完成", 25);

            // 2) 解析辅助曲线文件
            curve(progress, "parsing", "解析辅助曲线文件", 30);
            ClusterCurveData curveData = parseCurveFiles(curveFiles, progress, warnings);
            curve(progress, "parsing", "辅助曲线解析完成", 40);

            // 3) 生成段簇结构
            curve(progress, "calculating", "生成段簇结构", 50);
            List<OptimizedCluster> clusters = clusterStructureGenerator.generateStructure(sourceData);
            if (clusters.isEmpty()) {
                warnings.add("未生成任何段簇，请检查地质设计文档中的压裂点参数表");
                result.setWarnings(warnings);
                return result;
            }
            curve(progress, "calculating", "段簇结构生成完成：共 " + clusters.size() + " 个簇", 55);

            // 4) 簇顶深 / 簇底深优化（含接箍避让）
            //
            // ⚠️ avoidDistance 必须传进来：业务口径第 2、3 步要求簇顶深和簇底深
            //    都与套管接箍下深保持 ≥ 2m，这个避让距离就是页面上的「避让距离」参数。
            //    早期版本只把 avoid 用在封隔器上，簇顶/底深完全不看接箍，
            //    结果接箍被打在射孔段里也没人拦。
            curve(progress, "calculating", "优化簇顶深", 60);
            clusterDepthOptimizer.optimizeAll(clusters, curveData, mseThr, shift, avoid);
            curve(progress, "calculating", "簇顶深优化完成", 70);

            // 5) 封隔器位置计算（取夹住初始位置的上下接箍 + 2m 避让）
            curve(progress, "calculating", "计算封隔器位置", 75);
            packerPositionCalculator.calculateAll(clusters, curveData.collarDepths(), avoid);
            curve(progress, "calculating", "封隔器位置计算完成", 85);

            // 6) 组装结果
            curve(progress, "calculating", "组装输出结果", 90);

            /*
             * 调整统计 —— 三类必须互斥，mseOpt + collarAvoid + unchanged == clusters.size()。
             *
             * 🔴 这里是 else-if 而不是三个独立 if：一个簇完全可能既被 MSE 优选
             * 挪过位置、又被接箍挤过封隔器。若各自独立累加，三项相加会超过簇总数，
             * 页面上的「未调整 / MSE优化 / 避让」就会自相矛盾（实测安13-7-3平3
             * 9 段 mse=9、packer=6，独立累加得出 15 段）。
             *
             * 归类优先级：MSE 优先（主动优选，更该被看见），其次接箍避让，最后未调整。
             * 重叠的那部分单独记在 bothMseAndPacker，只用于说明、不参与三项相加。
             */
            int mseOpt = 0, collarAvoid = 0, unchanged = 0, bothMseAndPacker = 0;
            for (OptimizedCluster c : clusters) {
                if (c.isMseAdjusted()) {
                    mseOpt++;
                    if (c.isPackerAdjusted()) bothMseAndPacker++;
                } else if (c.isPackerAdjusted()) {
                    collarAvoid++;
                } else {
                    unchanged++;
                }
            }
            log.info("[射孔] 调整统计（簇级）：总数={} MSE优化={} 接箍避让={} 未调整={}（其中两者兼有={}）",
                    clusters.size(), mseOpt, collarAvoid, unchanged, bothMseAndPacker);

            AdjustSummary adjustSummary = AdjustSummary.builder()
                    .mseOptimized(mseOpt)
                    .collarAvoided(collarAvoid)
                    .unchanged(unchanged)
                    .build();

            PackerSummary packerSummary = PackerSummary.builder()
                    .total(clusters.size())
                    .adjusted(collarAvoid)
                    .build();

            result.setClusters(clusters);
            result.setAdjustSummary(adjustSummary);
            result.setPackerSummary(packerSummary);
            result.setWarnings(warnings);
            result.setCurves(curveData);

            curve(progress, "done", "射孔方案生成完成", 100);

            long costMs = System.currentTimeMillis() - t0;
            log.info("射孔方案生成完成：簇={}, MSE优化={}, 接箍避让={}, 未调整={}, 耗时={}ms",
                    clusters.size(), mseOpt, collarAvoid, unchanged, costMs);

            // done 事件带结果摘要
            if (progress != null) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("status", "done");
                payload.put("clusters", clusters.size());
                payload.put("adjusted", mseOpt + collarAvoid);
                payload.put("costMs", costMs);
                progress.emit("result", payload);
            }

            return result;

        } catch (Exception e) {
            log.error("射孔方案生成失败", e);
            warnings.add("生成失败：" + e.getMessage());
            result.setWarnings(warnings);
            if (progress != null) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("status", "error");
                payload.put("message", friendlyError(e, "射孔方案生成失败"));
                progress.emit("error", payload);
            }
            return result;
        }
    }

    /* ============================================================
     *  子步骤
     * ============================================================ */

    /**
     * 从地质设计文档提取压裂点参数表。
     *
     * <p>支持 docx / doc / xlsx / xls。解析后按表头关键字映射为
     * {@link ClusterStructureGenerator} 可识别的字段：
     * <ul>
     *   <li>段号 → {@code stageNo}</li>
     *   <li>段顶深 / MD顶 / 顶深 → {@code mdTop}</li>
     *   <li>段底深 / MD底 / 底深 → {@code mdBottom}</li>
     *   <li>是否分簇 / 分簇 → {@code clustering}</li>
     * </ul>
     * 同时保留 {@code colN} 原始列，便于下游追溯。返回空列表表示未找到压裂点表。
     */
    private List<Map<String, Object>> extractSourceData(MultipartFile sourceDoc) throws Exception {
        return extractSourceData(sourceDoc, null);
    }

    /**
     * @param wellName 目标井名（如「郑58-5B-3平1」），用于在多个压裂点表中挑出本井那张；
     *                 为空时取第一张能解析的表
     */
    private List<Map<String, Object>> extractSourceData(MultipartFile sourceDoc, String wellName) throws Exception {
        if (sourceDoc == null || sourceDoc.isEmpty()) {
            return new ArrayList<>();
        }
        String fname = sourceDoc.getOriginalFilename();
        String lower = fname == null ? "" : fname.toLowerCase();
        // 统一收集「表头 + 数据行」的原始文本表格，再做表头映射
        // captions 与 tables 一一对应：记录每张表前最近的标题段落
        List<RawTable> tables = new ArrayList<>();
        try (InputStream in = sourceDoc.getInputStream()) {
            if (lower.endsWith(".xlsx") || lower.endsWith(".xls")) {
                try (org.apache.poi.ss.usermodel.Workbook wb = org.apache.poi.ss.usermodel.WorkbookFactory.create(in)) {
                    for (int s = 0; s < wb.getNumberOfSheets(); s++) {
                        org.apache.poi.ss.usermodel.Sheet sheet = wb.getSheetAt(s);
                        List<List<String>> rows = new ArrayList<>();
                        for (int i = sheet.getFirstRowNum(); i <= sheet.getLastRowNum(); i++) {
                            org.apache.poi.ss.usermodel.Row row = sheet.getRow(i);
                            if (row == null) {
                                rows.add(new ArrayList<>());
                                continue;
                            }
                            List<String> cells = new ArrayList<>();
                            int last = Math.max(row.getLastCellNum(), 0);
                            for (int j = 0; j < last; j++) {
                                cells.add(cellText(row.getCell(j)));
                            }
                            rows.add(cells);
                        }
                        tables.add(new RawTable(sheet.getSheetName(), rows));
                    }
                }
            } else if (lower.endsWith(".docx")) {
                tables.addAll(readDocxTablesWithCaption(in));
            } else if (lower.endsWith(".doc")) {
                tables.addAll(readHwpfTables(in));
            }
        }
        return pickStageTable(tables, wellName);
    }

    /** 带标题的原始表格 */
    private static class RawTable {
        final String caption;
        final List<List<String>> rows;

        RawTable(String caption, List<List<String>> rows) {
            this.caption = caption;
            this.rows = rows;
        }
    }

    /**
     * 从 docx 读取全部表格，并记录每张表前最近的标题段落。
     *
     * <p>地质设计里多张压裂点表并列（表5 = 3平1、表6 = 3平2），
     * 必须靠表前标题区分，否则会取到别的井的数据。
     */
    private List<RawTable> readDocxTablesWithCaption(InputStream in) throws Exception {
        List<RawTable> out = new ArrayList<>();
        try (org.apache.poi.xwpf.usermodel.XWPFDocument doc = new org.apache.poi.xwpf.usermodel.XWPFDocument(in)) {
            // getBodyElements() 已按文档顺序返回段落与表格（IBodyElement），无需解析 XML DOM
            String lastCaption = "";
            for (org.apache.poi.xwpf.usermodel.IBodyElement el : doc.getBodyElements()) {
                if (el instanceof org.apache.poi.xwpf.usermodel.XWPFParagraph) {
                    String txt = ((org.apache.poi.xwpf.usermodel.XWPFParagraph) el).getText();
                    if (txt != null && !txt.trim().isEmpty()) {
                        lastCaption = txt.trim();
                    }
                } else if (el instanceof org.apache.poi.xwpf.usermodel.XWPFTable) {
                    org.apache.poi.xwpf.usermodel.XWPFTable table = (org.apache.poi.xwpf.usermodel.XWPFTable) el;
                    List<List<String>> rows = new ArrayList<>();
                    for (org.apache.poi.xwpf.usermodel.XWPFTableRow r : table.getRows()) {
                        List<String> cells = new ArrayList<>();
                        for (org.apache.poi.xwpf.usermodel.XWPFTableCell c : r.getTableCells()) {
                            cells.add(normText(c.getText()));
                        }
                        rows.add(cells);
                    }
                    out.add(new RawTable(lastCaption, rows));
                }
            }
        }
        return out;
    }

    /**
     * 从多张表里挑出本井的压裂点表。
     *
     * <p>策略：
     * <ol>
     *   <li>先按「标题含井名 + 含压裂点/分段」过滤，命中则优先；</li>
     *   <li>其次按「标题含压裂点/压裂段/分段」过滤；</li>
     *   <li>都没有则取第一张能解析出段数据的表。</li>
     * </ol>
     */
    private List<Map<String, Object>> pickStageTable(List<RawTable> tables, String wellName) {
        if (tables == null || tables.isEmpty()) return new ArrayList<>();

        List<RawTable> candidates = new ArrayList<>();
        if (wellName != null && !wellName.trim().isEmpty()) {
            String w = squash(wellName);
            for (RawTable t : tables) {
                if (t.caption != null && captionMatchesWell(t.caption, w)) {
                    candidates.add(t);
                }
            }
        }
        if (candidates.isEmpty()) {
            for (RawTable t : tables) {
                String c = t.caption == null ? "" : t.caption;
                if (c.contains("压裂点") || c.contains("压裂段") || c.contains("分段射孔")) {
                    candidates.add(t);
                }
            }
        }
        if (candidates.isEmpty()) {
            candidates.addAll(tables);
        }

        for (RawTable t : candidates) {
            List<Map<String, Object>> mapped = mapStageTable(t.rows);
            if (!mapped.isEmpty()) {
                log.info("命中压裂点表：标题=「{}」, 段数={}", t.caption, mapped.size());
                return mapped;
            }
        }
        log.warn("未找到可解析的压裂点表，共扫描 {} 张表", tables.size());
        return new ArrayList<>();
    }

    /**
     * 判断表标题是否属于某口井。
     *
     * <p>⚠️ 这里不能简单用 {@code contains} 比井名：实测文档中心里同一口井的井名
     * 存在两种写法 ——「安13-5-3平1」和「安13-5- 3平1」（中间多一个空格），
     * 而文档表标题里写的是「安13-5-3平1井压裂点参数表」。若只做字符串包含，
     * 带空格的井名永远匹配不到，整张表解析结果为空 → 回退模拟数据。
     *
     * <p>所以这里先把两侧的空白、各类连字符、全角符号全部归一化，
     * 再用「归一化后包含」匹配。
     */
    private static boolean captionMatchesWell(String caption, String squeezedWell) {
        if (caption == null || squeezedWell == null || squeezedWell.isEmpty()) return false;
        String c = normalizeWellKey(caption);
        if (c.contains(squeezedWell)) return true;
        // 兜底：井名核心段（去掉「井」后缀与所有分隔符）再比一次
        String core = squeezedWell.replace("井", "");
        return !core.isEmpty() && c.contains(core);
    }

    /** 井名归一化：去空白与常见连接符（半/全角减号、下划线、间隔号） */
    private static String normalizeWellKey(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\s\\u00a0]", "")
                .replace('\u2010', '-').replace('\u2011', '-').replace('\u2012', '-')
                .replace('\u2013', '-').replace('\u2014', '-').replace('\u2015', '-')
                .replace('\uff0d', '-')
                .replace('_', '-').replace('\u00b7', '-');
    }

    /** 单元格转文本（数值去掉多余的 .0） */
    private static String cellText(org.apache.poi.ss.usermodel.Cell cell) {
        if (cell == null) return "";
        switch (cell.getCellTypeEnum()) {
            case NUMERIC:
                double v = cell.getNumericCellValue();
                if (v == Math.floor(v) && !Double.isInfinite(v)) {
                    return String.valueOf((long) v);
                }
                return String.valueOf(v);
            case FORMULA:
                try {
                    double fv = cell.getNumericCellValue();
                    if (fv == Math.floor(fv) && !Double.isInfinite(fv)) {
                        return String.valueOf((long) fv);
                    }
                    return String.valueOf(fv);
                } catch (Exception e) {
                    return cell.getStringCellValue();
                }
            case STRING:
                return cell.getStringCellValue();
            case BOOLEAN:
                return String.valueOf(cell.getBooleanCellValue());
            default:
                return "";
        }
    }

    /** 读取 .doc（Word 97-2003）中的全部表格 */
    private static List<RawTable> readHwpfTables(InputStream in) throws Exception {
        List<RawTable> out = new ArrayList<>();
        try (org.apache.poi.hwpf.HWPFDocument doc = new org.apache.poi.hwpf.HWPFDocument(in)) {
            org.apache.poi.hwpf.usermodel.Range range = doc.getRange();
            int lastTableStart = -1;
            for (int i = 0; i < range.numParagraphs(); i++) {
                org.apache.poi.hwpf.usermodel.Paragraph p = range.getParagraph(i);
                if (!p.isInTable()) continue;
                org.apache.poi.hwpf.usermodel.Table t = range.getTable(p);
                if (t == null) continue;
                // 同一表格内的多个段落会重复返回同一个 Table，用起始位置去重
                int start = t.getStartOffset();
                if (start == lastTableStart) continue;
                lastTableStart = start;
                List<List<String>> rows = new ArrayList<>();
                for (int r = 0; r < t.numRows(); r++) {
                    org.apache.poi.hwpf.usermodel.TableRow tr = t.getRow(r);
                    List<String> cells = new ArrayList<>();
                    for (int c = 0; c < tr.numCells(); c++) {
                        cells.add(normText(tr.getCell(c).text()));
                    }
                    rows.add(cells);
                }
                // HWPF 取表前标题成本高，标题留空，靠结构识别
                out.add(new RawTable("", rows));
            }
        }
        return out;
    }

    /** 去掉 Word 单元格文本里的控制字符与首尾空白 */
    private static String normText(String s) {
        if (s == null) return "";
        return s.replace("\u0007", "").replace("\r", "").replace("\n", "").trim();
    }

    /**
     * 把一个原始表格映射为压裂点行。
     *
     * <p>支持两种真实表结构：
     * <ol>
     *   <li><b>显式顶底深表</b>：含「段号」+「段顶深」+「段底深」，一行一段；</li>
     *   <li><b>分段 MD 明细表</b>（郑58-5B 地质设计实际格式）：
     *       列为「分段 / 序号 / MD(m) / TVD(m) ...」，同一段占多行，
     *       需要按「分段」分组聚合：段顶深 = 组内首个 MD，段底深 = 组内末个 MD。</li>
     * </ol>
     *
     * <p>取表格中第一个能解析出非空结果的结构，避免把井身/套管等无关表混进来。
     */
    private List<Map<String, Object>> mapStageTable(List<List<String>> rows) {
        List<Map<String, Object>> explicit = mapExplicitStageTable(rows);
        if (!explicit.isEmpty()) return explicit;
        return mapDetailStageTable(rows);
    }

    /** 结构一：一行一段，含显式「段顶深 / 段底深」列 */
    private List<Map<String, Object>> mapExplicitStageTable(List<List<String>> rows) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (rows == null || rows.size() < 2) return out;

        int headerIdx = findHeader(rows, h -> h.contains("顶深") || h.contains("底深"));
        if (headerIdx < 0) return out;

        List<String> header = rows.get(headerIdx);
        int iStage = -1, iTop = -1, iBottom = -1, iCluster = -1;
        for (int j = 0; j < header.size(); j++) {
            String n = squash(header.get(j));
            if (n.isEmpty()) continue;
            if (iStage < 0 && (n.contains("段号") || n.contains("段次") || n.equals("段"))) iStage = j;
            else if (iTop < 0 && (n.contains("顶深") || n.contains("段顶") || n.startsWith("MD顶") || n.contains("起始深度"))) iTop = j;
            else if (iBottom < 0 && (n.contains("底深") || n.contains("段底") || n.startsWith("MD底") || n.contains("终止深度"))) iBottom = j;
            else if (iCluster < 0 && n.contains("分簇")) iCluster = j;
        }
        if (iTop < 0) return out;
        boolean rowIndexAsStage = iStage < 0;

        for (int i = headerIdx + 1; i < rows.size(); i++) {
            List<String> cells = rows.get(i);
            if (cells == null || cells.isEmpty()) continue;
            String joined = String.join("", cells).trim();
            if (joined.isEmpty() || isNoiseRow(joined)) continue;

            Double mdTop = parseNum(cell(cells, iTop));
            if (mdTop == null) continue;
            Double mdBottom = parseNum(cell(cells, iBottom));

            Map<String, Object> map = new LinkedHashMap<>();
            Integer stageNo = rowIndexAsStage ? null : parseIntSafe(cell(cells, iStage));
            map.put("stageNo", stageNo != null ? stageNo : out.size() + 1);
            map.put("mdTop", mdTop);
            if (mdBottom != null) map.put("mdBottom", mdBottom);
            String clusterTxt = cell(cells, iCluster);
            map.put("clustering", clusterTxt.isEmpty() ? Boolean.TRUE : clusterTxt);
            putRawCols(map, cells);
            out.add(map);
        }
        return out;
    }

    /**
     * 结构二：分段明细表（分段 / 序号 / MD ...），按「分段」分组聚合顶底深。
     *
     * <p>例：郑58-5B 地质设计「表5 郑58-5B-3平1井压裂点参数表」
     * <pre>
     * 第1段  1  2126
     * 第1段  2  2103   → 第1段 2126~2103，2 个压裂点 = 2 簇
     * 第2段  3  2048
     * </pre>
     *
     * <p>关键语义：明细表里<b>一行就是一个压裂点（簇）</b>，符合设计文档
     * 「总体依照一段两簇的原则」。所以这里额外输出 {@code clusterTops}
     * （该段每个簇的顶深），下游按簇数建簇，而不是按 MD 区间长度每米切一刀。
     */
    private List<Map<String, Object>> mapDetailStageTable(List<List<String>> rows) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (rows == null || rows.size() < 2) return out;

        int headerIdx = findHeader(rows, h -> h.contains("分段") || h.contains("段号") || h.contains("压裂段"));
        if (headerIdx < 0) return out;

        List<String> header = rows.get(headerIdx);
        int iStage = -1, iMd = -1, iTvd = -1;
        for (int j = 0; j < header.size(); j++) {
            String n = squash(header.get(j));
            if (n.isEmpty()) continue;
            if (iStage < 0 && (n.contains("分段") || n.contains("段号") || n.contains("压裂段"))) iStage = j;
            // TVD 必须比 MD 先判，否则「TVD(m)」会被 startswith("MD") 之类的宽松规则抢走
            if (iTvd < 0 && (n.startsWith("TVD") || n.contains("垂深") || n.contains("垂直深度"))) iTvd = j;
            if (iMd < 0 && (n.equals("MD(m)") || n.startsWith("MD") || n.contains("斜深") || n.contains("井深"))) iMd = j;
        }
        if (iStage < 0 || iMd < 0) return out;

        // 只在调试模式下打印明细原始行（18条数据量小，可默认开启）
        if (log.isDebugEnabled()) {
            StringBuilder raw = new StringBuilder("明细原始行：");
            for (int i = headerIdx + 1; i < rows.size(); i++) {
                raw.append("\n  r").append(i).append("=").append(rows.get(i));
            }
            log.debug(raw.toString());
        }

        // 段号 → 该段全部压裂点 MD（保持原始行序）
        // 注意：文档中除每段第一行外，其余行的「分段」列为空白 → 需要跨行继承段号
        java.util.LinkedHashMap<Integer, List<Double>> points = new java.util.LinkedHashMap<>();
        // 段号 → 该段全部压裂点 TVD（与 points 严格同序；源表没有 TVD 列时为空）
        java.util.LinkedHashMap<Integer, List<Double>> tvds = new java.util.LinkedHashMap<>();
        Integer lastStageNo = null;
        for (int i = headerIdx + 1; i < rows.size(); i++) {
            List<String> cells = rows.get(i);
            if (cells == null || cells.isEmpty()) continue;
            String stageTxt = cell(cells, iStage);
            Double md = parseNum(cell(cells, iMd));
            if (md == null) continue;
            if (isNoiseRow(stageTxt)) continue;

            Integer stageNo = parseIntSafe(stageTxt);
            if (stageNo != null) {
                lastStageNo = stageNo; // 遇到有效段号就更新
            } else if (lastStageNo == null) {
                continue; // 还没有段号且当前格为空 → 跳过
            }
            // stageNo 为 null 但 lastStageNo 有值 → 继承上一个段号（空白格情况）
            Integer key = stageNo != null ? stageNo : lastStageNo;
            points.computeIfAbsent(key, k -> new ArrayList<>()).add(md);
            tvds.computeIfAbsent(key, k -> new ArrayList<>()).add(
                    iTvd >= 0 ? parseNum(cell(cells, iTvd)) : null);
        }
        if (points.isEmpty()) return out;

        for (Map.Entry<Integer, List<Double>> e : points.entrySet()) {
            List<Double> mds = e.getValue();
            double top = mds.get(0), bottom = mds.get(0);
            for (Double md : mds) {
                top = Math.max(top, md);
                bottom = Math.min(bottom, md);
            }
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("stageNo", e.getKey());
            map.put("mdTop", top);
            map.put("mdBottom", bottom);
            // 一行一个压裂点 → 每个压裂点就是一簇
            map.put("clustering", Boolean.TRUE);
            map.put("clusterTops", new ArrayList<Double>(mds));
            // 逐簇垂深：与 clusterTops 同序（同一行明细 = 同一个压裂点 = 同一簇），
            // 源表没有 TVD 列时给空列表，下游按「无垂深」处理。
            List<Double> tvdList = tvds.get(e.getKey());
            List<Double> tvdOut = new ArrayList<>();
            if (tvdList != null) {
                for (Double t : tvdList) tvdOut.add(t);
            }
            map.put("clusterTvds", tvdOut);
            out.add(map);
        }
        log.info("按分段明细表聚合：{} 段，明细行数={}，TVD列={}", out.size(),
                rows.size() - headerIdx - 1, iTvd >= 0 ? "有" : "无");
        if (log.isDebugEnabled() || out.size() <= 12) {
            StringBuilder sb = new StringBuilder("明细聚合结果：");
            for (Map<String, Object> m : out) {
                sb.append("\n  段").append(m.get("stageNo"))
                        .append(" top=").append(m.get("mdTop"))
                        .append(" bottom=").append(m.get("mdBottom"))
                        .append(" clusters=").append(m.get("clusterTops"))
                        .append(" tvds=").append(m.get("clusterTvds"));
            }
            log.info(sb.toString());
        }
        return out;
    }

    /** 在前 6 行里找满足条件的表头行 */
    private int findHeader(List<List<String>> rows, java.util.function.Predicate<String> test) {
        int limit = Math.min(6, rows.size());
        for (int i = 0; i < limit; i++) {
            List<String> r = rows.get(i);
            if (r == null || r.isEmpty()) continue;
            String joined = squash(String.join("", r));
            if (joined.isEmpty()) continue;
            if (test.test(joined)) return i;
        }
        return -1;
    }

    /** 去掉所有空白字符，便于表头关键字匹配 */
    private static String squash(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\s\\u00a0]", "");
    }

    /** 合计 / 小计 / 重复表头等噪声行 */
    private static boolean isNoiseRow(String joined) {
        return joined.contains("合计") || joined.contains("小计")
                || joined.contains("总计") || joined.contains("段号")
                || joined.contains("分段") && joined.contains("序号");
    }

    private static void putRawCols(Map<String, Object> map, List<String> cells) {
        for (int j = 0; j < cells.size(); j++) {
            map.put("col" + j, cells.get(j));
        }
    }

    private static String cell(List<String> cells, int idx) {
        if (idx < 0 || idx >= cells.size()) return "";
        String v = cells.get(idx);
        return v == null ? "" : v.trim();
    }

    private static Integer parseIntSafe(String s) {
        if (s == null || s.isEmpty()) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)").matcher(s);
        return m.find() ? Integer.valueOf(m.group(1)) : null;
    }

    private static Double parseNum(String s) {
        if (s == null || s.isEmpty()) return null;
        String cleaned = s.replaceAll("[^0-9.\\-]", "");
        if (cleaned.isEmpty() || cleaned.equals("-") || cleaned.equals(".")) return null;
        try {
            return Double.valueOf(cleaned);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 解析辅助曲线文件数组。
     *
     * <p>约定下标：0=MSE, 1=套管接箍, 2=全烃, 3=伽马（null 表示未上传）
     *
     * @param warnings 解析失败的说明会追加到该列表，前端展示给用户
     */
    private ClusterCurveData parseCurveFiles(MultipartFile[] curveFiles, ProgressCallback progress,
                                             List<String> warnings) {
        ClusterCurveData merged = new ClusterCurveData();
        if (curveFiles == null) return merged;

        String[] labels = {"MSE曲线", "套管接箍", "全烃值", "伽马曲线"};
        for (int i = 0; i < curveFiles.length && i < 4; i++) {
            MultipartFile file = curveFiles[i];
            if (file == null || file.isEmpty()) continue;
            try (InputStream in = file.getInputStream()) {
                ClusterCurveData part = curveDataParser.parse(in, file.getOriginalFilename());
                int before = countPoints(merged);
                if (part != null) {
                    if (i == 0) merged.getMseCurve().addAll(part.getMseCurve());
                    if (i == 1) {
                        /*
                         * ⚠️ 必须走 addCollar 逐条写入，不能 merged.getCasingCollars().addAll(...)。
                         * casingCollarDepths 是 casingCollars 的派生视图，addAll 绕过 addCollar
                         * 会导致两个集合同步断裂 —— 而 /curves 接口下发的正是
                         * getCasingCollarDepths()，前端和避让逻辑读到的都是它。
                         * 表现：解析器日志明明「合并后 接箍=261 条」，接口却返回 0 条，
                         * 且不报任何错。
                         */
                        for (com.scyy.report.engine.model.perforation.CasingCollar c : part.getCasingCollars()) {
                            merged.addCollar(c);
                        }
                    }
                    if (i == 2) merged.getTotalHydrocarbon().addAll(part.getTotalHydrocarbon());
                    if (i == 3) merged.getGammaCurve().addAll(part.getGammaCurve());
                    // AC 曲线若不在专用文件里，也尝试合并（按列名识别，与下标无关）
                    if (!part.getAcCurve().isEmpty() && merged.getAcCurve().isEmpty()) {
                        merged.getAcCurve().addAll(part.getAcCurve());
                    }
                    // 钻井参数曲线（pressure_mse / 地层应力 / 钻速 / 钻压 / 转速 / 井斜）：
                    // 这几列与 MSE 同源于「机械比能数据表」，不是各自独立的文件，
                    // 所以不按 i 判断，哪个文件解析出来了就合并哪个。
                    // ⚠️ 这里曾经漏掉过：解析器已经正确识别出这 6 列，但 merge 只拷贝了
                    //    上面 4 条旧曲线，导致接口返回的 curves 里这 6 个键恒为空数组。
                    if (!part.getPressureMseCurve().isEmpty() && merged.getPressureMseCurve().isEmpty()) {
                        merged.getPressureMseCurve().addAll(part.getPressureMseCurve());
                    }
                    if (!part.getStressCurve().isEmpty() && merged.getStressCurve().isEmpty()) {
                        merged.getStressCurve().addAll(part.getStressCurve());
                    }
                    if (!part.getRopCurve().isEmpty() && merged.getRopCurve().isEmpty()) {
                        merged.getRopCurve().addAll(part.getRopCurve());
                    }
                    if (!part.getWobCurve().isEmpty() && merged.getWobCurve().isEmpty()) {
                        merged.getWobCurve().addAll(part.getWobCurve());
                    }
                    if (!part.getRpmCurve().isEmpty() && merged.getRpmCurve().isEmpty()) {
                        merged.getRpmCurve().addAll(part.getRpmCurve());
                    }
                    if (!part.getInclinationCurve().isEmpty() && merged.getInclinationCurve().isEmpty()) {
                        merged.getInclinationCurve().addAll(part.getInclinationCurve());
                    }
                }
                if (countPoints(merged) == before) {
                    warnings.add(labels[i] + "（" + file.getOriginalFilename() + "）未识别到有效数据，请检查列名是否包含「深度/MD」「MSE」「伽马/GR」「时差/AC」「接箍」等关键字");
                }
                if (progress != null) {
                    Map<String, Object> p = new LinkedHashMap<>();
                    p.put("status", "parsing");
                    p.put("file", labels[i]);
                    p.put("progress", 30 + i * 3);
                    progress.emit("curve", p);
                }
            } catch (Exception e) {
                log.warn("解析辅助文件失败 {}: {}", labels[i], e.getMessage());
                warnings.add(labels[i] + "（" + file.getOriginalFilename() + "）解析失败：" + e.getMessage());
            }
        }
        return merged;
    }

    /**
     * 仅解析辅助曲线文件（不生成方案表）。
     *
     * <p>为什么需要单独一个入口：结构化表（COMM_WB_POR_ROW / COMM_WB_POR_IDX）
     * 只存数值列，不存曲线。用户隔天再进页面时，两张表可以从库里回填，
     * 但「煤岩破碎指数图」需要 MSE/全烃 等几千个采样点才能画 ——
     * 这些点不适合入库，只能回来重新解析一次附件。
     *
     * @param curveFiles 下标 0=MSE, 1=套管接箍, 2=全烃, 3=伽马
     */
    public ClusterCurveData parseCurvesOnly(MultipartFile[] curveFiles, List<String> warnings) {
        return parseCurveFiles(curveFiles, null, warnings == null ? new ArrayList<>() : warnings);
    }

    /** 统计曲线数据点总数，用于判断某个文件是否真的解析出了数据 */
    private static int countPoints(ClusterCurveData d) {
        if (d == null) return 0;
        return d.getMseCurve().size() + d.getTotalHydrocarbon().size()
                + d.getGammaCurve().size() + d.getAcCurve().size()
                + d.getCasingCollarDepths().size();
    }

    /* ============================================================
     *  进度工具
     * ============================================================ */

    private static void curve(ProgressCallback progress, String status, String stage, int prog) {
        if (progress == null) return;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", status);
        payload.put("stage", stage);
        payload.put("progress", prog);
        progress.emit("curve", payload);
    }

    private static String friendlyError(Exception e, String context) {
        if (e == null) return context;
        String msg = e.getMessage();
        if (msg == null || msg.isEmpty()) msg = e.getClass().getSimpleName();
        return context + ": " + msg;
    }

    /**
     * 无源文档时的模拟数据兜底。
     *
     * <p>生成 5 段典型水平井射孔段簇，深度区间模拟郑58-5B 井组。
     */
    private List<Map<String, Object>> buildMockSourceData() {
        List<Map<String, Object>> data = new ArrayList<>();
        // 模拟 5 段压裂，每段分 3~4 簇
        int stageNo = 1;
        for (int i = 0; i < 5; i++) {
            double mdTop = 2100 - i * 100; // 2100 → 1700
            double mdBottom = mdTop - 80;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("stageNo", stageNo++);
            row.put("mdTop", mdTop);
            row.put("mdBottom", mdBottom);
            row.put("clustering", true);
            data.add(row);
        }
        return data;
    }
}
