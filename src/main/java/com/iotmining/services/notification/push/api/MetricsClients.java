package com.iotmining.services.notification.push.api;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.springframework.boot.tomcat.ConfigurableTomcatWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.core.Ordered;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.authorization.AuthorizationResult;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

import java.io.IOException;
import java.util.Enumeration;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * Who may read {@code /actuator/info} and {@code /actuator/prometheus} while push is on: direct connections from the
 * configured addresses. The address is the one of the connection itself, recorded before the server applies any
 * proxy header; a request that names a client in a proxy header is refused.
 */
final class MetricsClients implements AuthorizationManager<RequestAuthorizationContext> {

    static final String SOCKET_ADDRESS = MetricsClients.class.getName() + ".socketAddress";

    private final AddressRanges allowed;

    MetricsClients(AddressRanges allowed) {
        this.allowed = allowed;
    }

    @Override
    public AuthorizationResult authorize(Supplier<? extends Authentication> authentication,
                                         RequestAuthorizationContext context) {
        return new AuthorizationDecision(allows(context.getRequest()));
    }

    boolean allows(HttpServletRequest request) {
        return !viaProxy(request) && request.getAttribute(SOCKET_ADDRESS) instanceof String address
                && allowed.contains(address);
    }

    private static boolean viaProxy(HttpServletRequest request) {
        for (Enumeration<String> names = request.getHeaderNames(); names.hasMoreElements(); ) {
            String name = names.nextElement().toLowerCase(Locale.ROOT);
            if (name.equals("forwarded") || name.equals("x-real-ip") || name.startsWith("x-forwarded-")) {
                return true;
            }
        }
        return false;
    }

    /** Puts {@link SocketAddressValve} in front of every other valve, including the one for proxy headers. */
    static final class SocketAddressCustomizer
            implements WebServerFactoryCustomizer<ConfigurableTomcatWebServerFactory>, Ordered {

        @Override
        public void customize(ConfigurableTomcatWebServerFactory factory) {
            factory.addEngineValves(new SocketAddressValve());
        }

        @Override
        public int getOrder() {
            return Ordered.HIGHEST_PRECEDENCE;
        }
    }

    /** Records the address of the connection before anything can replace it. */
    static final class SocketAddressValve extends ValveBase {

        SocketAddressValve() {
            super(true);
        }

        @Override
        public void invoke(Request request, Response response) throws IOException, ServletException {
            request.setAttribute(SOCKET_ADDRESS, request.getRemoteAddr());
            getNext().invoke(request, response);
        }
    }
}
