package ru.nomute.server.filter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.Locale;

/**
 * Stamps X-Ray trace headers (X-Exec-Time-Ms, X-Hub-Handler, X-Server-Engine) on /api/* and /healthz
 * responses right before headers are committed so streaming SSE and binary audio responses remain unbuffered.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class XRayTraceFilter extends OncePerRequestFilter {

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return !uri.startsWith("/api/") && !"/healthz".equals(uri);
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        long t0 = System.nanoTime();
        response.setHeader("X-Server-Engine", "NoMute-Java-21");

        Runnable stampTiming = () -> {
            if (response.isCommitted()) return;
            double ms = (System.nanoTime() - t0) / 1_000_000.0;
            response.setHeader("X-Exec-Time-Ms", String.format(Locale.US, "%.2f", ms));
            if (response.getHeader("X-Hub-Handler") == null) {
                Object handler = request.getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE);
                if (handler instanceof HandlerMethod hm) {
                    String formatted = "Java :: " + hm.getBeanType().getSimpleName() + "." + hm.getMethod().getName() + "()";
                    response.setHeader("X-Hub-Handler", formatted);
                }
            }
        };

        HttpServletResponseWrapper wrapped = new HttpServletResponseWrapper(response) {
            @Override
            public ServletOutputStream getOutputStream() throws IOException {
                stampTiming.run();
                return super.getOutputStream();
            }

            @Override
            public PrintWriter getWriter() throws IOException {
                stampTiming.run();
                return super.getWriter();
            }

            @Override
            public void sendError(int sc) throws IOException {
                stampTiming.run();
                super.sendError(sc);
            }

            @Override
            public void sendError(int sc, String msg) throws IOException {
                stampTiming.run();
                super.sendError(sc, msg);
            }
        };

        try {
            filterChain.doFilter(request, wrapped);
        } finally {
            stampTiming.run();
        }
    }
}
