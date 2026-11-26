-- ============================================================
--  泵注程序结构化表 DDL（达梦 DM8 / schema EISC）
--
--  设计要点：
--   1. 一段 = 一张泵注表，COMM_WB_PUMP_ROW 按 STAGE_NO 分组存明细行
--   2. 「引用段」不存明细行 —— STAGE_NO=7 且 REF_STAGE_NO=2 时，
--      COMM_WB_PUMP_ROW 里没有 STAGE_NO=7 的记录；
--      第 7 段只有 PLUG_DEPTH（自己的桥塞深度）存在 STAGE_JSON 里
--   3. STAGE_JSON 存段级元信息：[{stageNo, refStageNo, plugDepth, startDepth, endDepth}]
--      引用段没有明细行，靠这段 JSON 才能还原出「第 7 段 = 同第 2 段 + 桥塞 1340m」
--   4. 明细行只存三要素（FLUID/RATIO/RATE）+ 展示列（STAGE_NAME/NOTE/PROPPANT），
--      砂浓度/砂量/砂液量/时间/累积砂量全部由公式现算，避免公式改版后与存量数据打架
--
--  版本约定与 COMM_WB_POR_TABLE 一致：同井保存 VERSION_NO + 1，
--  上一版 IS_CURRENT 置 '0'，删除一律逻辑删除（BSFLAG='1'）。
-- ============================================================

-- ---------- 表头：一版一条 ----------
CREATE TABLE COMM_WB_PUMP_TABLE (
  TABLE_ID      VARCHAR(64)    NOT NULL,
  WB_WELL_ID    VARCHAR(64)    NOT NULL,
  WELL_NAME     VARCHAR(200),
  VERSION_NO    INT            DEFAULT 1,
  IS_CURRENT    CHAR(1)        DEFAULT '1',
  STAGE_COUNT   INT            DEFAULT 0,
  ROW_COUNT     INT            DEFAULT 0,
  MAX_RATE      DOUBLE,
  MAX_RATIO     DOUBLE,
  PAD_FLUID     DOUBLE,
  CARRY_FLUID   DOUBLE,
  PROPPANT      VARCHAR(200),
  SOURCE_TYPE   VARCHAR(32)    DEFAULT 'FORMULA',
  STAGE_JSON    CLOB,
  REMARK        VARCHAR(1000),
  BSFLAG        CHAR(1)        DEFAULT '0',
  CREATE_USER   VARCHAR(64),
  CREATE_DATE   TIMESTAMP,
  UPDATE_DATE   TIMESTAMP,
  CONSTRAINT PK_COMM_WB_PUMP_TABLE PRIMARY KEY (TABLE_ID)
);

COMMENT ON TABLE  COMM_WB_PUMP_TABLE IS '泵注程序表(表头，一版一条)';
COMMENT ON COLUMN COMM_WB_PUMP_TABLE.WB_WELL_ID   IS '工作台井号ID';
COMMENT ON COLUMN COMM_WB_PUMP_TABLE.VERSION_NO   IS '版本号(同井递增)';
COMMENT ON COLUMN COMM_WB_PUMP_TABLE.IS_CURRENT   IS '是否当前版本 1是0否';
COMMENT ON COLUMN COMM_WB_PUMP_TABLE.STAGE_COUNT  IS '段数(一段一张泵注表)';
COMMENT ON COLUMN COMM_WB_PUMP_TABLE.ROW_COUNT    IS '明细行数(不含引用段，引用段本就不存行)';
COMMENT ON COLUMN COMM_WB_PUMP_TABLE.SOURCE_TYPE  IS '数据来源 FORMULA公式派生/UPLOAD上传还原';
COMMENT ON COLUMN COMM_WB_PUMP_TABLE.STAGE_JSON   IS '段级元信息[{stageNo,refStageNo,plugDepth,startDepth,endDepth}]';
COMMENT ON COLUMN COMM_WB_PUMP_TABLE.BSFLAG       IS '删除标记 0正常1删除';

CREATE INDEX IDX_PUMP_TABLE_WELL ON COMM_WB_PUMP_TABLE (WB_WELL_ID, IS_CURRENT, BSFLAG);

-- ---------- 明细：一行一条（引用段没有行） ----------
CREATE TABLE COMM_WB_PUMP_ROW (
  ROW_ID        VARCHAR(64)    NOT NULL,
  TABLE_ID      VARCHAR(64)    NOT NULL,
  STAGE_NO      INT,
  ROW_NO        INT,
  STAGE_NAME    VARCHAR(64),
  STAGE_GROUP   VARCHAR(32),
  FLUID         DOUBLE,
  RATIO         DOUBLE,
  RATE          DOUBLE,
  NOTE          VARCHAR(200),
  PROPPANT      VARCHAR(200),
  PLUG_DEPTH    DOUBLE,
  REF_STAGE_NO  INT,
  BSFLAG        CHAR(1)        DEFAULT '0',
  CREATE_USER   VARCHAR(64),
  CREATE_DATE   TIMESTAMP,
  CONSTRAINT PK_COMM_WB_PUMP_ROW PRIMARY KEY (ROW_ID)
);

COMMENT ON TABLE  COMM_WB_PUMP_ROW IS '泵注程序表明细(一行一条，引用段无行)';
COMMENT ON COLUMN COMM_WB_PUMP_ROW.STAGE_NO     IS '段号';
COMMENT ON COLUMN COMM_WB_PUMP_ROW.ROW_NO       IS '段内行号';
COMMENT ON COLUMN COMM_WB_PUMP_ROW.STAGE_NAME   IS '阶段名(泵送桥塞/送球液/前置液/携砂液/顶替液)';
COMMENT ON COLUMN COMM_WB_PUMP_ROW.STAGE_GROUP  IS '阶段组 PLUG/BALL/PAD/CARRY/FLUSH';
COMMENT ON COLUMN COMM_WB_PUMP_ROW.FLUID        IS '净液量 m3';
COMMENT ON COLUMN COMM_WB_PUMP_ROW.RATIO        IS '砂比 %';
COMMENT ON COLUMN COMM_WB_PUMP_ROW.RATE         IS '排量 m3/min';
COMMENT ON COLUMN COMM_WB_PUMP_ROW.PLUG_DEPTH   IS '本段桥塞深度 m(顶替液按它算)';
COMMENT ON COLUMN COMM_WB_PUMP_ROW.REF_STAGE_NO IS '引用段号(非空=本段泵注程序同第N段)';

CREATE INDEX IDX_PUMP_ROW_TABLE ON COMM_WB_PUMP_ROW (TABLE_ID, STAGE_NO, ROW_NO);

-- ============================================================
--  变更说明：分段射孔方案表补「段级封隔器位置」
--
--  PACKER_POS 这一列本来就有（COMM_WB_POR_ROW 上，之前只给 CRUSH_IDX 行写值），
--  本次开始 SEG_PLAN 行也写值 —— 泵注程序要靠它取「桥塞位置 = 封隔器位置」。
--  不需要改表结构，但**已有数据是 NULL**，需要在射孔页重新点一次「保存」才会补上。
-- ============================================================
