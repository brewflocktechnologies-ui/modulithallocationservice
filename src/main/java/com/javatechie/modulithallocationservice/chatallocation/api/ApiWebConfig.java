package com.javatechie.modulithallocationservice.chatallocation.api;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Puts authentication in front of the allocation API only; the parking endpoints are untouched. */
@Configuration(proxyBeanMethods = false)
class ApiWebConfig implements WebMvcConfigurer {

    private final PrincipalInterceptor principals;

    ApiWebConfig(PrincipalInterceptor principals) {
        this.principals = principals;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(principals).addPathPatterns("/api/v1/**");
    }
}
