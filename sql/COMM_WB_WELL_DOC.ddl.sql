-- =====================================================================
-- 工作台文档表 COMM_WB_WELL_DOC
--
-- 作用：把「工作台井号」与「文档中心文件」关联起来。
--   COMM_WB_WELL.WB_WELL_ID   ←  DOC.WB_WELL_ID
--   COMM_FILE_INDEX.FILE_ID   ←  DOC.FILE_ID
--
-- 说明：
--   1. 文件二进制与元信息（文件名/大小/存储路径）由文档中心负责，
--      本地索引统一落在 COMM_FILE_INDEX；本表只存业务归属与展示属性。
--   2. 文档类型 DOC_TYPE 用编码区分：
--        GEOLOGICAL_DESIGN  压裂地质设计
--        ENGINEERING_DESIGN 压裂工程设计
--        DESIGN_TEMPLATE    设计模板（含批注）
--        GENERATED_REPORT   系统生成文档
--        OTHER              其他资料
--   3. 删除一律逻辑删除（BSFLAG=1），不物理删行。
--
-- 目标库：达梦 DM8（Oracle 兼容语法）。执行前请确认当前 schema 为 EISC。
-- =====================================================================

CREATE TABLE COMM_WB_WELL_DOC (
    DOC_ID          VARCHAR2(64)   NOT NULL,
    WB_WELL_ID      VARCHAR2(64),
    WELL_NAME       NVARCHAR2(128),
    FILE_ID         VARCHAR2(64),
    FILE_NAME       NVARCHAR2(512),
    FILE_EXT        VARCHAR2(16),
    FILE_SIZE       NUMBER(14, 0),
    CONTENT_TYPE    VARCHAR2(128),
    DOC_TYPE        VARCHAR2(32)   DEFAULT 'OTHER',
    DOC_SOURCE      VARCHAR2(32)   DEFAULT 'MANUAL',
    VERSION_NO      NUMBER(4, 0)   DEFAULT 1,
    IS_CURRENT      CHAR(1)        DEFAULT '1',
    PARENT_DIR_CODE VARCHAR2(64),
    GEN_TASK_ID     VARCHAR2(64),
    UPLOAD_STATUS   VARCHAR2(16)   DEFAULT 'SUCCESS',
    PREVIEW_STATUS  VARCHAR2(16)   DEFAULT 'NONE',
    PREVIEW_FILE_ID VARCHAR2(64),
    SORT_NO         NUMBER(6, 0)   DEFAULT 0,
    REMARK          VARCHAR2(1000),
    BSFLAG          CHAR(1)        DEFAULT '0',
    CREATE_USER     VARCHAR2(64),
    UPDATE_USER     VARCHAR2(64),
    CREATE_DATE     TIMESTAMP      DEFAULT SYSDATE,
    UPDATE_DATE     TIMESTAMP      DEFAULT SYSDATE,
    CONSTRAINT PK_COMM_WB_WELL_DOC PRIMARY KEY (DOC_ID)
);

COMMENT ON TABLE  COMM_WB_WELL_DOC                 IS '工作台-井文档关联表';
COMMENT ON COLUMN COMM_WB_WELL_DOC.DOC_ID          IS '文档记录ID';
COMMENT ON COLUMN COMM_WB_WELL_DOC.WB_WELL_ID      IS '工作台井号ID，关联 COMM_WB_WELL.WB_WELL_ID';
COMMENT ON COLUMN COMM_WB_WELL_DOC.WELL_NAME       IS '井号名称（冗余，便于按井名检索）';
COMMENT ON COLUMN COMM_WB_WELL_DOC.FILE_ID         IS '文档中心文件ID，关联 COMM_FILE_INDEX.FILE_ID';
COMMENT ON COLUMN COMM_WB_WELL_DOC.FILE_NAME       IS '文件名称';
COMMENT ON COLUMN COMM_WB_WELL_DOC.FILE_EXT        IS '文件扩展名（小写，不含点）';
COMMENT ON COLUMN COMM_WB_WELL_DOC.FILE_SIZE       IS '文件大小，单位 byte';
COMMENT ON COLUMN COMM_WB_WELL_DOC.CONTENT_TYPE    IS 'MIME 类型';
COMMENT ON COLUMN COMM_WB_WELL_DOC.DOC_TYPE        IS '文档类型编码：GEOLOGICAL_DESIGN/ENGINEERING_DESIGN/DESIGN_TEMPLATE/GENERATED_REPORT/OTHER';
COMMENT ON COLUMN COMM_WB_WELL_DOC.DOC_SOURCE      IS '来源：MANUAL 手工上传 / GENERATED 系统生成 / MIGRATED 迁移导入';
COMMENT ON COLUMN COMM_WB_WELL_DOC.VERSION_NO      IS '同一井同一类型的版本号';
COMMENT ON COLUMN COMM_WB_WELL_DOC.IS_CURRENT      IS '是否当前版本：1 是，0 否';
COMMENT ON COLUMN COMM_WB_WELL_DOC.PARENT_DIR_CODE IS '文档中心目录编号';
COMMENT ON COLUMN COMM_WB_WELL_DOC.GEN_TASK_ID     IS '生成任务ID（系统生成文档时记录，便于溯源）';
COMMENT ON COLUMN COMM_WB_WELL_DOC.UPLOAD_STATUS   IS '上传状态：SUCCESS/FAILED/PENDING';
COMMENT ON COLUMN COMM_WB_WELL_DOC.PREVIEW_STATUS  IS '预览状态：NONE/PENDING/READY/FAILED';
COMMENT ON COLUMN COMM_WB_WELL_DOC.PREVIEW_FILE_ID IS '预览用 PDF 的文档中心文件ID';
COMMENT ON COLUMN COMM_WB_WELL_DOC.SORT_NO         IS '排序号';
COMMENT ON COLUMN COMM_WB_WELL_DOC.REMARK          IS '备注';
COMMENT ON COLUMN COMM_WB_WELL_DOC.BSFLAG          IS '行状态：0 有效，1 逻辑删除';
COMMENT ON COLUMN COMM_WB_WELL_DOC.CREATE_USER     IS '创建者';
COMMENT ON COLUMN COMM_WB_WELL_DOC.UPDATE_USER     IS '修改者';
COMMENT ON COLUMN COMM_WB_WELL_DOC.CREATE_DATE     IS '创建时间';
COMMENT ON COLUMN COMM_WB_WELL_DOC.UPDATE_DATE     IS '修改时间';

-- 常用查询索引
CREATE INDEX IDX_WB_WELL_DOC_WELL ON COMM_WB_WELL_DOC (WB_WELL_ID, BSFLAG);
CREATE INDEX IDX_WB_WELL_DOC_FILE ON COMM_WB_WELL_DOC (FILE_ID);
CREATE INDEX IDX_WB_WELL_DOC_TYPE ON COMM_WB_WELL_DOC (DOC_TYPE, BSFLAG);
CREATE INDEX IDX_WB_WELL_DOC_NAME ON COMM_WB_WELL_DOC (WELL_NAME);

-- 版本互斥不建部分唯一索引（达梦对带 WHERE 的唯一索引支持有限），
-- 改由应用层保证：同一井同一类型上传新版本时，先把旧的 IS_CURRENT 置 0，
-- 事务内完成，读取时以 IS_CURRENT='1' 取当前版本。

-- =====================================================================
-- 可选：若希望「井删除时文档一并失效」，可在应用层处理（推荐），
-- 不建议建物理外键：COMM_FILE_INDEX 由文件服务共享，跨服务外键会增加运维耦合。
-- =====================================================================
