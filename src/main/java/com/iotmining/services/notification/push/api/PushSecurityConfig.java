package com.iotmining.services.notification.push.api;

import com.iotmining.services.notification.push.ConditionalOnPush;
import com.iotmining.services.notification.push.PushProperties;
import com.iotmining.services.notification.push.application.PushJson;
import com.iotmining.services.notification.security.JwtAuthenticationFilter;
import com.iotmining.services.notification.utils.JwtUtil;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import java.io.IOException;
import java.util.List;

/**
 * Access rules of the push endpoints, and of the actuator endpoints that exist only while push is on. All other
 * endpoints, {@code /actuator/health} included, keep the chain of the service.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnPush
public class PushSecurityConfig {

    private static final String USER_PATHS = "/api/notifications/push/**";
    private static final String INTERNAL_PATHS = "/api/notifications/internal/push/**";
    private static final String[] METRICS_PATHS = {"/actuator/info/**", "/actuator/prometheus/**"};

    @Bean
    @Order(1)
    SecurityFilterChain pushSecurityFilterChain(HttpSecurity http, JwtAuthenticationFilter internalTokens,
                                                JwtUtil jwt) throws Exception {
        return http
                .securityMatcher(USER_PATHS, INTERNAL_PATHS)
                .csrf(AbstractHttpConfigurer::disable)
                .cors(AbstractHttpConfigurer::disable)
                .sessionManagement(sessions -> sessions.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers(INTERNAL_PATHS).hasAuthority("SCOPE_INTERNAL")
                        .anyRequest().hasAuthority(PushUserJwtFilter.AUTHORITY))
                .addFilterBefore(internalTokens, UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(new PushUserJwtFilter(jwt),
                        JwtAuthenticationFilter.class)
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, e) -> write(response,
                                PushProblem.UNAUTHENTICATED, "A valid access token is required."))
                        .accessDeniedHandler((request, response, e) -> write(response,
                                PushProblem.FORBIDDEN, "This token does not give access.")))
                .build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain pushMetricsFilterChain(HttpSecurity http, PushProperties settings) throws Exception {
        String refused = "Not available to this address.";
        return http
                .securityMatcher(METRICS_PATHS)
                .csrf(AbstractHttpConfigurer::disable)
                .cors(AbstractHttpConfigurer::disable)
                .sessionManagement(sessions -> sessions.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(requests -> requests
                        .anyRequest().access(new MetricsClients(AddressRanges.of(settings.metricsClients()))))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, e) ->
                                write(response, PushProblem.FORBIDDEN, refused))
                        .accessDeniedHandler((request, response, e) -> write(response, PushProblem.FORBIDDEN, refused)))
                .build();
    }

    /** Records the address of each connection, which {@link MetricsClients} decides by. */
    @Bean
    MetricsClients.SocketAddressCustomizer pushSocketAddressCustomizer() {
        return new MetricsClients.SocketAddressCustomizer();
    }

    private static void write(HttpServletResponse response, PushProblem problem, String detail) throws IOException {
        response.setStatus(problem.status().value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.getOutputStream().write(PushJson.bytes(problem.body(detail, List.of())));
    }
}
