package com.scyy.report.engine.controller;

import com.scyy.report.engine.auth.ApplicationSessions;
import com.scyy.report.engine.auth.ApplicationSessions.Identity;
import com.scyy.report.engine.model.ApiResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.Map;

@RestController
@RequestMapping("/v1/auth")
public class AuthController {
    private final ApplicationSessions sessions;

    public AuthController(ApplicationSessions sessions) {
        this.sessions = sessions;
    }

    @PostMapping("/login")
    public ApiResponse<Map<String, Object>> login(@RequestBody Map<String, String> request) {
        if (!sessions.configured()) {
            return ApiResponse.error(503, "登录服务尚未配置");
        }
        String authorization = sessions.login(request.get("account"), request.get("password"));
        if (authorization == null) {
            return ApiResponse.error("用户名或密码错误，或会话数已达上限");
        }

        Map<String, Object> data = userData(sessions.resolve(authorization));
        data.put("tokenValue", authorization);
        data.put("accessToken", authorization);
        data.put("token", authorization);
        return ApiResponse.success(data);
    }

    @GetMapping("/userinfo")
    public ApiResponse<Map<String, Object>> getUserInfo(
            @RequestAttribute(ApplicationSessions.IDENTITY_ATTRIBUTE) Identity identity) {
        return ApiResponse.success(userData(identity));
    }

    @GetMapping("/routers")
    public ApiResponse<Map<String, Object>> getRouters() {
        return ApiResponse.success(Map.of("routes", new Object[]{}, "buttons", new String[]{}));
    }

    @PostMapping("/logout")
    public ApiResponse<Void> logout(@RequestHeader(HttpHeaders.AUTHORIZATION) String authorization) {
        sessions.revoke(authorization);
        return ApiResponse.success();
    }

    private Map<String, Object> userData(Identity identity) {
        Map<String, Object> data = new HashMap<>();
        data.put("username", identity.account());
        data.put("nickname", identity.displayName());
        data.put("name", identity.displayName());
        data.put("userName", identity.displayName());
        data.put("avatar", "");
        data.put("roles", new String[]{"admin"});
        return data;
    }
}
