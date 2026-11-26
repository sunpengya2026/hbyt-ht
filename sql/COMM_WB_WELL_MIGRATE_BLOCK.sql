-- ================================================================
-- 迁移现有 WELL_BLOCK 文本到 WELL_BLOCK_CODE_ID
-- 逻辑：用 WELL_BLOCK 文本匹配 COMM_CODING_SORT_DETAIL.CODING_NAME
--       精确匹配（只匹配末级 END_IF=1 的记录，避免歧义）
-- ================================================================

-- 1. 先看看现有 WELL_BLOCK 的值分布（参考）
-- SELECT WELL_BLOCK, COUNT(*) FROM COMM_WB_WELL
--   WHERE BSFLAG = '0' AND WELL_BLOCK IS NOT NULL AND WELL_BLOCK <> ' '
--   GROUP BY WELL_BLOCK ORDER BY COUNT(*) DESC;

-- 2. 执行迁移（精确匹配）
UPDATE COMM_WB_WELL w
SET w.WELL_BLOCK_CODE_ID = (
    SELECT c.CODING_CODE_ID
    FROM COMM_CODING_SORT_DETAIL c
    WHERE c.BSFLAG = '0'
      AND c.END_IF = '1'
      AND c.CODING_NAME = w.WELL_BLOCK
      AND ROWNUM = 1
)
WHERE w.BSFLAG = '0'
  AND w.WELL_BLOCK IS NOT NULL
  AND w.WELL_BLOCK <> ' '
  AND w.WELL_BLOCK_CODE_ID IS NULL;

-- 3. 验证迁移结果
-- SELECT WELL_BLOCK, WELL_BLOCK_CODE_ID, COUNT(*)
-- FROM COMM_WB_WELL
-- WHERE BSFLAG = '0' AND WELL_BLOCK IS NOT NULL
-- GROUP BY WELL_BLOCK, WELL_BLOCK_CODE_ID;
