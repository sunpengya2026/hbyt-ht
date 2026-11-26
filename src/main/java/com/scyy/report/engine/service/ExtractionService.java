package com.scyy.report.engine.service;

import com.scyy.report.engine.model.ExtractionResult;
import com.scyy.report.engine.model.KnowledgeBase;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import javax.annotation.PostConstruct;
import java.util.*;

/**
 * 智能提取服务
 */
@Slf4j
@Service
public class ExtractionService {

    /**
     * 模拟知识库数据
     */
    private final Map<String, KnowledgeBase> knowledgeBaseMap = new HashMap<>();

    @PostConstruct
    public void init() {
        // 压裂工艺知识库
        KnowledgeBase kb1 = new KnowledgeBase();
        kb1.setKbId("fracturing");
        kb1.setName("压裂工艺知识库");
        kb1.setDescription("包含各类压裂工艺标准、操作规程、技术规范");
        kb1.setIcon("book");
        kb1.setDocumentCount(156);
        kb1.setType("standard");
        knowledgeBaseMap.put(kb1.getKbId(), kb1);

        // 煤层气开发技术库
        KnowledgeBase kb2 = new KnowledgeBase();
        kb2.setKbId("cbm");
        kb2.setName("煤层气开发技术库");
        kb2.setDescription("煤层气开发相关技术文献、案例分析");
        kb2.setIcon("flask");
        kb2.setDocumentCount(89);
        kb2.setType("technical");
        knowledgeBaseMap.put(kb2.getKbId(), kb2);

        // 历史压裂文档库
        KnowledgeBase kb3 = new KnowledgeBase();
        kb3.setKbId("history");
        kb3.setName("历史压裂文档库");
        kb3.setDescription("邻井压裂工程设计文档、历史数据");
        kb3.setIcon("file-alt");
        kb3.setDocumentCount(234);
        kb3.setType("history");
        knowledgeBaseMap.put(kb3.getKbId(), kb3);

        // 设备参数数据库
        KnowledgeBase kb4 = new KnowledgeBase();
        kb4.setKbId("equipment");
        kb4.setName("设备参数数据库");
        kb4.setDescription("压裂设备参数、材料性能参数");
        kb4.setIcon("cogs");
        kb4.setDocumentCount(67);
        kb4.setType("equipment");
        knowledgeBaseMap.put(kb4.getKbId(), kb4);

        log.info("知识库服务初始化完成，共 {} 个知识库", knowledgeBaseMap.size());
    }

    /**
     * 获取所有知识库
     */
    public List<KnowledgeBase> listKnowledgeBases() {
        return new ArrayList<>(knowledgeBaseMap.values());
    }

    /**
     * 从知识库提取数据
     *
     * @param kbId   知识库ID
     * @param wellId 井ID
     * @return 提取结果列表
     */
    public List<ExtractionResult> extractFromKnowledgeBase(String kbId, String wellId) {
        log.info("从知识库 {} 提取井 {} 的数据", kbId, wellId);
        List<ExtractionResult> results = new ArrayList<>();

        KnowledgeBase kb = knowledgeBaseMap.get(kbId);
        if (kb == null) {
            log.warn("知识库 {} 不存在", kbId);
            return results;
        }

        // 根据知识库类型返回不同的模拟数据
        switch (kbId) {
            case "fracturing":
                results.add(new ExtractionResult("压裂液类型", "滑溜水+冻胶混合体系", "知识库", "tag-std", 0.92, System.currentTimeMillis()));
                results.add(new ExtractionResult("施工工艺", "全程固井滑溜水压裂", "知识库", "tag-std", 0.90, System.currentTimeMillis()));
                break;
            case "history":
                results.add(new ExtractionResult("邻井名称", "马平4井", "历史压裂文档库", "tag-source", 0.95, System.currentTimeMillis()));
                results.add(new ExtractionResult("邻井压裂段数", "5段", "历史压裂文档库", "tag-source", 0.93, System.currentTimeMillis()));
                results.add(new ExtractionResult("邻井入井液量", "1650m³", "历史压裂文档库", "tag-source", 0.88, System.currentTimeMillis()));
                break;
            case "cbm":
                results.add(new ExtractionResult("煤层厚度", "5.2m", "煤层气开发技术库", "tag-std", 0.91, System.currentTimeMillis()));
                results.add(new ExtractionResult("渗透率", "0.35mD", "煤层气开发技术库", "tag-std", 0.89, System.currentTimeMillis()));
                break;
            case "equipment":
                results.add(new ExtractionResult("压裂车最大排量", "16m³/min", "设备参数数据库", "tag-std", 0.99, System.currentTimeMillis()));
                results.add(new ExtractionResult("混砂车最大排量", "20m³/min", "设备参数数据库", "tag-std", 0.99, System.currentTimeMillis()));
                break;
        }

        log.info("从知识库 {} 提取到 {} 条数据", kbId, results.size());
        return results;
    }

    /**
     * 从文件提取数据
     *
     * @param file   上传的文件
     * @param wellId 井ID
     * @return 提取结果列表
     */
    public List<ExtractionResult> extractFromFile(MultipartFile file, String wellId) {
        log.info("从文件 {} 提取井 {} 的数据", file.getOriginalFilename(), wellId);
        List<ExtractionResult> results = new ArrayList<>();

        String filename = file.getOriginalFilename();
        if (filename == null) {
            return results;
        }

        String extension = filename.substring(filename.lastIndexOf(".") + 1).toLowerCase();

        // 根据文件类型返回不同的模拟数据
        if (extension.equals("docx") || extension.equals("doc")) {
            results.add(new ExtractionResult("目的层", "P1s 3#煤层", "上传文档", "tag-source", 0.95, System.currentTimeMillis()));
            results.add(new ExtractionResult("煤层顶板深度", "1538m", "上传文档", "tag-source", 0.92, System.currentTimeMillis()));
            results.add(new ExtractionResult("煤层底板深度", "1562m", "上传文档", "tag-source", 0.92, System.currentTimeMillis()));
        } else if (extension.equals("pdf")) {
            results.add(new ExtractionResult("完钻井深", "2027.00m", "PDF文档", "tag-source", 0.98, System.currentTimeMillis()));
            results.add(new ExtractionResult("水平段长度", "489m", "PDF文档", "tag-source", 0.96, System.currentTimeMillis()));
        } else if (extension.equals("png") || extension.equals("jpg") || extension.equals("jpeg")) {
            results.add(new ExtractionResult("压裂曲线峰值", "52MPa", "图片识别", "tag-calc", 0.85, System.currentTimeMillis()));
            results.add(new ExtractionResult("施工时间", "85min", "图片识别", "tag-calc", 0.82, System.currentTimeMillis()));
        }

        log.info("从文件 {} 提取到 {} 条数据", filename, results.size());
        return results;
    }
}
