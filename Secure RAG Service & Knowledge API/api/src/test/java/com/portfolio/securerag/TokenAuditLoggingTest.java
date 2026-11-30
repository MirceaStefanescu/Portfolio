package com.portfolio.securerag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.securerag.config.SecurityConfig;
import com.portfolio.securerag.controller.AuthController;
import com.portfolio.securerag.model.AuditEvent;
import com.portfolio.securerag.security.JwtService;
import com.portfolio.securerag.service.AuditLogService;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = AuthController.class, properties = {
        "security.dev-api-key=local-test-dev-key-for-audit-logging",
        "security.jwt.secret=local-test-jwt-secret-for-audit-logging"
})
@Import({SecurityConfig.class, JwtService.class, AuditLogService.class})
@ExtendWith(OutputCaptureExtension.class)
class TokenAuditLoggingTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired AuditLogService auditLogService;

    @Test
    void deniedTokenRequestKeepsTheAuditLogOnOneLine(CapturedOutput output) throws Exception {
        String username = "first\r\nsecond\nthird\rfourth\u2028last\\n";

        mvc.perform(post("/api/auth/token").header("X-Dev-Key", "incorrect")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("username", username))))
                .andExpect(status().isUnauthorized());

        assertThat(output.getOut().lines().filter(line -> line.contains("AUDIT actor=anonymous action=TOKEN")))
                .singleElement().asString()
                .endsWith("resource=first\\r\\nsecond\\nthird\\rfourth\\u2028last\\\\n status=DENIED details=invalid dev key");
        assertThat(auditLogService.list(1)).extracting(AuditEvent::resource).containsExactly(username);
    }
}
