package com.scyy.report.engine.controller;

import com.scyy.report.engine.model.ApiResponse;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.Map;

/**
 * 认证控制器
 *
 * ⚠️ 当前项目处于「免登录」阶段（对外发布，不做登录校验）
 *
 * app.auth.enabled 控制是否开启真实登录校验：
 *   false（默认，免登录）：
 *     - /login 不校验账号密码，任何请求都直接返回 admin token
 *     - /login 同时接受 GET / POST，避免旧前端或网关探测导致 405
 *     - 所有业务接口本身就不校验 token，因此全链路无需登录即可访问
 *   true（真实登录）：
 *     - /login 校验配置账号（无硬编码口令）
 *
 * 切换方式（不改代码）：
 *   java -jar app.jar --app.auth.enabled=true
 *   或 application.yml 里 app.auth.enabled: true
 */
@Slf4j
@RestController
@RequestMapping("/v1/auth")
@Api(tags = "认证管理")
public class AuthController {

    /** 是否开启真实登录校验，默认 false（免登录） */
    @Value("${app.auth.enabled:false}")
    private boolean authEnabled;

    /** 内置账号（仅 authEnabled=true 时生效） */
    @Value("${app.auth.account:admin}")
    private String builtinAccount;

    /* [安全清理-中风险] 默认弱口令 admin123 已删除
    @Value("${app.auth.password:admin123}")
    */
    @Value("${app.auth.password:}")
    private String builtinPassword;

    /**
     * 内置账号的显示姓名（导航条右上角显示的内容）
     *
     * 目前系统还没有接入统一认证（base-auth-service/curuser），
     * 用户身份来自本地内置账号，姓名只能由配置给出。
     *
     * 覆盖方式（不改代码、不重新打包）：
     *   java -jar app.jar --app.auth.display-name=张三
     * 或 application.yml 里 app.auth.display-name: 张三
     *
     * 接入统一认证后，改为从 token 解析出的用户信息里取，这里只作降级。
     */
    @Value("${app.auth.display-name:管理员}")
    private String displayName;

    /**
     * 用户登录
     *
     * 免登录模式下：无论传什么、无论 GET 还是 POST，都返回成功。
     * 这样即使前端是旧包（会自动调用登录接口），也不会出现
     * 「405 Method Not Allowed」或「用户名或密码错误」而卡住页面。
     */
    @RequestMapping(value = "/login", method = { RequestMethod.POST, RequestMethod.GET })
    @ApiOperation("用户登录（免登录模式下恒成功）")
    public ApiResponse<Map<String, Object>> login(
            @RequestBody(required = false) Map<String, String> loginRequest) {

        String account = loginRequest == null ? null : loginRequest.get("account");
        String password = loginRequest == null ? null : loginRequest.get("password");

        if (!authEnabled) {
            // 免登录：不校验，直接放行
            log.info("免登录模式，直接放行登录请求: account={}", account);
            return ApiResponse.success(buildLoginData(account == null || account.isEmpty() ? builtinAccount : account));
        }

        log.info("用户登录请求: account={}", account);

        if (builtinAccount.equals(account) && builtinPassword.equals(password)) {
            return ApiResponse.success(buildLoginData(account));
        }

        return ApiResponse.error("用户名或密码错误");
    }

    /**
     * 统一构造登录返回体
     */
    private Map<String, Object> buildLoginData(String account) {
        Map<String, Object> data = new HashMap<>();
        // 免登录模式用固定 token，便于排查；真实登录用时间戳保证唯一
        data.put("tokenValue", authEnabled
                ? "Bearer mock-token-" + System.currentTimeMillis()
                : "Bearer free-login-token");
        data.put("accessToken", data.get("tokenValue"));
        data.put("token", data.get("tokenValue"));
        data.put("username", account);
        data.put("nickname", displayName);
        data.put("name", displayName);
        data.put("userName", displayName);
        data.put("roles", new String[]{"admin"});
        return data;
    }

    /**
     * 获取用户信息
     *
     * 免登录模式下不依赖 token，恒返回内置管理员信息，
     * 保证前端刷新/换设备时也能正常拿到用户信息。
     */
    @GetMapping("/userinfo")
    @ApiOperation("获取用户信息")
    public ApiResponse<Map<String, Object>> getUserInfo() {
        Map<String, Object> userInfo = new HashMap<>();
        userInfo.put("username", authEnabled ? "admin" : builtinAccount);
        // userName / name / nickname 三个都下发：
        //   前端 pickDisplayName() 按 realName → userName → name → nickname 优先级取，
        //   统一认证（base-auth-service/curuser）接进来后字段名就是 userName 那一套，
        //   现在先把同名字段铺好，前端不用改动。
        userInfo.put("userName", displayName);
        userInfo.put("name", displayName);
        userInfo.put("nickname", displayName);
        userInfo.put("avatar", "");
        userInfo.put("roles", new String[]{"admin"});
        return ApiResponse.success(userInfo);
    }

    /**
     * 获取路由信息
     */
    @GetMapping("/routers")
    @ApiOperation("获取路由信息")
    public ApiResponse<Map<String, Object>> getRouters() {
        Map<String, Object> routers = new HashMap<>();
        routers.put("routes", new Object[]{});
        routers.put("buttons", new String[]{});
        return ApiResponse.success(routers);
    }

    /**
     * 用户登出
     *
     * 免登录模式下同样接受 GET / POST，避免任何方式触发 405。
     */
    @RequestMapping(value = "/logout", method = { RequestMethod.POST, RequestMethod.GET })
    @ApiOperation("用户登出")
    public ApiResponse<Void> logout() {
        return ApiResponse.success();
    }
}
