-- ================================================================
-- COMM_WB_WELL 字段扩展
-- 1. WELL_BLOCK_CODE_ID   区块编码 ID，关联 COMM_CODING_SORT_DETAIL.CODING_CODE_ID
-- 2. PERFORATION_METHOD   射孔方式：全程固井 / 半程固井 / 滑套压裂
-- ================================================================

-- 新增字段（允许重复执行，已存在则跳过）
ALTER TABLE COMM_WB_WELL ADD WELL_BLOCK_CODE_ID VARCHAR2(64);
COMMENT ON COLUMN COMM_WB_WELL.WELL_BLOCK_CODE_ID IS '区块编码 ID，关联 COMM_CODING_SORT_DETAIL.CODING_CODE_ID';

ALTER TABLE COMM_WB_WELL ADD PERFORATION_METHOD VARCHAR2(32);
COMMENT ON COLUMN COMM_WB_WELL.PERFORATION_METHOD IS '射孔方式：全程固井 / 半程固井 / 滑套压裂';
