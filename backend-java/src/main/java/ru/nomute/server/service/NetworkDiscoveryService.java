package ru.nomute.server.service;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import ru.nomute.server.config.NoMuteProperties;
import ru.nomute.server.model.ServerModels.AndroidConnectInfo;
import ru.nomute.server.model.ServerModels.EndpointItem;
import ru.nomute.server.model.ServerModels.ServerConnectInfo;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Discovers reachable Local / LAN / Public URLs and probes downstream Navidrome &amp; Python media services.
 */
@Service
public class NetworkDiscoveryService {

    private static final Pattern BUILD_META = Pattern.compile("<meta\\s+name=\"hm-build\"\\s+content=\"([^\"]+)\"");
    private final NoMuteProperties props;
    private final int localServerPort;
    private final HttpClient probeClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();

    public NetworkDiscoveryService(
            NoMuteProperties props,
            @Value("${server.port:8080}") int localServerPort
    ) {
        this.props = props;
        this.localServerPort = localServerPort > 0 ? localServerPort : 8080;
    }

    public List<String> discoverLanIps() {
        List<String> privateLan = new ArrayList<>();
        List<String> overlay = new ArrayList<>();
        List<String> fallback = new ArrayList<>();
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName();
                boolean isDockerBridge = name.startsWith("docker") || name.startsWith("br-") || name.startsWith("veth");
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress() || addr.isLinkLocalAddress()) continue;
                    String ip = addr.getHostAddress();
                    if (isDockerBridge || ip.startsWith("172.17.") || ip.startsWith("172.18.") || ip.startsWith("10.200.")) {
                        fallback.add(ip);
                    } else if (ip.startsWith("100.") || name.startsWith("amn") || name.startsWith("wg") || name.startsWith("tun")) {
                        overlay.add(ip);
                    } else {
                        privateLan.add(ip);
                    }
                }
            }
        } catch (Exception ignored) {
            /* ignore network interface enumeration failure */
        }
        Set<String> merged = new LinkedHashSet<>(privateLan);
        merged.addAll(overlay);
        if (merged.isEmpty()) merged.addAll(fallback);
        return List.copyOf(merged);
    }

    public boolean probeNavidrome() {
        return probeUrl(trimSlash(props.navidromeUrl()) + "/rest/ping.view?v=1.16.1&c=nomute-java&f=json");
    }

    public boolean probePythonSidecar() {
        return probeUrl(trimSlash(props.pythonHubUrl()) + "/healthz");
    }

    private boolean probeUrl(String url) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(2))
                    .GET()
                    .build();
            HttpResponse<Void> res = probeClient.send(req, HttpResponse.BodyHandlers.discarding());
            return res.statusCode() >= 200 && res.statusCode() < 500;
        } catch (Exception e) {
            return false;
        }
    }

    public String readWebBuild() {
        Path index = Path.of(props.staticDir()).resolve("index.html");
        try {
            if (!Files.isRegularFile(index)) return null;
            String html = Files.readString(index);
            Matcher m = BUILD_META.matcher(html);
            return m.find() ? m.group(1) : null;
        } catch (IOException e) {
            return null;
        }
    }

    public ServerConnectInfo buildConnectInfo(HttpServletRequest request) {
        int reqPort = request.getServerPort() > 0 ? request.getServerPort() : localServerPort;
        int webPort = localServerPort;
        String scheme = request.getScheme() != null ? request.getScheme() : "http";
        List<String> lanIps = discoverLanIps();
        List<EndpointItem> endpoints = new ArrayList<>();

        String pubWeb = trimSlash(props.publicHubUrl());
        String pubMusic = trimSlash(props.publicMusicUrl());
        boolean hasRealPublicUrl = !pubWeb.isEmpty() && !isLoopbackUrl(pubWeb);
        if (hasRealPublicUrl) {
            endpoints.add(new EndpointItem(
                    "public",
                    "Внешний адрес (VPS / Интернет)",
                    pubWeb,
                    pubMusic.isEmpty() || isLoopbackUrl(pubMusic) ? pubWeb : pubMusic,
                    pubWeb + "/app/latest.apk",
                    "Работает откуда угодно через ваш VPS или домен"
            ));
        }

        for (String ip : lanIps) {
            String lanWeb = "http://" + ip + ":" + webPort;
            String lanMusic = "http://" + ip + ":" + props.navidromePort();
            endpoints.add(new EndpointItem(
                    "lan",
                    "Локальная сеть Wi-Fi (" + ip + ")",
                    lanWeb,
                    lanMusic,
                    lanWeb + "/app/latest.apk",
                    "Откройте эту ссылку на телефоне или ноутбуке друзей в одной сети Wi-Fi"
            ));
        }

        String reqHost = request.getServerName() != null ? request.getServerName() : "127.0.0.1";
        String currentWeb = scheme + "://" + reqHost + (isDefaultPort(scheme, reqPort) ? "" : ":" + reqPort);
        String localWeb = "http://127.0.0.1:" + webPort;
        String localMusic = "http://127.0.0.1:" + props.navidromePort();
        endpoints.add(new EndpointItem(
                "local",
                "Этот ПК (localhost)",
                localWeb,
                localMusic,
                localWeb + "/app/latest.apk",
                "Работает локально только на этом компьютере"
        ));

        EndpointItem recommended = endpoints.stream()
                .filter(e -> "public".equals(e.kind()) || "lan".equals(e.kind()))
                .findFirst()
                .orElse(endpoints.getLast());

        String recWeb = recommended.web_url();
        String recMusic = recommended.music_url();
        if ("127.0.0.1".equals(reqHost) || "localhost".equalsIgnoreCase(reqHost)) {
            recWeb = recommended.web_url();
            recMusic = recommended.music_url();
        } else if (!"public".equals(recommended.kind()) && !"lan".equals(recommended.kind())) {
            recWeb = currentWeb;
        }

        AndroidConnectInfo android = new AndroidConnectInfo(
                recMusic,
                recWeb,
                recWeb + "/app/latest.apk",
                List.of(
                        "Установите APK: " + recWeb + "/app/latest.apk",
                        "На экране входа укажите адрес сервера музыки: " + recMusic,
                        "При регистрации нового друга выберите «Регистрация по коду» и вставьте одноразовый код приглашения",
                        "Адрес Hub подтянется автоматически или укажите: " + recWeb
                )
        );

        return new ServerConnectInfo(
                props.nodeName(),
                "NoMute Java 21 + Spring Boot 3.3.5",
                System.getProperty("java.version"),
                recWeb,
                recMusic,
                recWeb + "/app/latest.apk",
                lanIps,
                endpoints,
                android,
                probePythonSidecar(),
                probeNavidrome()
        );
    }

    private static boolean isDefaultPort(String scheme, int port) {
        return ("http".equalsIgnoreCase(scheme) && port == 80)
                || ("https".equalsIgnoreCase(scheme) && port == 443);
    }

    private static boolean isLoopbackUrl(String url) {
        String lower = url.toLowerCase();
        return lower.contains("://localhost") || lower.contains("://127.0.0.1") || lower.contains("://[::1]");
    }

    private static String trimSlash(String value) {
        if (value == null) return "";
        return value.trim().replaceAll("/+$", "");
    }
}
