package com.scyy.report.engine.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 文档中心（数据湖 FSS）对接配置。
 *
 * <p>配置前缀固定为 {@code doc-center}，字段名与文档中心/参考服务一致：
 * <pre>
 * doc-center:
 *   host: http://zt.prd.hbyt.petrochina     # 文档中心地址
 *   client_id: 356ffa40-...                 # 应用 ID
 *   client_secret: 9fdcbb84-...             # 应用密钥
 *   parentDirCode: ttae4mywityq4addno7ltaz2 # 上传目标文件夹
 * </pre>
 *
 * <p><b>mock 模式</b>：{@code mock=true} 时不访问网络，文件落到
 * {@code ${doc-center.local-store-dir}}，用于内网不可达时的本地联调；
 * 生产环境务必设为 false。
 */
@Data
@Component
@ConfigurationProperties(prefix = "doc-center")
public class DocCenterProperties {

    /** 文档中心地址，如 http://zt.prd.hbyt.petrochina */
    private String host;

    /** 应用 ID */
    private String clientId;

    /** 应用密钥 */
    private String clientSecret;

    /** 上传目标文件夹编号 */
    private String parentDirCode;

    /** 数据区域标识（S3 上传配置参数） */
    private String dataRegion = "ZB";

    /** OAuth 取 token 路径 */
    private String oauthPath = "/uaa/oauth/token";

    /** 获取 S3 上传配置路径 */
    private String uploadConfigPath = "/sys/file/s3/uploadConfig.json";

    /** 生成文件索引路径 */
    private String uploadPath = "/sys/file/_upload.json";

    /** 下载文件路径前缀 */
    private String downloadPath = "/sys/file/";

    /** 删除文件路径 */
    private String deletePath = "/sys/file/_delete";

    /** 连接超时（毫秒） */
    private int connectTimeout = 5000;

    /** 读超时（毫秒） */
    private int readTimeout = 60000;

    /**
     * 存储模式：{@code remote} / {@code local} / {@code auto}（默认）。
     *
     * <p>这是「线上用文档中心、本地用本地文件」的显式开关，优先级最高（除非
     * {@code storage-mode-by-profile=true} 且命中 profile 规则）。
     * <ul>
     *   <li>{@code remote}：只用文档中心，失败即如实报错，绝不落本地；</li>
     *   <li>{@code local}：只用本地磁盘（等价于旧 {@code mock=true}），不访问网络；</li>
     *   <li>{@code auto}：按运行时环境自动判断 —— 见 {@link #effectiveLocalMode(boolean, boolean)}。</li>
     * </ul>
     */
    private String storageMode = "auto";

    /**
     * 是否允许「按 profile 自动切换存储模式」，默认 {@code true}。
     *
     * <p>打开后，即使 {@code storage-mode} 写的是 {@code auto}，
     * 也会先看活跃 profile：含 {@code prod}/{@code production} → 强制 remote；
     * 含 {@code local}/{@code dev} → 强制 local。
     *
     * <p>生产环境请保持 {@code true}，这样即便有人误把 storage-mode 改成 local，
     * 只要 profile 是 prod 也会被拉回 remote。若要彻底锁死，把此项设为 false
     * 并把 storage-mode 设为 remote。
     */
    private boolean storageModeByProfile = true;

    /**
     * 判定为「本地开发环境」的 profile 名（逗号分隔）。
     *
     * <p>命中则强制走本地磁盘。默认覆盖 IDEA 默认的 {@code dev} 与本项目约定的 {@code local}。
     * 注意：本项目 {@code application-local.yml} 会把数据源覆盖成 H2，
     * 因此实际调试请用 {@code storage-mode: local} 而非激活 local profile。
     */
    private String localProfiles = "local,dev,develop,dev-local";

    /**
     * 本地存储模式的兼容开关。
     *
     * <p>历史语义：{@code mock=true} 不访问网络、文件直接落 {@link #localStoreDir}。
     * 现在请优先使用 {@link #storageMode}（{@code local}/{@code remote}/{@code auto}）——
     * 本字段保留是为了兼容旧配置与 {@code DocCenterService} 内部判定，
     * 二者关系见 {@link #effectiveLocalMode(boolean, boolean)}：{@code storage-mode=auto} 时
     * 由本字段兜底决定。
     */
    private boolean mock = false;

    /** 本地（或降级）存储目录。支持绝对路径，如 {@code D:/data/attachments} */
    private String localStoreDir = "./tmp/doc-center-store";

    /**
     * 当前是否应该走本地磁盘（而不是文档中心）。
     *
     * <p>实现说明：由 {@code DocCenterService} 在启动时/每次判定时调用
     * {@link DocCenterService#isLocalMode()} 得到，本方法只做配置层判断，
     * profile 判定由调用方传入。
     *
     * @param isProdProfile 当前是否为生产 profile
     * @param isLocalProfile 当前是否为本地 profile
     */
    public boolean effectiveLocalMode(boolean isProdProfile, boolean isLocalProfile) {
        // 生产永远 remote
        if (isProdProfile) {
            return false;
        }
        String mode = storageMode == null ? "auto" : storageMode.trim().toLowerCase();
        if ("local".equals(mode)) {
            return true;
        }
        if ("remote".equals(mode)) {
            return false;
        }
        // auto
        if (storageModeByProfile && isLocalProfile) {
            return true;
        }
        return mock;
    }

    /**
     * 网络不可达时是否自动降级为本地存储。
     *
     * <p><b>2026-11-10 改为默认 false。</b>业务决策是「上传失败就明确报错让用户重试」：
     * 降级后文件落在服务器 {@code ./tmp/doc-center-store}，重启即丢，
     * 而用户看到的是「上传成功」，事后无从追查。
     *
     * <p>仅本机联调需要打开（本机无法解析内网域名 {@code zt.prd.hbyt.petrochina}）。
     *
     * <p><b>2026-11-17 补充：生产硬拦截已真正落地。</b>此前本注释声称
     * 「{@code DocCenterService.canFallback()} 对 prod profile 有硬拦截」，
     * 但代码里并没有这段逻辑 —— 只要这里误配 true，生产就真的会落本地。
     * 现已实现 {@code DocCenterService.isProductionEnv()} + {@code canFallback()} 双重把关：
     * 活跃 profile 含 {@code prod}/{@code production} 时<b>无论本开关怎么配都不降级</b>，
     * 上传直接按失败报错。
     *
     * <p>⚠️ 生产若完全不设 profile（裸 {@code java -jar}），profile 判据会失效，
     * 因此这里仍然必须保持 {@code false} —— 两道防线叠加才是安全的。
     */
    private boolean fallbackOnUnreachable = false;

    /** 是否启用，关闭后所有上传接口直接报错，避免误以为已入库 */
    private boolean enabled = true;

    /** 判定 profile 名是否在「本地开发」白名单里 */
    public boolean isLocalProfileName(String profile) {
        if (profile == null || localProfiles == null) {
            return false;
        }
        String low = profile.trim().toLowerCase();
        if (low.isEmpty()) {
            return false;
        }
        for (String p : localProfiles.split(",")) {
            String cand = p.trim().toLowerCase();
            if (!cand.isEmpty() && (low.equals(cand) || low.startsWith(cand + "-") || low.endsWith("-" + cand))) {
                return true;
            }
        }
        return false;
    }

    /** 判断配置是否可用（host/clientId/clientSecret/parentDirCode 齐全） */
    public boolean isConfigured() {
        return notBlank(host) && notBlank(clientId) && notBlank(clientSecret) && notBlank(parentDirCode);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }
}
