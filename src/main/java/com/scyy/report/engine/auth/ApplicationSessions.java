package com.scyy.report.engine.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

@Service
public class ApplicationSessions {
    public static final String IDENTITY_ATTRIBUTE = "com.scyy.report.engine.auth.identity";
    private static final Duration LIFETIME = Duration.ofHours(8);
    private static final int MAX_SESSIONS = 1024;

    private final SecureRandom random = new SecureRandom();
    private final Map<String, Session> sessions = new HashMap<>();
    private final byte[] password;
    private final Identity identity;

    public ApplicationSessions(@Value("${app.auth.account:}") String account,
                               @Value("${app.auth.password:}") String password,
                               @Value("${app.auth.display-name:管理员}") String displayName,
                               @Value("${app.auth.workbench-user-id:default}") String workbenchUserId) {
        this.password = password.getBytes(StandardCharsets.UTF_8);
        this.identity = new Identity(account, displayName, workbenchUserId.trim());
    }

    public boolean configured() {
        return !identity.account().isBlank() && password.length > 0 && !identity.workbenchUserId().isEmpty();
    }

    public synchronized String login(String account, String password) {
        if (!configured() || !identity.account().equals(account) || password == null
                || !MessageDigest.isEqual(this.password, password.getBytes(StandardCharsets.UTF_8))) {
            return null;
        }

        Instant now = Instant.now();
        sessions.values().removeIf(session -> !now.isBefore(session.expiresAt()));
        if (sessions.size() >= MAX_SESSIONS) return null;

        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String authorization = "Bearer " + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        sessions.put(authorization, new Session(now.plus(LIFETIME)));
        return authorization;
    }

    public synchronized Identity resolve(String authorization) {
        Session session = sessions.get(authorization);
        if (session == null) return null;
        if (!Instant.now().isBefore(session.expiresAt())) {
            sessions.remove(authorization);
            return null;
        }
        return identity;
    }

    public synchronized void revoke(String authorization) {
        sessions.remove(authorization);
    }

    public record Identity(String account, String displayName, String workbenchUserId) {}

    private record Session(Instant expiresAt) {}
}
