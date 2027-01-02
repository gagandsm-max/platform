package com.platform.core.controller;

import com.platform.core.sensorcontrol.enrollment.AgentEnrollmentService;
import com.platform.core.sensorcontrol.enrollment.SensorEnrollmentRateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class AgentEnrollmentControllerTest {

    private final AgentEnrollmentService enrollment = mock(AgentEnrollmentService.class);

    // "localhost" stands for the UI proxy: a name the test can resolve.
    private AgentEnrollmentController controller(int perMinute) {
        return new AgentEnrollmentController(enrollment, new SensorEnrollmentRateLimiter(perMinute), "localhost");
    }

    private static MockHttpServletRequest request(String peer, String realIp, String body) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setSecure(true);
        request.setRemoteAddr(peer);
        if (realIp != null) {
            request.addHeader("X-Real-IP", realIp);
        }
        request.setContent(body.getBytes());
        return request;
    }

    @Test
    void callersBehindTheProxyHaveTheirOwnRateAndOthersCannotClaimAnAddress() {
        AgentEnrollmentController controller = controller(30);
        assertEquals("192.0.2.5", controller.source(request("127.0.0.1", "192.0.2.5", "{}")));
        assertEquals("198.51.100.7", controller.source(request("198.51.100.7", "192.0.2.5", "{}")));

        AgentEnrollmentController limited = controller(1);
        assertEquals(400, limited.enroll(request("127.0.0.1", "192.0.2.1", "not json")).getStatusCode().value());
        assertEquals(429, limited.enroll(request("127.0.0.1", "192.0.2.1", "{}")).getStatusCode().value());
        assertEquals(400, limited.enroll(request("127.0.0.1", "192.0.2.2", "not json")).getStatusCode().value(),
                "another host behind the proxy is not limited by the first");
        verifyNoInteractions(enrollment);
    }

    @Test
    void oversizeUnknownAndPlainHttpRequestsAreRefusedBeforeEnrollment() {
        AgentEnrollmentController controller = controller(30);
        String large = "{\"token\":\"" + "a".repeat(SensorEnrollmentController.MAX_BODY_BYTES) + "\"}";
        assertEquals(413, controller.enroll(request("192.0.2.1", null, large)).getStatusCode().value());
        assertEquals(400, controller.enroll(request("192.0.2.1", null, "{\"role\":\"x\"}")).getStatusCode().value());
        MockHttpServletRequest plain = request("192.0.2.1", null, "{}");
        plain.setSecure(false);
        assertEquals(400, controller.enroll(plain).getStatusCode().value());
        verifyNoInteractions(enrollment);
    }
}
