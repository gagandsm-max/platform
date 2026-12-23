package com.platform.core.engineering;

import com.platform.core.api.RecurringScheduleController;
import com.platform.core.domain.DomainException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Compile-selected engineering boundary. Internal governed installation is not an HTTP replacement. */
@Configuration(proxyBeanMethods = false)
public class EngineeringRecurringReplaceGuard implements WebMvcConfigurer, HandlerInterceptor {
    @Override public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).order(Ordered.HIGHEST_PRECEDENCE);
    }

    @Override public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (handler instanceof HandlerMethod method
                && RecurringScheduleController.class.isAssignableFrom(method.getBeanType())
                && method.getMethod().getName().equals("replace")) {
            throw new DomainException("SCOPE_NOT_AUTHORIZED",
                    "Direct recurring assignment replacement requires the governed activation path.");
        }
        return true;
    }
}
