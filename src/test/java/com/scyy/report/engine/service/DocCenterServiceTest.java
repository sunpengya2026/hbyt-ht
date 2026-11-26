package com.scyy.report.engine.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link DocCenterService#isUnreachable} 的行为契约。
 *
 * <p>这个方法是「上传失败时要不要降级落本地 / 要不要重试」的唯一判据，
 * 判错的代价是两个方向的：
 * <ul>
 *   <li><b>该降级却判 false</b> —— 用户看到赤裸的 500，功能直接不可用
 *       （2026-11-10 线上事故：{@code 500 "Connection reset"} 被漏判）；</li>
 *   <li><b>不该降级却判 true</b> —— 鉴权错、参数错被静默吞成「本地存储」，
 *       文件散落在容器磁盘上，其它系统永远查不到，比报错更糟。</li>
 * </ul>
 */
class DocCenterServiceTest {

    private static HttpServerErrorException serverError(int status, String body) {
        return HttpServerErrorException.create(
                HttpStatus.valueOf(status), "Internal Server Error",
                HttpHeaders.EMPTY, body.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }

    private static HttpClientErrorException clientError(int status, String body) {
        return HttpClientErrorException.create(
                HttpStatus.valueOf(status), "Client Error",
                HttpHeaders.EMPTY, body.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }

    /* ============ 应当判为「不可达」（可降级 / 可重试） ============ */

    @Test
    @DisplayName("线上事故原样复现：500 Connection reset 必须可重试")
    void connectionReset500IsUnreachable() {
        // 与生产日志逐字对齐：
        // java.io.IOException: 500 Internal Server Error: "{ "msg" : "Connection reset" }"
        HttpServerErrorException ex = serverError(500, "{ \"msg\" : \"Connection reset\" }");
        IOException wrapped = new IOException(ex.getMessage(), ex);
        assertTrue(DocCenterService.isUnreachable(wrapped),
                "500 + Connection reset 是线上上传失败的原始异常，必须判为可重试");
    }

    @Test
    @DisplayName("其余 5xx（502/503/504）同样视为服务端故障")
    void otherServerErrorsAreUnreachable() {
        assertTrue(DocCenterService.isUnreachable(serverError(502, "Bad Gateway")));
        assertTrue(DocCenterService.isUnreachable(serverError(503, "Service Unavailable")));
        assertTrue(DocCenterService.isUnreachable(serverError(504, "Gateway Timeout")));
    }

    @Test
    @DisplayName("RestTemplate 包装的底层 IO 故障")
    void resourceAccessIsUnreachable() {
        assertTrue(DocCenterService.isUnreachable(
                new ResourceAccessException("I/O error", new ConnectException("Connection refused"))));
        assertTrue(DocCenterService.isUnreachable(
                new ResourceAccessException("Read timed out", new SocketTimeoutException("Read timed out"))));
    }

    @Test
    @DisplayName("四类经典网络异常（原有行为不得回退）")
    void classicNetworkErrorsStillWork() {
        assertTrue(DocCenterService.isUnreachable(new UnknownHostException("zt.prd.hbyt.petrochina")));
        assertTrue(DocCenterService.isUnreachable(new ConnectException("Connection refused")));
        assertTrue(DocCenterService.isUnreachable(new SocketTimeoutException("connect timed out")));
        assertTrue(DocCenterService.isUnreachable(new java.net.NoRouteToHostException("No route to host")));
    }

    @Test
    @DisplayName("连接重置 / broken pipe 的其它表述")
    void otherConnectionResetPhrases() {
        assertTrue(DocCenterService.isUnreachable(new IOException("Connection reset by peer")));
        assertTrue(DocCenterService.isUnreachable(new IOException("Broken pipe")));
        assertTrue(DocCenterService.isUnreachable(new IOException("远程主机强迫关闭了一个现有的连接")));
    }

    /* ============ 不应判为「不可达」（必须如实报错） ============ */

    @Test
    @DisplayName("4xx 是调用方问题，绝不能降级掩盖")
    void clientErrorsAreNotUnreachable() {
        assertFalse(DocCenterService.isUnreachable(clientError(400, "bad request")),
                "400 重试一万次也不会成功，降级只会把问题藏起来");
        assertFalse(DocCenterService.isUnreachable(clientError(401, "invalid_token")));
        assertFalse(DocCenterService.isUnreachable(clientError(403, "forbidden")));
        assertFalse(DocCenterService.isUnreachable(clientError(404, "not found")));
    }

    @Test
    @DisplayName("业务配置类异常不能被当成网络问题")
    void businessErrorsAreNotUnreachable() {
        assertFalse(DocCenterService.isUnreachable(
                new IllegalStateException("文档中心配置不完整，请检查 doc-center.host/client_id/client_secret/parentDirCode")));
        assertFalse(DocCenterService.isUnreachable(
                new IllegalStateException("文档中心功能未启用（doc-center.enabled=false）")));
        assertFalse(DocCenterService.isUnreachable(
                new IllegalStateException("文档中心未返回 fileId，响应：{}")));
    }

    @Test
    @DisplayName("4xx 外层再包一层也不应被判为不可达")
    void clientErrorNestedInGenericWrapperIsNotUnreachable() {
        IOException wrapped = new IOException("登记文件索引失败",
                clientError(401, "invalid_token"));
        assertFalse(DocCenterService.isUnreachable(wrapped));
    }

    @Test
    @DisplayName("null 与自引用 cause 不应死循环")
    void degenerateInputsDoNotHang() {
        assertFalse(DocCenterService.isUnreachable(new IllegalStateException("plain")));
        RuntimeException selfRef = new RuntimeException("self") {
            @Override
            public synchronized Throwable getCause() {
                return this;
            }
        };
        assertFalse(DocCenterService.isUnreachable(selfRef));
    }

    /* ============ rootMessage ============ */

    @Test
    @DisplayName("rootMessage 取最内层原因，便于日志定位")
    void rootMessageWalksToInnermost() {
        Exception e = new IllegalStateException("外层",
                new IOException("中层", new ConnectException("Connection refused")));
        assertTrue(DocCenterService.rootMessage(e).contains("Connection refused"));
    }

    /* ============ 降级放行判据 ============
     * 2026-11-14 口径变更：放行条件从「仅域名解析失败」放宽为「全部网络不可达」，
     * 与 isUnreachable() 统一。护栏只剩开关本身（生产默认 false）。
     * 下面几条用例随之更新，并新增「扩宽后仍然不降级」的反向保护。
     */

    @Test
    @DisplayName("开关打开 + 网络不可达 → 放行降级（含超时/拒绝/重置，2026-11-14 放宽）")
    void networkUnreachableFallsBackWhenSwitchOn() {
        // 本机真实故障：域名解析正常、OAuth 200，但 S3 入口 10.73.170.125 超时。
        // 旧口径只认 UnknownHost，这条会漏掉，导致「拿不到文件 → 解析功能没法用」。
        assertTrue(DocCenterService.fallbackAllowed(true,
                        new ResourceAccessException("I/O error on POST",
                                new SocketTimeoutException("Connect timed out"))),
                "连 S3 超时是网络不可达，本机调试必须能降级");
        assertTrue(DocCenterService.fallbackAllowed(true,
                        new ResourceAccessException("I/O error", new ConnectException("Connection refused"))),
                "连接被拒合同样属于不可达");
        assertTrue(DocCenterService.fallbackAllowed(true,
                serverError(500, "{ \"msg\" : \"Connection reset\" }")),
                "5xx/连接重置属于不可达，开关打开时降级");
    }

    @Test
    @DisplayName("⚠️ 开关关闭（生产默认）时，上述所有不可达一律不降级")
    void switchOffNeverFallsBack() {
        List<Throwable> unreachable = Arrays.asList(
                new UnknownHostException("zt.prd.hbyt.petrochina"),
                new ResourceAccessException("I/O error", new ConnectException("Connection refused")),
                new ResourceAccessException("I/O error", new SocketTimeoutException("Connect timed out")),
                serverError(500, "{ \"msg\" : \"Connection reset\" }"));
        for (Throwable e : unreachable) {
            assertFalse(DocCenterService.fallbackAllowed(false, e),
                    "生产 fallbackOnUnreachable=false 必须如实报错，"
                            + "否则用户以为上传成功、文件却落在服务器临时目录，重启即丢");
        }
    }

    @Test
    @DisplayName("⚠️ 扩宽判据后，非网络类异常仍然不降级（避免掩盖真问题）")
    void nonNetworkErrorsNeverFallBack() {
        // 鉴权失败：重试一万次也不会成功，必须如实报出来
        assertFalse(DocCenterService.fallbackAllowed(true,
                new HttpClientErrorException(HttpStatus.UNAUTHORIZED, "Unauthorized")));
        // 参数错 / 文件不存在：同理
        assertFalse(DocCenterService.fallbackAllowed(true,
                new HttpClientErrorException(HttpStatus.NOT_FOUND, "Not Found")));
        // 配置缺失、功能未启用这类业务异常
        assertFalse(DocCenterService.fallbackAllowed(true,
                new IllegalStateException("文档中心配置不完整，请检查 doc-center.host/client_id/...")));
    }

    @Test
    @DisplayName("域名解析不到也放行（本机/办公网联调场景）")
    void unknownHostAllowsFallback() {
        assertTrue(DocCenterService.fallbackAllowed(true,
                        new UnknownHostException("zt.prd.hbyt.petrochina")),
                "本机解析不了内网域名，降级落本地才能联调");
        // 被包在外层异常里也要能认出来
        assertTrue(DocCenterService.fallbackAllowed(true,
                new IllegalStateException("上传失败",
                        new IOException("登记索引失败",
                                new UnknownHostException("zt.prd.hbyt.petrochina")))));
    }

    @Test
    @DisplayName("开关关闭时任何异常都不降级")
    void switchOffBlocksAllFallback() {
        assertFalse(DocCenterService.fallbackAllowed(false,
                        new UnknownHostException("zt.prd.hbyt.petrochina")),
                "application.yml 默认 fallbackOnUnreachable=false，生产必走报错");
    }

    @Test
    @DisplayName("降级判据对 null / 自引用 cause 不应死循环")
    void fallbackJudgementDoesNotHang() {
        assertFalse(DocCenterService.fallbackAllowed(true, new IllegalStateException("plain")));
        RuntimeException selfRef = new RuntimeException("self") {
            @Override
            public synchronized Throwable getCause() {
                return this;
            }
        };
        assertFalse(DocCenterService.fallbackAllowed(true, selfRef));
    }

    /* ============ fileId 选取：线上 404 根因契约（2026-11-10） ============ */

    @Test
    @DisplayName("只认 ZB_ 前缀为可寻址 id —— 这是线上唯一能 302 下载的格式")
    void onlyZbPrefixIsDatalakeId() {
        assertTrue(DocCenterService.isDatalakeId("ZB_qlg3p1n1irwcefknnuuv77dm"),
                "线上实测该 id GET /sys/file/{id} → 302，可下载");
        assertFalse(DocCenterService.isDatalakeId("d38f5fbeb6254a9288cb616deccc81c6"),
                "32 位 hex 是内部主键，线上实测 → 404「文件不存在」");
        assertFalse(DocCenterService.isDatalakeId("ZB_"), "只有前缀没有内容不算");
        assertFalse(DocCenterService.isDatalakeId(null));
    }

    @Test
    @DisplayName("响应里同时有 hex 与 ZB_ 时必须优先选 ZB_（线上事故原样复现）")
    void zbCandidateWinsOverHex() {
        // 复刻 _upload.json 真实响应结构：basic.fileId 是 hex，另有 ZB_ 落在别的 key
        java.util.Map<String, Object> basic = new java.util.LinkedHashMap<>();
        basic.put("fileId", "d38f5fbeb6254a9288cb616deccc81c6");
        basic.put("storePath", "ZB_qlg3p1n1irwcefknnuuv77dm");
        java.util.Map<String, Object> resp = new java.util.LinkedHashMap<>();
        resp.put("basic", basic);

        DocCenterService svc = new DocCenterService();
        java.util.List<String> ids = svc.collectFileIdCandidates(resp);

        assertFalse(ids.isEmpty(), "必须收集到候选");
        assertTrue(ids.get(0).startsWith("ZB_"),
                "ZB_ 必须排在第一位，实际=" + ids);
        assertTrue(ids.contains("d38f5fbeb6254a9288cb616deccc81c6"),
                "hex 仍保留为兜底候选");
    }

    @Test
    @DisplayName("fileName 里恰好以 ZB_ 开头时不能被当成 fileId")
    void fileNameIsNotTreatedAsId() {
        java.util.Map<String, Object> basic = new java.util.LinkedHashMap<>();
        basic.put("fileName", "ZB_这不是id.docx");
        basic.put("fileId", "d38f5fbeb6254a9288cb616deccc81c6");
        java.util.Map<String, Object> resp = new java.util.LinkedHashMap<>();
        resp.put("basic", basic);

        DocCenterService svc = new DocCenterService();
        java.util.List<String> ids = svc.collectFileIdCandidates(resp);
        assertFalse(ids.contains("ZB_这不是id.docx"), "文件名不是 id，实际=" + ids);
    }

    @Test
    @DisplayName("下载候选顺序：ZB_ 优先，且去重")
    void downloadCandidatesPreferZb() {
        DocCenterService svc = new DocCenterService();
        java.util.List<String> ids = svc.distinctIds(
                "d38f5fbeb6254a9288cb616deccc81c6", "ZB_qlg3p1n1irwcefknnuuv77dm");
        assertEquals("ZB_qlg3p1n1irwcefknnuuv77dm", ids.get(0),
                "备用 id 是 ZB_ 时应排在最前，实际=" + ids);
        assertEquals(2, ids.size(), "两个不同 id 都应保留");

        java.util.List<String> same = svc.distinctIds("ZB_abc", "ZB_abc");
        assertEquals(1, same.size(), "相同 id 只试一次");
    }
}
