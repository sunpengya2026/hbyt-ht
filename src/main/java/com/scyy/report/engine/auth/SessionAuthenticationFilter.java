package com.scyy.report.engine.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.scyy.report.engine.model.ApiResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.cors.CorsUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;

@Component
public class SessionAuthenticationFilter extends OncePerRequestFilter {
    private final ApplicationSessions sessions;
    private final ObjectMapper objectMapper;

    public SessionAuthenticationFilter(ApplicationSessions sessions, ObjectMapper objectMapper) {
        this.sessions = sessions;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getServletPath();
        return CorsUtils.isPreFlightRequest(request)
                || ("POST".equals(request.getMethod()) && "/v1/auth/login".equals(path))
                || ("GET".equals(request.getMethod()) && "/actuator/health".equals(path));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        ApplicationSessions.Identity identity = sessions.resolve(request.getHeader(HttpHeaders.AUTHORIZATION));
        if (identity == null) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            objectMapper.writeValue(response.getOutputStream(), ApiResponse.error(401, "登录会话无效或已过期"));
            return;
        }
        request.setAttribute(ApplicationSessions.IDENTITY_ATTRIBUTE, identity);
        chain.doFilter(request, response);
    }
}
