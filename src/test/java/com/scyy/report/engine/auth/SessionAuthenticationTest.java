package com.scyy.report.engine.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.scyy.report.engine.controller.AuthController;
import com.scyy.report.engine.controller.DatabaseQueryController;
import com.scyy.report.engine.controller.WorkbenchController;
import com.scyy.report.engine.service.DatabaseQueryService;
import com.scyy.report.engine.service.WorkbenchTreeService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SessionAuthenticationTest {
    private final ApplicationSessions sessions = new ApplicationSessions(
            "operator", "fixture-password", "Operator", "workspace-owner");
    private final ObjectMapper mapper = new ObjectMapper();
    private final WorkbenchTreeService workbench = mock(WorkbenchTreeService.class);
    private final DatabaseQueryService query = mock(DatabaseQueryService.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        WorkbenchController workbenchController = new WorkbenchController();
        ReflectionTestUtils.setField(workbenchController, "treeService", workbench);
        DatabaseQueryController queryController = new DatabaseQueryController();
        ReflectionTestUtils.setField(queryController, "queryService", query);
        mvc = MockMvcBuilders.standaloneSetup(new AuthController(sessions), workbenchController, queryController)
                .addFilters(new SessionAuthenticationFilter(sessions, mapper))
                .build();
    }

    @Test
    void rejectsRequestsWithoutSession() throws Exception {
        mvc.perform(get("/v1/auth/userinfo")).andExpect(status().isUnauthorized());
        mvc.perform(delete("/v1/workbench/well/sample")).andExpect(status().isUnauthorized());
        mvc.perform(get("/v1/auth/login")).andExpect(status().isUnauthorized());
        verifyNoInteractions(workbench);
        assertNull(new ApplicationSessions("operator", "", "Operator", "owner").login("operator", ""));
    }

    @Test
    void verifiesLoginAndRevokesSessionOnLogout() throws Exception {
        mvc.perform(post("/v1/auth/login").servletPath("/v1/auth/login").contentType("application/json")
                .content("{\"account\":\"operator\",\"password\":\"wrong\"}"))
                .andExpect(jsonPath("$.code").value(-1));
        String body = mvc.perform(post("/v1/auth/login").servletPath("/v1/auth/login")
                        .contentType("application/json")
                        .content("{\"account\":\"operator\",\"password\":\"fixture-password\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0)).andReturn().getResponse().getContentAsString();
        String token = mapper.readTree(body).path("data").path("tokenValue").asText();
        mvc.perform(get("/v1/auth/userinfo").header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(jsonPath("$.data.username").value("operator"));
        mvc.perform(post("/v1/auth/logout").header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(jsonPath("$.code").value(0));
        mvc.perform(get("/v1/auth/userinfo").header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void usesSessionOwnerAndDeniesDynamicSqlExecution() throws Exception {
        String token = sessions.login("operator", "fixture-password");
        mvc.perform(delete("/v1/workbench/well/sample").param("userId", "different-owner")
                        .header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(jsonPath("$.code").value(0));
        verify(workbench).deleteWell("sample", "workspace-owner");
        mvc.perform(post("/v1/db/query").header(HttpHeaders.AUTHORIZATION, token)
                        .contentType("application/json").content("{\"query\":\"sample\",\"dryRun\":false}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/v1/db/sql/execute").header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isForbidden());
        verifyNoInteractions(query);
    }
}
