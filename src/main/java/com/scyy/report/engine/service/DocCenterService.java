package com.scyy.report.engine.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scyy.report.engine.config.DocCenterProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestTemplate;

import javax.annotation.PostConstruct;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.DirectoryStream;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 文档中心（数据湖 FSS）访问客户端。
 *
 * <p>协议与 4365dh-fresh-service 的 {@code DatalakeFssService} 一致，分三步：
 * <ol>
 *   <li>{@code GET /sys/file/s3/uploadConfig.json?dataRegion=ZB&returnUploaderAccount=true}
 *       取 S3 直传配置（bucketEndpoint / accessKey / policy / signature / key）；</li>
 *   <li>按 S3 POST Policy 方式把文件内容直传对象存储，返回 204 即成功，并从响应头取 ETag；</li>
 *   <li>{@code POST /sys/file/_upload.json} 登记文件索引，返回 {@code basic.fileId}
 *       —— 这个 fileId 就是 {@code COMM_FILE_INDEX.FILE_ID}。</li>
 * </ol>
 *
 * <p>鉴权：先用 client_id / client_secret 调 {@code /uaa/oauth/token} 换 access_token，
 * 之后请求带 {@code Authorization: Bearer xxx} + {@code clientId} 两个头。
 * token 有效期约一个月，这里做内存缓存 + 失效自动重取。
 */
@Slf4j
@Service
public class DocCenterService {

    /**
     * 按文件名片段（contains）匹配的最短长度。
     *
     * <p>★ 审计 M-09：片段匹配属于弱鉴权通道，传「井」「表」这类单字即可枚举
     * 出所有相关文件。设一个下限，让「用一两个字扫全盘」不可行。
     */
    private static final int MIN_FRAGMENT_LEN = 4;

    @Autowired
    private DocCenterProperties props;

    @Autowired
    private ObjectMapper objectMapper;

    /**
     * 用于判断当前是否生产环境。
     *
     * <p><b>2026-11-17 新增「生产环境硬拦截」。</b>
     * 此前 {@code DocCenterProperties.fallbackOnUnreachable} 的注释声称
     * 「{@code canFallback()} 对 prod profile 有硬拦截」，但实现里<b>根本没有这段代码</b>
     * —— 只要 yml 里误配 {@code fallback-on-unreachable: true}，
     * 生产就会静默把文件写进容器临时目录 {@code ./tmp/doc-center-store}，
     * 重启即丢，而用户看到的是「上传成功」。这是典型的「虚假的安全感」。
     *
     * <p>现在补上真护栏：生产环境（profile 含 {@code prod}/{@code production}）
     * 无论开关怎么配，都<b>一律拒绝降级</b>，文档中心失败即如实报错。
     * 只有在非生产（本机 / 办公网 / dev）才允许按开关降级。
     */
    @Autowired
    private org.springframework.core.env.Environment environment;

    private RestTemplate restTemplate;

    /** 缓存的 access_token（含 "Bearer " 前缀） */
    private volatile String accessToken;

    /** token 过期时间戳（毫秒），0 表示未知 */
    private volatile long tokenExpireAt = 0L;

    /** 探活专用：不跟随 302 重定向，避免为了「看一眼能不能下」把整个文件拉下来 */
    private RestTemplate probeRestTemplate;

    @PostConstruct
    public void init() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(props.getConnectTimeout());
        factory.setReadTimeout(props.getReadTimeout());
        this.restTemplate = new RestTemplate(factory);

        // 探活客户端：短超时 + 不跟随重定向。
        // 文档中心正常响应是 302 跳到对象存储；若跟随，会白拉一遍正文（几十 MB），
        // 而探活只需要知道「这个 id 认不认」。用 HEAD 又不可靠（部分网关不放行），
        // 因此用 GET + 不跟随，拿到 3xx 即视为可下载。
        SimpleClientHttpRequestFactory probeFactory = new SimpleClientHttpRequestFactory() {
            @Override
            protected void prepareConnection(java.net.HttpURLConnection connection, String httpMethod)
                    throws IOException {
                super.prepareConnection(connection, httpMethod);
                connection.setInstanceFollowRedirects(false);
            }
        };
        probeFactory.setConnectTimeout(Math.min(props.getConnectTimeout(), 3000));
        probeFactory.setReadTimeout(Math.min(props.getReadTimeout(), 5000));
        this.probeRestTemplate = new RestTemplate(probeFactory);

