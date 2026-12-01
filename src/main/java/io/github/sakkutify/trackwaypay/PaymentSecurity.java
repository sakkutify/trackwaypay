package io.github.sakkutify.trackwaypay;

import jakarta.servlet.DispatcherType;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpMethod;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class PaymentSecurity {
    @Bean
    SecurityFilterChain paymentApi(HttpSecurity http, Environment environment) throws Exception {
        boolean cloudDemo = environment.acceptsProfiles(Profiles.of("cloud-demo"));
        return http.csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(requests -> {
                    if (cloudDemo) {
                        requests.requestMatchers(HttpMethod.GET,
                                "/", "/index.html", "/dashboard", "/dashboard/", "/assets/**", "/healthz").permitAll();
                        requests.requestMatchers(HttpMethod.POST, "/api/demo-store/webhooks").access(
                                (authentication, context) -> new AuthorizationDecision(
                                        "127.0.0.1".equals(context.getRequest().getRemoteAddr())));
                    } else {
                        requests.requestMatchers(HttpMethod.POST, "/api/demo-store/webhooks").permitAll();
                    }
                    requests.requestMatchers(HttpMethod.POST, "/api/razorpay/test-webhook", "/api/razorpay/live-webhook", "/api/cashfree/test-webhook").permitAll();
                    requests.requestMatchers(HttpMethod.GET, "/api/demo-config").permitAll();
                    requests.requestMatchers("/api/payments/**", "/api/demo-orders/**").authenticated()
                            .dispatcherTypeMatchers(DispatcherType.ERROR, DispatcherType.ASYNC).permitAll()
                            .anyRequest().denyAll();
                })
                .oauth2ResourceServer(oauth -> oauth.jwt(Customizer.withDefaults()))
                .build();
    }
}
