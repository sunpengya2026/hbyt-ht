package com.scyy.report.engine.model;

import lombok.Data;
import java.util.Date;
import java.util.List;

/**
 * 执行记录实体
 */
@Data
public class ExecutionRecord {

    private Long id;

    /**
     * 执行会话ID
     */
    private String sessionId;

    /**
     * 关联的报告ID
     */
    private Long reportId;

    /**
     * 关联的定时任务ID（如果有）
     */
    private Long scheduleId;

    /**
     * 触发类型: manual, scheduled
     */
    private String triggerType;

    /**
     * 执行状态: pending, running, completed, failed
     */
    private String status;

    /**
     * 执行快照（content_json 深拷贝）
     */
    private String contentSnapshot;

    /**
     * 执行进度（百分比）
     */
    private Integer progress;

    /**
     * 成功节点数
     */
    private Integer successCount;

    /**
     * 失败节点数
     */
    private Integer failureCount;

    /**
     * 开始时间
     */
    private Date startTime;

    /**
     * 结束时间
     */
    private Date endTime;

    /**
     * 总耗时（毫秒）
     */
    private Long totalTime;

    /**
     * 执行人
     */
    private Long executorId;

    /**
     * 创建时间
     */
    private Date createTime;

    /**
     * 执行节点详情
     */
    private List<ExecutionNodeDetail> nodeDetails;

    /**
     * 节点执行详情
     */
    @Data
    public static class ExecutionNodeDetail {
        private Long nodeId;
        private String nodeName;
        private String status;
        private String result;
        private List<AgentMessage> agentMessages;
        private Long startTime;
        private Long endTime;
        private Long executionTime;
        private String errorMessage;
    }

    /**
     * Agent 消息
     */
    @Data
    public static class AgentMessage {
        private String type;      // ai, tool, tool_result
        private String content;
        private String toolName;
        private String toolInput;
        private String toolOutput;
        private Date timestamp;
    }
}