        log.info("文档中心客户端初始化：host={}, parentDirCode={}, storageMode={}, localMode={}, localStoreDir={}, configured={}",
                props.getHost(), props.getParentDirCode(), props.getStorageMode(), isLocalMode(),
                props.getLocalStoreDir(), props.isConfigured());
        if (isLocalMode()) {
            log.warn("当前【本地存储模式】：文件落本地磁盘 {}，不访问文档中心。"
                    + "生产环境请确认 profile 含 prod 或 doc-center.storage-mode=remote", props.getLocalStoreDir());
        }
    }

    /**
     * 当前是否走本地磁盘（等价于旧 {@code mock} 语义）。
     *
     * <p><b>2026-11-21 新增：存储模式配置化</b>。原本只有一个 {@code mock} 布尔开关，
     * 要靠人工改 yml + 重启来切换「线上用文档中心 / 本地用本地文件」，容易漏改误改。
     * 现在判定链改为：
     * <pre>
     *   storage-mode = local            → 本地
     *   storage-mode = remote           → 文档中心
     *   storage-mode = auto（默认）     → 看 profile：
     *        prod / production           → 文档中心（硬拦截，永不落本地）
     *        local / dev / develop       → 本地
     *        都没有                       → 沿用 mock 开关（旧行为）
     * </pre>
     *
     * <p>生产硬拦截依然有效：即使把 storage-mode 写成 local，只要 profile 是 prod，
     * 仍强制走文档中心。这是「误配也不会静默写本地」的最后一道防线。
     */
    public boolean isLocalMode() {
        boolean prod = isProductionEnv();
        boolean localProfile = false;
        try {
            for (String p : environment.getActiveProfiles()) {
                if (props.isLocalProfileName(p)) {
                    localProfile = true;
                    break;
                }
            }
        } catch (Exception ignored) {
            // 拿不到 profile 就按非本地处理（保守）
        }
        return props.effectiveLocalMode(prod, localProfile);
    }

    /* ============================================================
     *  token
     * ============================================================ */

    /**
     * 获取（或复用缓存的）访问 token，带 "Bearer " 前缀。
     */
    public synchronized String getAccessToken() {
        long now = System.currentTimeMillis();
        if (accessToken != null && now < tokenExpireAt) {
            return accessToken;
        }
        if (isLocalMode()) {
            accessToken = "Bearer mock-token";
            tokenExpireAt = now + 3600_000L;
            return accessToken;
        }
        String url = props.getHost() + props.getOauthPath()
                + "?grant_type=client_credentials"
                + "&scope=openid"
                + "&client_id=" + props.getClientId()
                + "&client_secret=" + props.getClientSecret();
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
            ResponseEntity<String> resp = restTemplate.exchange(
                    url, HttpMethod.POST, new HttpEntity<>(headers), String.class);
            if (!resp.getStatusCode().is2xxSuccessful() || resp.getBody() == null) {
                throw new IllegalStateException("文档中心取 token 失败，HTTP " + resp.getStatusCodeValue());
            }
            JsonNode node = objectMapper.readTree(resp.getBody());
            String token = node.path("access_token").asText(null);
            if (token == null || token.isEmpty()) {
                throw new IllegalStateException("文档中心取 token 失败，响应中无 access_token：" + resp.getBody());
            }
            long expiresIn = node.path("expires_in").asLong(3600L);
            // 提前 5 分钟过期，避免边界失效
            tokenExpireAt = now + Math.max(60_000L, (expiresIn - 300) * 1000L);
            accessToken = "Bearer " + token;
            log.info("文档中心 token 获取成功，有效期 {} 秒", expiresIn);
            return accessToken;
        } catch (Exception e) {
            throw new IllegalStateException("文档中心取 token 异常：" + e.getMessage(), e);
        }
    }

    /** 强制丢弃缓存 token，下次访问重新获取 */
    public void invalidateToken() {
        this.accessToken = null;
        this.tokenExpireAt = 0L;
    }

    private HttpHeaders authHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization", getAccessToken());
        headers.set("clientId", props.getClientId());
        return headers;
    }

    /* ============================================================
     *  上传
     * ============================================================ */

    /**
     * 上传文件到文档中心，返回 fileId（即 COMM_FILE_INDEX.FILE_ID）。
     *
     * @param fileName    文件名（含扩展名）
     * @param in          文件内容流
     * @param size        文件字节数
     * @param contentType MIME 类型，可为 null
     */
    public String upload(String fileName, InputStream in, long size, String contentType) throws IOException {
        if (!props.isEnabled()) {
            throw new IllegalStateException("文档中心功能未启用（doc-center.enabled=false）");
        }
        if (isLocalMode()) {
            return mockUpload(fileName, in, size, contentType);
        }
        if (!props.isConfigured()) {
            throw new IllegalStateException("文档中心配置不完整，请检查 doc-center.host/client_id/client_secret/parentDirCode");
        }

        Map<String, Object> config = getUploadConfig();
        config.put("fileName", fileName);
        config.put("fileSize", size);
        config.put("parentDirCode", props.getParentDirCode());

        uploadContent(in, config, fileName);

        // 第 3 步登记索引带退避重试。
        // 2026-11-10：线上「500 Connection reset」正是发生在这里，
        // 而对象存储那一步已经成功 → 不重试就会留下孤儿文件，
        // 同时让整个上传失败。Connection reset 属于瞬时抖动，退避后多半能成。
        Map<String, Object> result = uploadFileInfoWithRetry(config, fileName, contentType);

        String fileId = resolveDownloadableId(result, fileName);
        log.info("文件已上传文档中心：{}，fileId={}", fileName, fileId);
        return fileId;
    }

    /**
     * 从 {@code _upload.json} 响应里选出**能真正下载**的那个 fileId。
     *
     * <p>规则（2026-11-10 线上 404 根因修复）：
     * <ol>
     *   <li>先把响应里所有像 id 的值收集出来，{@code ZB_} 前缀的排前面；</li>
     *   <li>按顺序逐个 {@link #probeDownloadable} 探活，第一个 2xx/3xx 即为准；</li>
     *   <li>若全部探活失败 → **抛异常**，绝不让一个下载不了的 id 落库。</li>
     * </ol>
     *
     * <p>为什么必须抛异常而不是兜底：历史教训是上传返回了一个 32 位 hex，
     * 业务表照样写 {@code UPLOAD_STATUS='SUCCESS'}，用户看到「上传成功」，
     * 但下载/预览全部 500「文档中心不可达」—— 真实原因被完全掩盖，
     * 事后只能靠翻文档中心日志才能定位。宁可上传当场失败、让用户重试。
     */
    private String resolveDownloadableId(Map<String, Object> result, String fileName) {
        java.util.List<String> candidates = collectFileIdCandidates(result);
        if (candidates.isEmpty()) {
            throw new IllegalStateException("文档中心未返回可用的 fileId，响应：" + result);
        }
        // 探活只在真实文档中心模式下有意义；mock 模式返回假 id，跳过
        if (isLocalMode()) {
            return candidates.get(0);
        }
        String firstProbed = null;
        for (String id : candidates) {
            boolean ok = probeDownloadable(id);
            if (firstProbed == null) {
                firstProbed = id;
            }
            if (ok) {
                if (!id.equals(candidates.get(0))) {
                    log.warn("文档中心响应首选 id={} 不可下载，已改用可下载的 id={}（fileName={}）",
                            candidates.get(0), id, fileName);
                }
                return id;
            }
        }
        throw new IllegalStateException("文档中心登记成功但返回的 fileId 均无法下载："
                + "候选=" + candidates + "，fileName=" + fileName
                + "。文件未能保存，请重新上传；若持续失败请联系运维检查文档中心。");
    }

    /**
     * 登记文件索引，失败按退避重试。
     *
     * <p>只对「可降级/可重试」的异常重试（见 {@link #isUnreachable}），
     * 4xx、token 失效这类重试无意义的错误立即抛出。
     * 重试全部失败时，把已写入对象存储的 key 打进 ERROR 日志 —— 那是孤儿文件，
     * 数据湖里不会被任何索引引用，需要人工或用离线任务清理。
     */
    private Map<String, Object> uploadFileInfoWithRetry(Map<String, Object> config,
                                                        String fileName, String contentType) {
        final int maxAttempts = 3;
        // 500ms / 1500ms，顿一下再试，避开瞬时的连接重置风暴
        final long[] backoffMs = {500L, 1500L};
        RuntimeException last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return uploadFileInfo(config, fileName, contentType);
            } catch (RuntimeException e) {
                last = e;
                boolean retryable = isUnreachable(e);
                if (!retryable || attempt >= maxAttempts) {
                    if (attempt >= maxAttempts && retryable) {
                        log.error("登记文件索引最终失败（已重试 {} 次），对象存储中产生孤儿文件，需清理："
                                        + "key={}, fileName={}, 原因={}",
                                maxAttempts, config.get("filePath"), fileName, rootMessage(e));
                    }
                    throw e;
                }
                long wait = backoffMs[Math.min(attempt - 1, backoffMs.length - 1)];
                log.warn("登记文件索引第 {} 次失败（{}），{}ms 后重试：{}",
                        attempt, rootMessage(e), wait, fileName);
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
        // 理论上到不了这里
        throw last == null ? new IllegalStateException("登记文件索引失败") : last;
    }

    /**
     * 上传文件（带降级）：文档中心不可达时改为落本地存储，保证功能可用。
     *
     * <p>为什么要降级：本地/办公网调试时 {@code zt.prd.hbyt.petrochina} 不可解析，
     * 若直接抛错，模板管理页就完全不可用。这里只在「网络层不可达」
     * （UnknownHost / ConnectException / SocketTimeout）时降级，
     * 鉴权失败、配置错误等仍然如实报错，避免掩盖真问题。
     *
     * @return 上传结果，{@link UploadResult#isRemote()} 标识落到了文档中心还是本地
     */
    public UploadResult uploadWithFallback(String fileName, InputStream in, long size, String contentType)
            throws IOException {
        // 先把流读成字节，降级重试时才能二次读取
        byte[] bytes = readAll(in);
        // 2026-11-21 修复：原来这里硬编码 remote=true，但 upload() 在本地模式下
        // 内部已经走 mockUpload 落本地盘，返回的 fileId 是本地 id。
        // 硬编码会让调用方（以及前端）误以为文件进了文档中心。
        final boolean remoteMode = !isLocalMode();
        try {
            String fileId = upload(fileName, new java.io.ByteArrayInputStream(bytes), bytes.length, contentType);
            return new UploadResult(fileId, remoteMode);
        } catch (Exception e) {
            // 2026-11-10：token 被服务端提前作废（重启/密钥轮换）时，
            // 表现往往是 401 或连接被重置。抛掉缓存 token 再试一次，
            // 比直接判失败更贴近用户预期 —— 这一步不写入任何业务数据，重试是安全的。
            if (isAuthProblem(e)) {
                log.warn("文档中心疑似 token 失效，丢弃缓存 token 后重试一次：{}（原因：{}）",
                        fileName, rootMessage(e));
                invalidateToken();
                try {
                    String fileId = upload(fileName, new java.io.ByteArrayInputStream(bytes),
                            bytes.length, contentType);
                    return new UploadResult(fileId, remoteMode);
                } catch (Exception retryEx) {
                    e = retryEx;
                }
            }
            // 2026-11-10：业务决策 —— 文档中心失败时**明确报错让用户重试**，
            // 不静默降级落本地。原因：降级后用户看到「上传成功」，但文件其实在
            // 服务器 ./tmp/doc-center-store，重启/重新部署即丢，事后极难追查。
            // 护栏是两道：① 开关 fallback-on-unreachable（默认 false）；
            //            ② 生产环境硬拦截（2026-11-17 补齐，见 canFallback/isProductionEnv）。
            if (!canFallback(e)) {
                if (props.isFallbackOnUnreachable() && isProductionEnv()) {
                    log.error("生产环境禁止降级为本地存储，上传按失败处理：fileName={}，原因={}",
                            fileName, rootMessage(e));
                }
                throw e instanceof IOException ? (IOException) e : new IOException(e.getMessage(), e);
            }
            log.warn("文档中心网络不可达（本机/办公网环境），降级为本地存储：{}（原因：{}）",
                    fileName, rootMessage(e));
            String fileId = mockUpload(fileName, new java.io.ByteArrayInputStream(bytes), bytes.length, contentType);
            return new UploadResult(fileId, false);
        }
    }

    /** 是否允许降级为本地存储（读配置开关 + 生产环境硬拦截后委托给纯函数 {@link #fallbackAllowed}）。 */
    private boolean canFallback(Throwable e) {
        boolean switchOn = props.isFallbackOnUnreachable() && !isProductionEnv();
        if (switchOn) {
            log.warn("注意：已开启「文档中心不可达时降级为本地存储」，仅限本机/联调环境使用；"
                    + "本地存储目录={}，重启或重新部署后文件会丢失", props.getLocalStoreDir());
        }
        return fallbackAllowed(switchOn, e);
    }

    /**
     * 当前是否生产环境。
     *
     * <p>判定口径刻意保守：只要活跃 profile 里出现 {@code prod} / {@code production}
     * （兼容 {@code prod-cbm}、{@code k8s-prod} 这类带前缀后缀的写法）就算生产。
     * 从环境变量 {@code SPRING_PROFILES_ACTIVE} 注入的同样能识别，因为
     * Spring 会把它并入 {@code environment.getActiveProfiles()}。
     *
     * <p>反过来的漏判风险：生产若<b>完全不设</b> profile（裸 {@code java -jar}），
     * 这里判不出生产。因此 {@code application.yml} 里必须保留
     * {@code fallback-on-unreachable: false} 的默认值 —— 两道防线叠加才安全。
     */
    public boolean isProductionEnv() {
        try {
            return containsProdProfile(environment.getActiveProfiles())
                    || containsProdProfile(environment.getDefaultProfiles());
        } catch (Exception e) {
            // 拿不到 profile（极少见）：按生产处理，宁可不降级也不误写临时目录
            log.warn("读取 active profiles 失败，按生产环境处理（禁止降级）：{}", rootMessage(e));
            return true;
        }
    }

    private static boolean containsProdProfile(String[] profiles) {
        if (profiles == null) {
            return false;
        }
        for (String p : profiles) {
            if (p == null) {
                continue;
            }
            String low = p.trim().toLowerCase();
            if (low.isEmpty()) {
                continue;
            }
            // prod / production / prod-cbm / k8s-prod ...
            if (low.equals("prod") || low.equals("production")
                    || low.startsWith("prod-") || low.endsWith("-prod")
                    || low.contains("production")) {
                return true;
            }
        }
        return false;
    }

    /**
     * 降级放行判据（纯函数，便于单测）。
     *
     * <p><b>放行条件：开关为 {@code true} 且异常链里存在「网络层不可达」。</b>
     * 判据直接复用 {@link #isUnreachable(Throwable)}，与下载/预览侧的口径保持一致。
     *
     * <p><b>2026-11-14 修正 —— 原来只认「域名解析失败」，把真实故障挡在门外：</b>
     * 旧实现只放行 {@link java.net.UnknownHostException}，理由是「生产域名一定解析得到，
     * 所以生产永远不会降级」。这个推理默认了「文档中心不可用」必定表现为 DNS 失败，
     * 而实际环境里还有一半的故障形态：
     * <pre>
     * 本机：hosts 已把 zt.prd.hbyt.petrochina 指到 10.73.178.130，
     *      OAuth 200、上传配置 200 —— 域名解析完全正常；
     *      但配置里返回的 S3 入口 http://10.73.170.125/fss-prd 本机不通，
     *      上传报 SocketTimeoutException: Connect timed out。
     * </pre>
     * 此时 {@code isUnreachable(e)} 为 true（网络确实不通），
     * 但 {@code fallbackAllowed()} 为 false（不是 DNS 问题）→ 降级不触发，
     * 上传直接失败，本地连「拿一份文件去跑解析」都做不到。
     *
     * <p><b>为什么放宽后不会污染生产</b>：真正的护栏是开关本身
     * （{@code doc-center.fallback-on-unreachable}，默认 {@code false}，生产保持 false）。
     * 开关语义从此明确为「本机调试模式」：打开就接受「网络不通时落本地」。
     * 生产的业务决策不变 —— 上传失败就明确报错让用户重试，绝不静默落临时目录。
     *
     * <p><b>仍然不降级的情况</b>（这些重试多少次都不会成功，必须如实报错）：
     * 鉴权失败（4xx）、配置缺失、功能未启用 —— 它们都不满足 {@code isUnreachable}。
     */
    static boolean fallbackAllowed(boolean switchOn, Throwable e) {
        return switchOn && isUnreachable(e);
    }

    /** 判断是否为「token 失效 / 鉴权被拒」类问题（丢弃 token 重取后可能自愈） */
    private static boolean isAuthProblem(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof org.springframework.web.client.HttpClientErrorException) {
                int sc = ((org.springframework.web.client.HttpClientErrorException) t).getRawStatusCode();
                if (sc == 401 || sc == 403) {
                    return true;
                }
            }
            String msg = t.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase();
                if (lower.contains("invalid_token") || lower.contains("token expired")
                        || lower.contains("unauthorized")) {
                    return true;
                }
            }
            if (t.getCause() == t) break;
        }
        return false;
    }

    /**
     * 判断异常链里是否存在「可降级」特征。
     *
     * <p><b>2026-11-10 扩展（线上上传失败事件）：</b>原实现只识别
     * {@link java.net.UnknownHostException} / {@link java.net.ConnectException} /
     * {@link java.net.NoRouteToHostException} / {@link java.net.SocketTimeoutException}
     * 四类网络异常，以及 4 个固定关键词。生产上实际遇到的却是：
     * <pre>
     * java.io.IOException: 500 Internal Server Error: "{ "msg" : "Connection reset" }"
     *   at DocCenterService.uploadWithFallback(DocCenterService.java:195)
     * </pre>
     * 这是 {@code HttpServerErrorException}（网关/文档中心侧连接被重置），
     * 既不是上述 4 类异常，消息里也没有那 4 个关键词 → <b>降级不触发</b>，
     * 上传直接失败，而对象存储里那份文件已经写进去了（孤儿文件）。
     *
     * <p>现在补上三类：
     * <ol>
     *   <li><b>HTTP 5xx</b>（{@code HttpStatusCodeException} 状态码 ≥500）——
     *       服务端异常，客户端重试或降级都合理；<b>4xx 不算</b>（鉴权/参数错，重试无意义）；</li>
     *   <li><b>{@link org.springframework.web.client.ResourceAccessException}</b> ——
     *       RestTemplate 对 IO 层故障的统一包装（连接被拒、读超时、连接重置）；</li>
     *   <li><b>连接重置类关键词</b>：{@code Connection reset} / {@code 连接重置} /
     *       {@code Broken pipe} / {@code Unexpected end of file}。</li>
     * </ol>
     *
     * <p><b>明确排除</b>（这些必须如实报错，不能降级成「本地存储」掩盖问题）：
     * token 获取失败、配置缺失、功能未启用、4xx —— 它们重试一万次也不会成功。
     */
    public static boolean isUnreachable(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.net.UnknownHostException
                    || t instanceof java.net.ConnectException
                    || t instanceof java.net.NoRouteToHostException
                    || (t instanceof java.net.SocketTimeoutException)
                    || t instanceof java.io.EOFException
                    || t instanceof java.net.SocketException) {
                return true;
            }
            // RestTemplate 对底层 IO 故障的统一包装
            if (t instanceof org.springframework.web.client.ResourceAccessException) {
                return true;
            }
            // HTTP 5xx：服务端异常可降级；4xx 是调用方问题，不降级
            if (t instanceof org.springframework.web.client.HttpStatusCodeException) {
                int sc = ((org.springframework.web.client.HttpStatusCodeException) t).getRawStatusCode();
                if (sc >= 500) {
                    return true;
                }
                // 4xx：本轮不算「不可达」，但**不能直接 return false** ——
                // 异常链外层可能还包着 ResourceAccessException，中断遍历会漏判。
                if (t.getCause() == t) break;
                continue;
            }
            String msg = t.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase();
                if (msg.contains("UnknownHost") || msg.contains("Connection refused")
                        || msg.contains("connect timed out") || msg.contains("No route to host")
                        || lower.contains("connection reset")
                        || lower.contains("connection was reset")
                        || lower.contains("broken pipe")
                        || lower.contains("unexpected end of file")
                        || msg.contains("连接重置")
                        || msg.contains("远程主机强迫关闭")) {
                    return true;
                }
            }
            if (t.getCause() == t) break;
        }
        return false;
    }

    /** 异常链最内层消息 */
    public static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        String m = t.getMessage();
        return m == null ? t.getClass().getSimpleName() : m;
    }

    /** 上传结果：fileId + 是否真的落在文档中心 */
    public static class UploadResult {
        private final String fileId;
        private final boolean remote;

        public UploadResult(String fileId, boolean remote) {
            this.fileId = fileId;
            this.remote = remote;
        }

        public String getFileId() {
            return fileId;
        }

        public boolean isRemote() {
            return remote;
        }
    }

    /** 第 1 步：取 S3 直传配置 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> getUploadConfig() {
        String url = props.getHost() + props.getUploadConfigPath()
                + "?dataRegion=" + props.getDataRegion()
                + "&returnUploaderAccount=true";
        try {
            ResponseEntity<String> resp = restTemplate.exchange(
                    url, HttpMethod.GET, new HttpEntity<>(authHeaders()), String.class);
            if (!resp.getStatusCode().is2xxSuccessful() || resp.getBody() == null) {
                throw new IllegalStateException("获取上传配置失败，HTTP " + resp.getStatusCodeValue());
            }
            return objectMapper.readValue(resp.getBody(), Map.class);
        } catch (Exception e) {
            throw new IllegalStateException("获取文档中心上传配置异常：" + e.getMessage(), e);
        }
    }

    /** 第 2 步：按 S3 POST Policy 直传对象存储 */
    private void uploadContent(InputStream in, Map<String, Object> config, String fileName) throws IOException {
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("name", fileName);
        form.add("acl", "public-read");
        form.add("Content-Type", "");
        form.add("AWSAccessKeyId", config.get("accessKey"));
        form.add("policy", config.get("policy"));
        form.add("signature", config.get("signature"));

        // key = 前缀 + 文件名 + 时间戳 + 扩展名，避免同名覆盖形成多版本
        String ext = fileName.lastIndexOf('.') >= 0 ? fileName.substring(fileName.lastIndexOf('.')) : "";
        String baseName = ext.isEmpty() ? fileName : fileName.substring(0, fileName.lastIndexOf('.'));
        String key = String.valueOf(config.get("key")) + baseName + "." + config.get("time_yyyyMMddHHmmssS") + ext;
        form.add("key", key);
        form.add("file", new NamedByteArrayResource(readAll(in), fileName));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);

        String endpoint = String.valueOf(config.get("bucketEndpoint"));
        ResponseEntity<String> resp = restTemplate.exchange(
                endpoint, HttpMethod.POST, new HttpEntity<>(form, headers), String.class);

        int status = resp.getStatusCodeValue();
        if (status != 204 && !(status >= 200 && status < 300)) {
            throw new IllegalStateException("对象存储上传失败，HTTP " + status + "，body=" + resp.getBody());
        }
        config.put("filePath", key);
        String etag = resp.getHeaders().getETag();
        config.put("ETag", etag == null ? "" : etag.replace("\"", ""));
        log.info("文件内容已写入对象存储：key={}, etag={}", key, config.get("ETag"));
    }

    /** 第 3 步：登记文件索引，返回文档中心响应 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> uploadFileInfo(Map<String, Object> config, String fileName, String contentType) {
        String filePath = String.valueOf(config.get("filePath"));
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("fileName", fileName);
        form.add("parentDirCode", config.get("parentDirCode"));
        form.add("filePath", filePath);
        form.add("checksum", config.get("ETag"));
        form.add("dataRegion", config.get("dataRegion") == null ? props.getDataRegion() : config.get("dataRegion"));
        form.add("storageName", config.get("storageName") == null ? "" : config.get("storageName"));
        form.add("fileSize", config.get("fileSize"));
        if (contentType != null && !contentType.isEmpty()) {
            form.add("contentType", contentType);
        }

        ResponseEntity<String> resp = restTemplate.exchange(
                props.getHost() + props.getUploadPath(), HttpMethod.POST,
                new HttpEntity<>(form, authHeaders()), String.class);
        if (!resp.getStatusCode().is2xxSuccessful() || resp.getBody() == null) {
            throw new IllegalStateException("登记文件索引失败，HTTP " + resp.getStatusCodeValue());
        }
        try {
            return objectMapper.readValue(resp.getBody(), Map.class);
        } catch (Exception e) {
            throw new IllegalStateException("解析文件索引响应失败：" + resp.getBody(), e);
        }
    }

    /**
     * 从文档中心 {@code _upload.json} 响应中取「可下载的」fileId。
     *
     * <p><b>2026-11-10 根因修复（关键）</b>：原先只认 {@code basic.fileId} 的第一个值，
     * 而线上实测发现该响应里可能同时存在两种 id ——
     * {@code ZB_xxxxxxxx}（文档中心真正可寻址的存储标识）与 32 位 hex
     * （内部主键 / 索引 id）。取错了那个，后续 {@code GET /sys/file/{id}} 必然 404：
     * 表现为「上传成功（UPLOAD_STATUS=SUCCESS）但下载/预览全部 500」。
     *
     * <p>实测证据（同一份字节流、同一个 clientId）：
     * <pre>
     *   GET /sys/file/ZB_qlg3p1n1irwcefknnuuv77dm   → 302  ✅
     *   GET /sys/file/d38f5fbeb6254a9288cb616deccc81c6 → 404  ❌ {"msg":"文件不存在"}
     * </pre>
     *
     * <p>因此这里不再赌字段名，而是**递归遍历整个响应**，收集所有疑似 id 的字符串值，
     * 按可信度排序：{@code ZB_} 前缀（唯一确定可下载）> 其它。
     * 只有 {@code ZB_} 前缀才被当作「确定可下载」，其余交回上层做探活验证。
     *
     * @return 候选 fileId 列表（去重、已排序），永不为 {@code null}
     */
    java.util.List<String> collectFileIdCandidates(Map<String, Object> result) {
        java.util.List<String> zb = new java.util.ArrayList<>();
        java.util.List<String> others = new java.util.ArrayList<>();
        collectIds(result, zb, others, 0);
        java.util.List<String> all = new java.util.ArrayList<>(zb);
        for (String s : others) {
            if (!all.contains(s)) {
                all.add(s);
            }
        }
        if (log.isDebugEnabled()) {
            log.debug("文档中心响应候选 fileId：ZB_={}，其它={}", zb, others);
        }
        return all;
    }

    /**
     * 递归收集响应中所有「看起来像 fileId」的字符串值。
     *
     * <p>只认 key 名含 id / path / key 的字段，避免把 {@code fileName}
     * 之类误当 id（文件名也可能恰好以 ZB_ 开头，但那不是 id）。
     */
    private void collectIds(Object node, java.util.List<String> zb,
                            java.util.List<String> others, int depth) {
        if (node == null || depth > 6) {
            return;
        }
        if (node instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) node).entrySet()) {
                String k = String.valueOf(e.getKey());
                Object v = e.getValue();
                if (v instanceof Map || v instanceof java.util.List) {
                    collectIds(v, zb, others, depth + 1);
                    continue;
                }
                String key = k.toLowerCase();
                boolean idLike = key.contains("id") || key.contains("path") || key.contains("key");
                if (!idLike) {
                    continue;
                }
                String s = v == null ? null : String.valueOf(v).trim();
                if (s == null || s.isEmpty()) {
                    continue;
                }
                if (isDatalakeId(s)) {
                    if (!zb.contains(s)) {
                        zb.add(s);
                    }
                } else if (looksLikeOpaqueId(s) && !others.contains(s)) {
                    others.add(s);
                }
            }
            return;
        }
        if (node instanceof java.util.List) {
            for (Object o : (java.util.List<?>) node) {
                collectIds(o, zb, others, depth + 1);
            }
        }
    }

    /** 数据湖文档中心可寻址 ID 的固定前缀 —— 线上实测只有这种能 302 下载 */
    public static boolean isDatalakeId(String s) {
        return s != null && s.startsWith("ZB_") && s.length() > 3;
    }

    /**
     * 是否是「像内部主键」的串：32 位纯 hex。
     * 这类值**不一定**能下载，只作为探活候选。
     */
    private boolean looksLikeOpaqueId(String s) {
        if (s == null || s.length() < 16 || s.length() > 64) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')
                    || c == '-' || c == '_';
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    /**
     * 探活：{@code GET /sys/file/{id}} 是否为 2xx/3xx（文档中心会 302 到对象存储）。
     *
     * <p>用不跟随重定向的客户端，收到 3xx 立刻返回，**不会**把正文拉下来。
     */
    public boolean probeDownloadable(String fileId) {
        if (!props.isEnabled() || isLocalMode() || !notBlank(fileId)) {
            return false;
        }
        try {
            String token = getAccessToken();
            String jwt = token.startsWith("Bearer ") ? token.substring(7) : token;
            String url = props.getHost() + props.getDownloadPath() + fileId
                    + "?clientId=" + props.getClientId() + "&jwt=" + jwt;
            ResponseEntity<String> resp = probeRestTemplate.exchange(
                    url, HttpMethod.GET, HttpEntity.EMPTY, String.class);
            int sc = resp.getStatusCodeValue();
            boolean ok = sc >= 200 && sc < 400;
            if (!ok) {
                log.warn("探活不可下载（HTTP {}）：fileId={}", sc, fileId);
            }
            return ok;
        } catch (org.springframework.web.client.HttpStatusCodeException e) {
            // 4xx：文档中心明确不认这个 id（典型 404「文件不存在」）
            log.warn("探活不可下载（HTTP {}）：fileId={}", e.getRawStatusCode(), fileId);
            return false;
        } catch (Exception e) {
            // 网络抖动不该被误判成「id 无效」，否则会把一次抖动当成永久失败。
            // 保守返回 true，让后续真实下载去暴露问题（下载失败还有明确报错）。
            log.warn("探活异常（按可下载处理，交由后续真实下载暴露问题）：fileId={}，原因={}",
                    fileId, rootMessage(e));
            return true;
        }
    }

    /* ============================================================
     *  下载 / 删除
     * ============================================================ */

    /**
     * 下载文档中心文件。返回的 Resource 由调用方负责流式输出。
     *
     * ⚠️ 2026-11-06 修正：`getAccessToken()` 原来写在 try 之外（第 382 行），
     * 文档中心不可达时它抛出的 IllegalStateException 会**穿透本方法直接抛给调用方**，
     * 调用方（preview/download/WellDocumentService）的「降级本地存储」分支因此永远走不到：
     * 它们 try 住的是 download() 本身，拿到的异常虽能被 isUnreachable 识别，
     * 但 downloadLocal() 里通常也没有该文件 → 最终 500，前端只看到「预览加载失败」。
     * 现在把取 token 一并纳入 try，保证「网络不可达」的判定语义完整。
     */
    public DownloadedFile download(String fileId) {
        return download(fileId, null);
    }

    /**
     * 下载文件，支持「候选 id 依次尝试」。
     *
     * <p><b>为什么要多候选（2026-11-10）</b>：历史数据里 {@code COMM_WB_WELL_DOC.FILE_ID}
     * 存的可能是 32 位 hex（不可下载），而真正可下载的 {@code ZB_xxx}
     * 留在 {@code COMM_FILE_INDEX.STORE_PATH} 或 {@code STORE_PATH_HB}。
     * 让调用方把库里所有的 id 都传进来，逐个试，能救回一批历史文档，
     * 不必强求用户全部重新上传。
     *
     * @param primary   主 id（一般是业务表里存的 fileId）
     * @param alternate 备用 id，可为 {@code null}
     */
    public DownloadedFile download(String primary, String alternate) {
        if (!props.isEnabled()) {
            throw new IllegalStateException("文档中心功能未启用");
        }
        if (isLocalMode()) {
            return mockDownload(primary);
        }
        if (!props.isConfigured()) {
            throw new IllegalStateException("文档中心配置不完整");
        }

        java.util.List<String> tried = new java.util.ArrayList<>();
        RuntimeException last = null;
        for (String id : distinctIds(primary, alternate)) {
            tried.add(id);
            try {
                return downloadOnce(id);
            } catch (RuntimeException e) {
                last = e;
                log.warn("下载失败，尝试下一个候选：fileId={}，原因={}", id, rootMessage(e));
            }
        }
        if (last != null) {
            throw new IllegalStateException(
                    "文档中心下载失败（已尝试 " + tried + "）：" + rootMessage(last), last);
        }
        throw new IllegalStateException("未提供可用的 fileId");
    }

    java.util.List<String> distinctIds(String a, String b) {
        java.util.List<String> list = new java.util.ArrayList<>();
        // ZB_ 前缀优先 —— 线上实测只有这种一定可寻址
        if (isDatalakeId(b)) {
            list.add(b);
        }
        if (notBlank(a) && !list.contains(a)) {
            list.add(a);
        }
        if (notBlank(b) && !list.contains(b)) {
            list.add(b);
        }
        return list;
    }

    private DownloadedFile downloadOnce(String fileId) {
        try {
            String baseUrl = props.getHost() + props.getDownloadPath() + fileId;
            // 华北文档库下载使用 url query 传 clientId + jwt（参考 TransferFilesFileIndexService.TRANSFER_ENABLE 分支）
            String token = getAccessToken();
            String jwt = token.startsWith("Bearer ") ? token.substring(7) : token;
            String urlWithQuery = baseUrl + "?clientId=" + props.getClientId() + "&jwt=" + jwt;

            ResponseEntity<byte[]> resp = restTemplate.exchange(
                    urlWithQuery, HttpMethod.GET, HttpEntity.EMPTY, byte[].class);
            if (!resp.getStatusCode().is2xxSuccessful() || resp.getBody() == null) {
                // 退化到 header 鉴权（EISC 老环境走这条路）
                resp = restTemplate.exchange(baseUrl, HttpMethod.GET,
                        new HttpEntity<>(authHeaders()), byte[].class);
            }
            if (!resp.getStatusCode().is2xxSuccessful() || resp.getBody() == null) {
                throw new IllegalStateException("文档中心下载失败，HTTP " + resp.getStatusCodeValue());
            }
            return new DownloadedFile(fileId, resp.getBody(), null, resp.getHeaders().getContentType());
        } catch (IllegalStateException e) {
            // 语义已明确的业务异常（未启用 / 配置缺失 / 下载失败 HTTP xxx）保持原样上抛；
            // 但「取 token 异常」这类网络问题要保留 cause 供 isUnreachable 判断
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("文档中心下载异常：" + e.getMessage(), e);
        }
    }

    /** 逻辑删除文档中心文件 */
    public void delete(String fileId) {
        if (isLocalMode()) {
            log.info("[mock] 删除文档中心文件 fileId={}", fileId);
            return;
        }
        if (!props.isConfigured()) {
            throw new IllegalStateException("文档中心配置不完整");
        }
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("fileIds", fileId);
        HttpHeaders headers = authHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        ResponseEntity<String> resp = restTemplate.exchange(
                props.getHost() + props.getDeletePath(), HttpMethod.POST,
                new HttpEntity<>(form, headers), String.class);
        log.info("删除文档中心文件 fileId={}，HTTP {}", fileId, resp.getStatusCodeValue());
    }

    /* ============================================================
     *  mock 模式（本地磁盘，用于内网不可达时的联调）
     * ============================================================ */

    private String mockUpload(String fileName, InputStream in, long size, String contentType) throws IOException {
        Path dir = Paths.get(props.getLocalStoreDir()).toAbsolutePath().normalize();
        Files.createDirectories(dir);
        // 文档中心 fileId 为 32 位（UUID 去横线），且 COMM_FILE_INDEX.FILE_ID 为 VARCHAR2(32)，
        // mock 必须严格对齐这个长度，否则联调通过、上线报「长度超出定义」。
        String uuid = UUID.randomUUID().toString().replace("-", "");
        String fileId = uuid.length() > 32 ? uuid.substring(0, 32) : uuid;
        Path target = dir.resolve(fileId + extOf(fileName));
        Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        // 元信息落一个同名 .meta，便于下载时还原原始文件名
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("fileId", fileId);
        meta.put("fileName", fileName);
        meta.put("fileSize", size);
        meta.put("contentType", contentType);
        Files.write(dir.resolve(fileId + ".meta"), objectMapper.writeValueAsBytes(meta));
        log.info("[mock] 文件已落本地：{} -> {}", fileName, target);
        return fileId;
    }

    /**
     * 只从本地存储取文件，不访问文档中心。
     *
     * <p>用于「文档中心不可达」时的降级：只要本机 {@code localStoreDir} 里还留着
     * 这份文件（本地 mock 上传过、或之前缓存过），就照常返回，避免整个
     * 「智能体自动提取」流程因为网络断掉而瘫掉。
     *
     * @return 本地存在则返回文件，否则 {@code null}
     */
    public DownloadedFile downloadLocal(String fileId) {
        if (!notBlank(fileId)) return null;
        Path dir = Paths.get(props.getLocalStoreDir()).toAbsolutePath().normalize();
        // .meta 里记了原始文件名，据此定位扩展名；没有 .meta 就在目录里按 fileId.* 找
        Path target = null;
        String fileName = null;
        String contentType = null;
        try {
            Path metaPath = dir.resolve(fileId + ".meta");
            if (Files.exists(metaPath)) {
                JsonNode meta = objectMapper.readTree(Files.readAllBytes(metaPath));
                fileName = meta.path("fileName").asText(null);
                contentType = meta.path("contentType").asText(null);
            }
            if (fileName != null) {
                Path p = dir.resolve(fileId + extOf(fileName));
                if (Files.exists(p)) target = p;
            }
            if (target == null && Files.isDirectory(dir)) {
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, fileId + ".*")) {
                    for (Path p : ds) {
                        if (p.getFileName().toString().endsWith(".meta")) continue;
                        target = p;
                        break;
                    }
                }
            }
            if (target == null) return null;
            byte[] bytes = Files.readAllBytes(target);
            MediaType mt = contentType == null ? null : MediaType.parseMediaType(contentType);
            return new DownloadedFile(fileName == null ? target.getFileName().toString() : fileName,
                    bytes, null, mt);
        } catch (Exception e) {
            log.warn("读取本地存储失败 fileId={}：{}", fileId, e.getMessage());
            return null;
        }
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }

    /**
     * 按<b>原始文件名</b>在本地降级目录里查找文件，不访问文档中心。
     *
     * <p><b>为什么需要</b>：降级落盘的文件是以 32 位 fileId（UUID 去横线）命名的，
     * 例如 {@code a2787e6d7e5a46958879244049ded5c9.docx}。本机调试时手上往往只有一个
     * 「安13-5-3平1井地质设计.docx」，得先去数据库翻出 fileId、再来对文件名，
     * 或者干脆记不住哪份是哪份。这个方法让人直接用原始文件名取到文件，
     * 能直接把本地任意一份文档塞进解析链路跑通功能。
     *
     * <p><b>匹配规则</b>（按优先级，先精确后宽松）：
     * <ol>
     *   <li>{@code .meta} 里 {@code fileName} 与入参<b>完全相等</b>；</li>
     *   <li>同上，但忽略大小写与首尾空白；</li>
     *   <li>文件名<b>包含</b>入参（入参是「安13-5-3平1」这种片段时也能命中）；</li>
     *   <li>以上全不中时，把入参当 fileId 或磁盘上的真实文件名各试一次。</li>
     * </ol>
     * 同一优先级命中多个时不猜，直接返回 {@code null} 由调用方报「不唯一」，
     * 避免把甲井的文档当成乙井的（这类静默错配比报错危险得多）。
     *
     * @param nameOrId 原始文件名、文件名片段、fileId 或磁盘文件名
     * @return 唯一命中则返回文件，未命中/不唯一返回 {@code null}
     */
    public DownloadedFile downloadLocalByName(String nameOrId) {
        LocalNameHit hit = resolveLocalByName(nameOrId);
        return hit.unique ? hit.file : null;
    }

    /**
     * 按名定位本地文件，并**保留「命中多份」的候选清单**，供调用方给出可操作提示。
     *
     * <p>与 {@link #downloadLocalByName} 的区别只在结果表达：那个方法命中多份时
     * 只返回 {@code null}，调用方无从区分「没有这个文件」和「有 3 个同名文件」。
     * 前端拿到 404「找不到」时，用户第一反应是「明明有啊」—— 事实是同名多份，
     * 必须让他选一个。所以这里把候选带出来。
     */
    public LocalNameHit resolveLocalByName(String nameOrId) {
        LocalNameHit r = new LocalNameHit();
        if (!notBlank(nameOrId)) return r;
        String key = nameOrId.trim();
        Path dir = Paths.get(props.getLocalStoreDir()).toAbsolutePath().normalize();
        if (!Files.isDirectory(dir)) return r;

        String ciFileId = null;
        int exactCount = 0, ciCount = 0, containsCount = 0;
        java.util.List<Map<String, Object>> exactHits = new java.util.ArrayList<>();
        java.util.List<Map<String, Object>> ciHits = new java.util.ArrayList<>();
        java.util.List<Map<String, Object>> containsHits = new java.util.ArrayList<>();

        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.meta")) {
            for (Path metaPath : ds) {
                JsonNode meta;
                try {
                    meta = objectMapper.readTree(Files.readAllBytes(metaPath));
                } catch (Exception ignore) {
                    continue; // 坏 .meta 跳过，不影响其它文件
                }
                String fn = meta.path("fileName").asText("");
                String fid = meta.path("fileId").asText(
                        metaPath.getFileName().toString().replaceAll("\\.meta$", ""));
                if (fn.isEmpty()) continue;
                if (fn.equals(key)) {
                    exactCount++;
                    exactHits.add(briefOf(dir, fid, fn));
                } else if (fn.equalsIgnoreCase(key)) {
                    ciCount++;
                    ciFileId = fid;
                    ciHits.add(briefOf(dir, fid, fn));
                } else if (fn.toLowerCase().contains(key.toLowerCase())) {
                    containsCount++;
                    containsHits.add(briefOf(dir, fid, fn));
                }
            }
        } catch (Exception e) {
            log.warn("扫描本地存储目录失败：{}", e.getMessage());
            return r;
        }

        if (exactCount == 1) {
            return found(r, downloadLocal(exactHits.get(0).get("fileId").toString()));
        }
        if (exactCount > 1) {
            log.warn("[local-by-name] 文件名「{}」命中 {} 份，不猜，请用 fileId 精确指定", key, exactCount);
            r.candidates = exactHits;
            return r;
        }
        if (ciCount == 1) return found(r, downloadLocal(ciFileId));
        if (ciCount > 1) {
            r.candidates = ciHits;
            return r;
        }
        // ★ 审计 M-09：片段（contains）匹配是「弱鉴权通道」——
        //   传一个「井」字就能命中所有含该字的文件，命中唯一时还会被直接返回。
        //   现收紧两处：① 片段长度门槛（避免单字枚举）；② 命中唯一也不再自动返回，
        //   只给候选让调用方按 fileId 精确取（保持与「多份命中」一致的处理方式）。
        if (containsCount > 0) {
            if (key.length() < MIN_FRAGMENT_LEN && containsCount > 0) {
                log.warn("[local-by-name] 片段「{}」过短（<{} 字），不参与模糊匹配", key, MIN_FRAGMENT_LEN);
            } else if (containsCount == 1) {
                log.info("[local-by-name] 片段「{}」唯一命中，返回候选（需用 fileId 精确取）", key);
                r.candidates = containsHits;
                return r;
            } else {
                log.warn("[local-by-name] 文件名片段「{}」命中 {} 份，不猜，请用 fileId 或更完整的名字", key, containsCount);
                r.candidates = containsHits;
                return r;
            }
        }
        // 兜底：入参可能本身就是 fileId，或者就是磁盘上的真实文件名
        DownloadedFile f = downloadLocal(key);
        if (f != null) return found(r, f);
        Path direct = dir.resolve(key).normalize();
        if (direct.startsWith(dir) && Files.isRegularFile(direct)) {
            try {
                return found(r, new DownloadedFile(key, Files.readAllBytes(direct), null, null));
            } catch (IOException e) {
                log.warn("[local-by-name] 直接读取磁盘文件失败：{}", e.getMessage());
            }
        }
        return r;
    }

    /** 命中唯一文件时把它装进结果对象 */
    private static LocalNameHit found(LocalNameHit r, DownloadedFile f) {
        if (f != null) {
            r.unique = true;
            r.file = f;
        }
        return r;
    }

    /** 候选文件的简要信息（列表展示用） */
    private Map<String, Object> briefOf(Path dir, String fileId, String fileName) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("fileId", fileId);
        m.put("fileName", fileName);
        try {
            Path p = dir.resolve(fileId + extOf(fileName));
            if (Files.exists(p)) {
                m.put("size", Files.size(p));
                m.put("modifiedAt", Files.getLastModifiedTime(p).toString());
            }
        } catch (Exception ignore) {
            // 拿不到大小/时间不影响候选展示
        }
        return m;
    }

    /**
     * 按名定位本地文件的结果。
     *
     * <p>{@link #unique=true} 时 {@link #file} 有值；
     * 否则 {@link #candidates} 可能非空 —— 表示「找到了但不止一份」，
     * 调用方应提示用户从中选一个（或改用 fileId），<b>绝不能自己挑一个</b>。
     */
    public static class LocalNameHit {
        public boolean unique;
        public DownloadedFile file;
        public java.util.List<Map<String, Object>> candidates = java.util.Collections.emptyList();
    }

    /**
     * 列出本地降级目录里所有可用的文件（fileId + 原始文件名 + 大小 + 时间）。
     *
     * <p>本机调试时用来「看看现在手上有哪些文件可以拿来跑解析」，
     * 前端可直接据此弹出选择列表，不必去猜 fileId。
     */
    public java.util.List<Map<String, Object>> listLocalFiles() {
        java.util.List<Map<String, Object>> out = new java.util.ArrayList<>();
        Path dir = Paths.get(props.getLocalStoreDir()).toAbsolutePath().normalize();
        if (!Files.isDirectory(dir)) return out;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.meta")) {
            for (Path metaPath : ds) {
                try {
                    JsonNode meta = objectMapper.readTree(Files.readAllBytes(metaPath));
                    String fid = meta.path("fileId").asText(
                            metaPath.getFileName().toString().replaceAll("\\.meta$", ""));
                    String fn = meta.path("fileName").asText("");
                    Path file = dir.resolve(fid + extOf(fn));
                    if (!Files.exists(file)) {
                        // .meta 在但文件不在（历史残留），跳过
                        continue;
                    }
                    Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("fileId", fid);
                    m.put("fileName", fn);
                    m.put("size", Files.size(file));
                    m.put("modifiedAt", Files.getLastModifiedTime(file).toString());
                    out.add(m);
                } catch (Exception ignore) {
                    // 单个坏 .meta 不影响列表
                }
            }
        } catch (Exception e) {
            log.warn("列举本地存储失败：{}", e.getMessage());
        }
        // 新的排前面
        out.sort((a, b) -> String.valueOf(b.get("modifiedAt")).compareTo(String.valueOf(a.get("modifiedAt"))));
        return out;
    }

    private DownloadedFile mockDownload(String fileId) {
        Path dir = Paths.get(props.getLocalStoreDir()).toAbsolutePath().normalize();
        try {
            Path metaPath = dir.resolve(fileId + ".meta");
            String fileName = fileId;
            String contentType = null;
            if (Files.exists(metaPath)) {
                JsonNode meta = objectMapper.readTree(Files.readAllBytes(metaPath));
                fileName = meta.path("fileName").asText(fileId);
                contentType = meta.path("contentType").asText(null);
            }
            Path file = dir.resolve(fileId + extOf(fileName));
            if (!Files.exists(file)) {
                throw new IllegalStateException("本地模拟存储中找不到文件：" + fileId);
            }
            byte[] bytes = Files.readAllBytes(file);
            MediaType mt = contentType == null ? null : MediaType.parseMediaType(contentType);
            return new DownloadedFile(fileName, bytes, null, mt);
        } catch (IOException e) {
            throw new IllegalStateException("读取本地模拟文件失败：" + e.getMessage(), e);
        }
    }

    private static String extOf(String fileName) {
        int idx = fileName == null ? -1 : fileName.lastIndexOf('.');
        return idx >= 0 ? fileName.substring(idx) : "";
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    /** 带文件名的 ByteArrayResource，S3 multipart 需要 filename */
    private static class NamedByteArrayResource extends ByteArrayResource {
        private final String fileName;

        NamedByteArrayResource(byte[] bytes, String fileName) {
            super(bytes);
            this.fileName = fileName;
        }

        @Override
        public String getFilename() {
            return fileName;
        }
    }

    /** 下载结果 */
    public static class DownloadedFile {
        private final String fileName;
        private final byte[] content;
        private final Resource resource;
        private final MediaType contentType;

        public DownloadedFile(String fileName, byte[] content, Resource resource, MediaType contentType) {
            this.fileName = fileName;
            this.content = content;
            this.resource = resource == null && content != null ? new ByteArrayResource(content) : resource;
            this.contentType = contentType;
        }

        public String getFileName() {
            return fileName;
        }

        public byte[] getContent() {
            return content;
        }

        public Resource getResource() {
            return resource;
        }

        public MediaType getContentType() {
            return contentType;
        }
    }

    /** 供其它服务复用的本地文件上传（不走 HTTP，直接读盘） */
    public String uploadLocalFile(Path path, String fileName, String contentType) throws IOException {
        try (InputStream in = Files.newInputStream(path)) {
            return upload(fileName, in, Files.size(path), contentType);
        }
    }

    /** 便于诊断：当前配置摘要（不含密钥） */
    public Map<String, Object> describe() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("host", props.getHost());
        m.put("parentDirCode", props.getParentDirCode());
        m.put("clientId", props.getClientId());
        m.put("mock", props.isMock());
        // 2026-11-21 新增：存储模式诊断。storageMode 是配置值，
        // localMode 是「实际生效」的结果（已被 profile 与生产硬拦截修正过）
        m.put("storageMode", props.getStorageMode());
        m.put("localMode", isLocalMode());
        m.put("localStoreDir", props.getLocalStoreDir());
        m.put("enabled", props.isEnabled());
        m.put("configured", props.isConfigured());
        m.put("fallbackOnUnreachable", props.isFallbackOnUnreachable());
        // 2026-11-17 新增：降级是否真的生效由「开关 && 非生产」共同决定，
        // 只报开关值会让人误以为生产也开着 —— 这里把判定结果直接暴露出来
        m.put("productionEnv", isProductionEnv());
        m.put("fallbackEffective", props.isFallbackOnUnreachable() && !isProductionEnv());
        m.put("tokenCached", accessToken != null && System.currentTimeMillis() < tokenExpireAt);
        return m;
    }

    /** 供控制器回源时构造 Resource（已下载到内存） */
    public static Resource asResource(byte[] bytes) {
        return new ByteArrayResource(bytes);
    }

    /** 供需要 File 语义的场景占位（当前未使用，保留以免调用方强转） */
    public static Resource asFileResource(Path path) {
        return new FileSystemResource(path);
    }
}
